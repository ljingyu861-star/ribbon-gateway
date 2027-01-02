#!/usr/bin/env python3
"""项目静态自检。

不替代编译器，只查**编译器会报错但容易被忽略**的几类问题。
每次提交前跑一遍，比等 CI 红了几分钟再回头找便宜。

用法：
    python3 tools/check.py

退出码：0 = 全过，1 = 有问题。
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java"


def kt_files():
    return sorted(SRC.rglob("*.kt"))


# ── 检查 1：data class 主构造里不能写 get() ─────────────────────────
#
# 这个坑犯过 3 次（ChannelCapabilities / RequestRecord / Account）。
# 后果很重：一个类的语法错误会让它的**全部成员**失效，
# 下游所有引用连锁报 Unresolved，错误数能翻几倍。
def check_ctor_get():
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"(?:data\s+)?class\s+(\w+)\s*\(", t):
            name = m.group(1)
            start = m.end() - 1
            depth = 0
            i = start
            while i < len(t):
                if t[i] == "(":
                    depth += 1
                elif t[i] == ")":
                    depth -= 1
                    if depth == 0:
                        break
                i += 1
            ctor = t[start:i]
            if re.search(r"\bval\s+\w+\s*:[^,\n]*\bget\s*\(\s*\)\s*=", ctor):
                bad.append(f"{f.name}: class {name}")
    return bad


# ── 检查 2：双引号转义错误 ""Xxx"" ─────────────────────────────────
#
# 犯过 1 次（AutoClaw 的 RLog 标签）。Kotlin 会解析成
# 空串 + 裸标识符 + 空串，报「在 String 上找不到 Xxx」，
# 错误信息完全指不到真正的位置。
def check_double_quote():
    bad = []
    for f in kt_files():
        for i, line in enumerate(f.read_text().split("\n"), 1):
            if '"""' in line:
                continue  # 原始字符串，合法
            if re.search(r'""[A-Za-z_]', line):
                bad.append(f"{f.name}:{i}")
    return bad


# ── 检查 3：import 的包名与实际定义不符 ────────────────────────────
#
# 犯过 1 次（AccountStore 在 store 包，UI import 了 data 包）。
# 一个 import 错配能引发几十个 Cannot infer 连锁错误。
def build_type_index():
    """类型名 → (包名, 外层类型名或 None)。

    嵌套类型（`Outer.Inner`）要单独记：import 时写成
    `pkg.Outer.Inner`，不能简单比对包名。
    """
    idx = {}
    for f in kt_files():
        t = f.read_text()
        pkg = re.search(r"^package\s+([\w.]+)", t, re.M)
        if not pkg:
            continue
        pkgname = pkg.group(1)
        # 顶层类型
        for m in re.finditer(
            r"^(?:internal\s+|private\s+)?(?:data\s+|sealed\s+|abstract\s+|open\s+)?"
            r"(?:class|object|interface|enum\s+class)\s+(\w+)",
            t,
            re.M,
        ):
            idx.setdefault(m.group(1), set()).add((pkgname, None))
        # 嵌套类型：找 `class Outer` 块内的 class Inner
        for om in re.finditer(
            r"^(?:internal\s+|private\s+)?(?:data\s+|sealed\s+)?"
            r"(?:class|object|interface)\s+(\w+)[^{]*\{",
            t,
            re.M,
        ):
            outer = om.group(1)
            start = om.end()
            depth = 1
            i = start
            while i < len(t) and depth > 0:
                if t[i] == "{":
                    depth += 1
                elif t[i] == "}":
                    depth -= 1
                i += 1
            body = t[start:i]
            # 找 body 内深度 1 的成员类型。
            # 判据：该行在 body 内的花括号深度必须为 0 ——
            # 靠缩进猜不可靠（Kotlin 允许任意缩进）。
            d = 0
            line_start = 0
            for k, ch in enumerate(body):
                if ch == "\n":
                    line = body[line_start:k]
                    line_start = k + 1
                    if d != 0:
                        continue
                    mm = re.match(
                        r"\s+(?:internal\s+|private\s+)?(?:data\s+|sealed\s+)?"
                        r"(?:class|object|interface|enum\s+class)\s+(\w+)",
                        line,
                    )
                    if mm:
                        idx.setdefault(mm.group(1), set()).add((pkgname, outer))
                elif ch == "{":
                    d += 1
                elif ch == "}":
                    d -= 1
    return idx


def check_imports():
    idx = build_type_index()
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"^import\s+(com\.ribbon\.gateway\.[\w.]+)\.(\w+)$", t, re.M):
            full, name = m.group(1), m.group(2)
            entries = idx.get(name)
            if not entries:
                continue
            # 同名嵌套类型可能出现在多个外层（如 Claimed 同时在 CheckinResult
            # 和 Credits 里）。这种多义情况静态分析判不了，放过 ——
            # 宁可漏报也不误报，误报会让人改错地方。
            if len(entries) > 1:
                continue
            pkgname, outer = next(iter(entries))
            expected = f"{pkgname}.{outer}" if outer else pkgname
            if full != expected:
                bad.append(f"{f.name}: import {full}.{name} 实际在 {expected}")
    return bad


# ── 检查 4：中文文案里的括号补充 ───────────────────────────────────
#
# 用户明确要求过：禁止「（某某某）」这种括号补充。
def check_cn_parens():
    bad = []
    for f in kt_files():
        for i, line in enumerate(f.read_text().split("\n"), 1):
            s = line.lstrip()
            if s.startswith("//") or s.startswith("*") or s.startswith("/*"):
                continue
            if "appendDiag" in line or "RLog." in line or "Regex(" in line:
                continue  # 诊断日志与正则不算用户文案
            for m in re.finditer(r'"(?:[^"\\]|\\.)*"', line):
                # 只查单个字符串内的「...」会漏掉跨字符串拼接（如 "（HTTP " + code + "）"），
                # 也会漏掉超长括号注释。凡是用户文案里的全角括号一律报，统一用半角。
                if "（" in m.group(0) or "）" in m.group(0):
                    bad.append(f"{f.name}:{i}")
                    break
    return bad


# ── 检查 5：跨包全限定名里的类型是否真的在那个包 ──────────────────
#
# 犯过 1 次（RenewalLogPage 里 List<com.ribbon.gateway.data.Account>）。
# 修 import 对这种写法没用，必须查全限定名本身。
def check_fq_names():
    idx = build_type_index()
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"com\.ribbon\.gateway\.((?:\w+\.)+)([A-Z]\w*)", t):
            full = "com.ribbon.gateway." + m.group(1).rstrip(".")
            name = m.group(2)
            entries = idx.get(name)
            if not entries or len(entries) > 1:
                continue
            pkgname, outer = next(iter(entries))
            expected = f"{pkgname}.{outer}" if outer else pkgname
            if full != expected:
                bad.append(f"{f.name}: {full}.{name} 实际在 {expected}")
    return sorted(set(bad))


# ── 检查 6：object 内不能有 private companion object ────────────────
#
# 犯过 1 次（ClineChannel / GeminiChannel）。Kotlin 里 object 的成员访问
# 会经过 Companion，companion 私有化后**外部访问该 object 本身也连带失败**。
#
# 后果极重：ChannelRegistry 注册这两个渠道失败 →
# ChannelRegistry.of() 全部 Unresolved → 下游 100 多个连锁错误。
def check_private_companion():
    """standalone object 内不能有 companion。

    只看 object 的**直接体内**（深度 1），不看它里面嵌套的 class ——
    `data class X { companion object {} }` 写在 object 内是合法的，
    之前的实现用「往后扫 8000 字符」会把这种误报出来。
    """
    bad = []
    for f in kt_files():
        t = f.read_text()
        for m in re.finditer(r"^object\s+(\w+)[^{]*\{", t, re.M):
            name = m.group(1)
            start = m.end()
            depth = 1
            i = start
            while i < len(t) and depth > 0:
                if t[i] == "{":
                    depth += 1
                elif t[i] == "}":
                    depth -= 1
                i += 1
            body = t[start:i - 1]
            # 只找深度 1 处的 companion
            d = 0
            j = 0
            while j < len(body):
                if body[j] == "{":
                    d += 1
                elif body[j] == "}":
                    d -= 1
                elif d == 0:
                    mm = re.match(
                        r"(?:private\s+|internal\s+)?companion object", body[j:]
                    )
                    if mm and (j == 0 or body[j - 1] == "\n"):
                        bad.append(f"{f.name}: object {name} 内有 companion")
                        break
                j += 1
    return bad


# ── 检查 7：找 CI 日志里的第一条真错误 ──────────────────────────────
#
# 这条是排查方法论，不是代码检查。
#
# Kotlin 编译分阶段：前端解析 → IR 生成。**IR 阶段一旦中断，
# 整个模块的类型信息就不可靠**，编译器会对后续文件给出
# "Unresolved reference" + "actual type is 'Any'" 这类下游症状。
#
# 实例：LoomyChannel.kt 一处 `tokenHeaders` 笔误（实际叫 `headers`），
# 表现为 ChannelRegistry.of 未解析 + 5 个文件 10 处 of 报错，
# 而 ChannelRegistry 自身 0 错误 —— 所有下游报错都是噪声。
#
# 用法：把 CI 日志存成文件，跑
#     python3 tools/check.py --ci build.log
def find_root_error(log_path):
    try:
        log = pathlib.Path(log_path).read_text(errors="replace")
    except OSError as e:
        print(f"读不了日志：{e}")
        return []
    # "Caused by: ... CompilationErrorException" 后面的第一条 e: 才是根因
    lines = log.split("\n")
    for i, line in enumerate(lines):
        if "Caused by:" in line and "CompilationErrorException" not in line:
            continue
        if "Caused by:" in line:
            # 往后找第一条 e:
            for j in range(i, min(i + 30, len(lines))):
                if lines[j].lstrip().startswith("e:"):
                    return [lines[j].strip()]
    # 没找到 Caused by 时退化为「第一条 e:」
    for line in lines:
        if line.lstrip().startswith("e:"):
            return [line.strip()]
    return []


# ── 检查 8：lambda 里调 @Composable ────────────────────────────────
#
# Kotlin 的 forEach/map/filter 接收的是**普通 lambda**，不是 @Composable lambda。
# 在里面调 @Composable 函数会报：
#   "@Composable invocations can only happen from the context of a @Composable function"
#
# 而且这个错误会**中断整个文件的解析**，后续所有引用都变成 Unresolved ——
# 看起来像是「缺成员」，实际是 385 行那个 lambda 的问题。
#
# 正确写法：改 for 循环，或在 Compose 里用 items()。
# 只列**非内联** lambda 的集合函数。
# let/run/also/apply 是 inline，lambda 继承调用方上下文，
# 在 @Composable 里用是合法的 —— 列进来会造成大量误报。
COMPOSE_LAMBDA = re.compile(r'\.(forEach|map|filter|mapNotNull|flatMap|sortedBy|groupBy|any|all|none|count|find|first|last)\s*\{')
COMPOSABLE_CALL = re.compile(r'(?<![.\w])([A-Z][A-Za-z0-9_]*)\s*\(')


def check_composable_in_lambda(path, src):
    """找 .forEach { } 块内的大写开头函数调用（疑似 @Composable）。"""
    hits = []
    for m in COMPOSE_LAMBDA.finditer(src):
        start = m.end()
        depth = 1
        i = start
        while i < len(src) and depth > 0:
            if src[i] == '{':
                depth += 1
            elif src[i] == '}':
                depth -= 1
            i += 1
        body = src[start:i - 1] if depth == 0 else src[start:start + 2000]
        line = src[:m.start()].count('\n') + 1
        for cm in COMPOSABLE_CALL.finditer(body):
            name = cm.group(1)
            # 排除常见非 Composable 的大写开头调用
            if name in ('JSONObject', 'JSONArray', 'String', 'List', 'Map', 'Set',
                        'Pair', 'Triple', 'Result', 'Exception', 'Regex', 'Intent',
                        'Uri', 'Context', 'R', 'Build', 'Log', 'Math', 'Double',
                        'Float', 'Long', 'Int', 'Boolean', 'Byte', 'Char', 'Array',
                        'StringBuilder', 'ByteArray', 'CharArray', 'IntArray',
                        'SimpleDateFormat', 'Date', 'TimeZone', 'Locale', 'UUID',
                        'MessageDigest', 'Cipher', 'KeyPairGenerator', 'Base64',
                        'CreditPackage', 'DayStats', 'Package', 'CheckinStatus',
                        'CreditSummary', 'RoutingGroup', 'GroupMember', 'Snapshot',
                        'ChannelCapabilities', 'RefreshCapability', 'CheckinCapability',
                        'Account', 'Request', 'Response', 'Headers', 'MediaType',
                        'RequestRecord', 'StrategyPrefs', 'KeepAlivePrefs', 'ParamRow',
                        'ParamEdit', 'DayKey', 'RoutingGroups', 'AccountStore',
                        'Bucket', 'ModelItem', 'Offset', 'Size', 'Color',
                        'Dp', 'TextStyle', 'FontWeight', 'Alignment',
                        'Arrangement', 'PaddingValues', 'RoundedCornerShape',
                        'Stroke', 'FlowRow', 'KaCheck', 'LogTokens', 'FlowMetrics'):
                continue
            hits.append((line, m.group(1), name))
            break
    return hits


def check_composable_lambdas():
    """扫 UI 目录的 .kt，找 lambda 里的疑似 @Composable 调用。

    只扫 ui/ —— @Composable 只在那里出现。
    数据类构造（CreditPackage、DayStats、Package 等）已在上层排除。
    """
    root = pathlib.Path(__file__).resolve().parent.parent
    out = []
    for f in root.glob("app/src/main/java/**/ui/**/*.kt"):
        try:
            src = f.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        rel = f.relative_to(root)
        for line, kind, name in check_composable_in_lambda(str(rel), src):
            out.append(f"{rel}:{line} .{kind}{{}} 内调用 {name}(…)，需改 for 循环")
    return out


def main():
    # --ci 模式：只找根因，不做常规检查
    if len(sys.argv) >= 3 and sys.argv[1] == "--ci":
        roots = find_root_error(sys.argv[2])
        if roots:
            print("根因（先修这条，下游报错多半会一起消失）：")
            for r in roots:
                print(f"  {r}")
        else:
            print("没找到 e: 开头的错误行")
        return 0

    # 硬错误：确定会编译失败，且静态分析判得准
    hard = [
        ("data class 主构造内 get()", check_ctor_get),
        ('双引号转义 ""Xxx""', check_double_quote),
        ("中文文案括号", check_cn_parens),
        ("object 内 companion", check_private_companion),
    ]
    # 提示：可能误报（同名嵌套类型静态分析判不准），不阻塞提交
    soft = [
        ("import 包名可疑", check_imports),
        ("全限定名可疑", check_fq_names),
        ("lambda 内调 @Composable", check_composable_lambdas),
    ]

    failed = False
    for title, fn in hard:
        r = fn()
        if r:
            failed = True
            print(f"❌ {title}: {len(r)} 处")
            for x in r[:12]:
                print(f"     {x}")
            if len(r) > 12:
                print(f"     ... 还有 {len(r) - 12} 处")
        else:
            print(f"✅ {title}")

    for title, fn in soft:
        r = fn()
        if r:
            # 只提示不失败：同名嵌套类型（如 Claimed 在 CheckinResult 和
            # Credits 里都有）会让静态分析把外层认错，误报率高。
            # 这类问题编译器会准确报出，交给 CI 更可靠。
            print(f"⚠️  {title}: {len(r)} 处（可能是误报，以编译器为准）")
            for x in r[:4]:
                print(f"     {x}")
        else:
            print(f"✅ {title}")

    if failed:
        print("\n有硬错误，修完再提交。")
    else:
        print("\n硬检查全部通过。")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
