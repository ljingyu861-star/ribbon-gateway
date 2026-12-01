# AGENTS.md —— 给 AI 执行者的入口

> 人类请读 [README](./README.md) 与 [PROJECT_STATUS.md](./PROJECT_STATUS.md)。
> 这份只回答两件事：**你现在该读哪一份**，以及**忘了哪一条会静默出错**。
>
> 本项目是**手机端 Android 应用**（Kotlin + Compose），不是桌面客户端，也不是 Node 插件。
> 下面每一条都按「手机端能跑、能被用户点到」来写。

---

## 零、本项目的产品规格（七条，优先级高于本文其余部分）

> 这一节是**用户直接下达的验收标准**，不是建议。任何改动如果让下面任一条退化，
> 就算编译通过、出得了包，也是**不合格**。
>
> 每条都给了「判据」—— 能当场查出来的字段或文件。写不出判据的改动不要提交。

### 0.1 登录一律是真登录，不许造假

**要什么**：27 个渠道的 `loginKind` 必须与真源（旧项目或参考项目）的实现一致。
渠道类里必须真的实现对应协议，UI 必须真的调用它。

**为什么**：用户明确说过「登录全是假的，没有一个渠道能登录，别再写假的功能给我了」。
造假账号（如 `uid = "login-<毫秒>"`）会让账号列表无法区分多号、续期拿不到 refresh_token、
同一渠道多号永远显示「正常」。

**判据**：

- 每个渠道的 `loginKind` 都能说出**出处行号**（旧项目 `XxxClient.kt:N` 或参考项目
  `pack.js:N` / `channel-roster.ts:N`）。说不出出处 = 别改，保持真源的值。
- `LoginKind.SMS` 的渠道必须 `implements SmsProtocol`，`OAUTH` 的必须能从
  `channel as? OAuthProtocol` 拿到实例，`COOKIE` 的必须实现 `loginFromCookie`。
  **声明了类型却没有实现**，点登录直接抛错。
- UI 层必须走共享层接口，**不允许**从回调 URL 里抠一段当 token 存号。

### 0.2 真源没有的端点，返回 null，不许编造

**要什么**：额度 / 签到 / 续期 / 模型列表，如果两个真源都没给端点，就返回 `null`，
并在注释里写清原因。

**为什么**：编造端点会发出真实请求拿到 404，比「不显示额度」更难排查 ——
用户看到的是「失败」，而真实原因是「这个端点不存在」。

**判据**：`credits()` / `checkin()` / `refresh()` 返回 `null` 时，
该渠道文件里必须能找到注释说明「两个真源都没有这个端点」。

### 0.3 协议以真源为准，但分辨好坏

**要什么**：上游协议契约（端点 / 报文 / 签名 / 请求头）以真源为准——旧项目优先，
参考项目补充。但**不盲抄**：真源是电脑端产品，桌面假设（loopback 回调、读桌面
客户端 cookie、Activity 编排）该丢就丢，按手机端合理做法写；过时的 workaround
要识别出来，不照搬。

**判据**：协议字段与真源一致（能说出依据）；桌面假设不残留。
旧项目有的契约字段（如 `device_id`、`X-App-Id`、签名算法），不要因为参考项目没写就删掉。

### 0.4 UI 一个功能保持一个入口

**要什么**：不要因为「已有 UI 了，再加一个入口更明显」就重复加入口。
已有卡片、已有按钮的，只把后端对接上去。

**判据**：同一个动作在界面上只能有一个入口。新增横向按钮栏、重复的卡片 = 违规。
渠道专属任务页用 `ui/screen/channels/AutomationPage.kt` 统一分发，
不要在 `ChannelsPage.kt` 里另开一套。

### 0.5 注释只写这段代码是干嘛的

**要什么**：注释写「这段代码做什么」，**不写**踩坑叙事、实测过程、长解释，
**也不写**「对照旧项目 Xxx.kt:N」「参考项目 pack.js:N」这类真源出处——这是新项目。

**判据**：注释里不应出现「之前…」「实测发现…」「因为…所以这里…」「旧项目/参考项目」这类叙事。
一句话能说完的，不要三行。

### 0.6 禁止用脚本改代码，禁用脚本检查

**要什么**：改代码只用 `read` / `edit` / `write`，**不用** python / sed / awk 改文件。
检查只用**单次** `grep` 和 `read`，**不写** for 循环批量扫、不写 python 聚合统计。

**判据**：改动不来自脚本。`grep -c` / `wc -l` 这种一次性统计可以，
`for f in *.kt; do grep ...; done` 不行。

### 0.7 渠道参数用裸常量

**要什么**：渠道调参模块已整体删除（用户裁决）。域名、端点路径、UA、版本号
一律写裸常量（`private const val` / `private val`），默认值即唯一值。

**判据**：代码里不应出现 `ChannelTuning` 引用；端点/域名集中在渠道文件顶部的常量区。

---

## 一、先定位你在哪一步

别从头读到尾。先看自己在哪一格，只读那一格指的文件。

| 你在做什么 | 必读（按顺序） | 做完的判据 |
|---|---|---|
| **还没开工**，手上只有这个仓库 | [README.md](./README.md) → 本文件 → [PROJECT_STATUS.md](./PROJECT_STATUS.md) | 能说清「网关是什么、27 个渠道怎么接、真源在哪」 |
| **要加一个新渠道** | `channel/Channel.kt`（三接口）→ `channel/ChannelRegistry.kt` → 任意一个已有渠道的实现 | 渠道出现在 `ChannelsPage` 的列表里，登录入口能点 |
| **要改某个渠道的登录** | `channel/auth/` 下对应的协议接口 → `ui/LoginDialog.kt` 的分支 → 该渠道文件 | 登录走的是真协议，存的账号有真实 uid / refresh_token |
| **要改某个渠道的额度/签到** | 该渠道文件的 `credits()` / `checkin()` → `channel/Channel.kt` 的 `Credits` / `CheckinResult` | 返回值字段与真源一致，缺字段不编造 |
| **要改界面** | `ui/screen/` 下对应页面 | 一个功能一个入口，不重复加 |
| **要出包** | [PROJECT_STATUS.md](./PROJECT_STATUS.md) 的「构建」一节 + 第三节命令 | 拿到 APK，装到手机能起 |

**最容易漏的是第 2 行。** 加渠道只要两处：`channel/impl/` 下写实现 +
`ChannelRegistry.kt` 里加一行 `register(...)`。**不需要**改 App.kt、LoginDialog、
设置页 —— 界面是按注册表自动生成的，在别处乱加只会重复。

---

## 二、会静默出错的坑

「症状」列照着你看到的现象查；「判据」是正确做法；「出处」是完整论证。

| # | 症状 | 判据 | 出处 |
|---|---|---|---|
| 1 | 点登录报「暂不支持短信登录 / 设备码登录」，或渠道标了 `SMS` 却没有任何 `SmsProtocol` 实现 | `loginKind` 必须与真源一致，且渠道类要真的 `implements` 对应协议 | 0.1 |
| 2 | 登录成功但账号列表里 uid 是 `login-<毫秒>`，同渠道多号无法区分，续期永远失败 | UI 必须走 `OAuthProtocol` / `SmsProtocol` / `CookieLoginChannel`，**不许**从回调 URL 抠 token 存号 | 0.1 |
| 3 | 渠道文件里实现了 `buildAuthUrl` / `parseCallback` / `exchange`，但一个都不会被调用 | UI 的分支必须取到协议实例并调用 `complete(payload)`；没接上就报「授权流程还没接上」 | 0.1 |
| 4 | 渠道改了 `loginKind`，但 UI 的 `when (channel.loginKind)` 没有对应分支 | `LoginDialog.kt` 的六个分支（NONE/BROWSER/SMS/DEVICE_CODE/OAUTH/COOKIE）必须覆盖当前所有 `LoginKind` 值 | 0.1 |
| 5 | 额度条永远 100%，或空账号反而排到队首 | `Credits` / 额度窗口的 `used` **必填**且是有限数字 —— 它也是路由排序输入，漏了按 0% 算 | `server/Router.kt` 的 `creditsRankOf` |
| 6 | 对话报 `Signature invalid` / 业务码 101，或上游 80000「登录异常」 | 请求头与签名要按真源逐字对齐：该带的头（`X-App-Id`、`X-Device-Mid`、mavis 四件套）不能漏，**不能把 cookie 当 Bearer 发** | 0.3 |
| 7 | 对话报 400「model not found」 | 上游只认真实模型 id。用户可能写 `provider/model` 或友好名，`Router` 解析出的 `resolution.model` 必须写回 body | `server/GatewayServer.kt` |
| 8 | 上游是 Anthropic / 非 OpenAI 协议，直发 OpenAI body 必然 400 | 渠道内自己转：`buildAnthropicBody`（OpenAI→上游）+ SSE 逐帧转回 OpenAI chunk，**不能**原样透传 | `MiniMaxChannel.kt` / `ZCodeChannel.kt` |
| 9 | 轮询型登录界面永远停在「等待用户输入」，取消/过期不显示 | 轮询里**必须**捕获终止型错误并显示，不能 `runCatching` 吞掉 | `ui/LoginPanels.kt` 的 `DeviceCodeLoginPanel` |
| 10 | 关了授权页后登录永远不完成 | poll 型渠道（`waitForCallback=false`）没有回调 URL，必须在**关闭路径**里调 `complete(null)` | `ui/LoginDialog.kt` 的 OAUTH 分支 |
| 11 | 共用一个共享登录实现的渠道，一个能登一个不能登 | 共享层里按 `provider` 分派域名 / UA / 平台标识，**不能写死默认值**让所有渠道打同一个站 | `channel/auth/BuddyLogin.kt` |
| 12 | 国际版账号请求打到国内域名，回 401 | 国/际站账号池不互通，每个渠道用自己的域名和自己的会话 cookie | 0.3 |
| 13 | UI 现场生成的 PKCE / DPoP 与授权 URL 里的不是同一套，续期必废 | 会话（PKCE verifier、DPoP 密钥、ticket id、state）必须由**一次** `start()` 生成并落盘，UI 不要再生成一份 | `CodeArtsChannel.kt` |
| 14 | 额度显示「已用光」，但账号其实还有额度 | `balance` / `remaining` 缺失**必须判失败**，不得回落到 0 —— 0 的语义是「已用光」 | 0.2 |
| 15 | 改了代码重装，行为一点没变 | 看是否真的提交并推到了 CI；本机没有 JDK/SDK，**只能**靠 GitHub Actions 编译验证 | 第三节 |
| 16 | 加了账号，第一个账号的数据变了 / 串号 | 一切按账号落盘的东西，文件名必须带账号；**不要用模块级变量存 per-account 状态** —— 同进程跑所有账号 | `store/AccountPool.kt` |
| 17 | 某一个模型报错，整个账号（甚至所有账号）被停用 | 模型级错误返回 **403 / 404**，不是 401。401 可重试 ⇒ 会 failover 到每一个账号，每个都标登录失效 | `channel/ErrorClassifier.kt` |
| 18 | 流式输出卡住 / 只有第一段就结束 | 不要在渠道里把整条回复读干再返回；用 `SseParser` 边收边转，管道交给 `Forwarder` | `net/SseParser.kt` |
| 19 | 改了代码提交，CI 说没有变化 | 先确认提交内容；CI 的 artifact 名是 `ribbon-gateway-debug`，按 run id 下载 | 第三节 |
| 20 | 上游按模型限流，并发稍高就返回「model concurrency limit exceeded」 | 渠道在 `ChannelCapabilities` 里声明 `serializeUpstream = true`，`GatewayServer` 会按「渠道+模型」加锁排队 | `ZCodeChannel.kt` |
| 21 | 同一个渠道同时实现 `SmsProtocol` 和 `CookieLoginChannel`，登录面板选错分支 | 一个渠道一种登录方式。有冲突时按 0.3 定唯一真源，另一个实现删掉或保留为兜底但不加 UI 入口 | 0.1 |
| 22 | 把上游的原始响应直接交给 `Forwarder`，错误 JSON 被当成流内容，界面显示空回复 | 渠道自己判 `Content-Type`：非 SSE 或业务码报错要转成 `ChatResult.Failed`，**不能**把错误 JSON 当流交出去 | `LoomyChannel.kt` |
| 23 | 「已声明支持签到」但点了没反应 | `capabilities.checkin.daily=true` 必须有对应的 `checkin()` 实现；只有声明没有实现，界面会留一个按了没反应的入口 | `ChannelCapabilities.kt` |
| 24 | 渠道参数散落在函数体里，改一处漏一处 | 域名 / 端点 / UA / 版本号集中在渠道文件顶部裸常量区（调参模块已删，不再走 ChannelTuning） | 0.7 |
| 25 | 为「让登录能点」把无实现的渠道谎报成 BROWSER | 查清两个真源有没有实现。**都没有**就保持现状并在注释里写明「无可用登录方式」，不要为了能点而谎报 | 0.1 / 0.2 |

**补充两条只在构建侧出现的：**

| # | 症状 | 判据 | 出处 |
|---|---|---|---|
| 26 | 本机跑 `./gradlew` 报没有 JDK / Android SDK | 本机**没有** JDK 与 Android SDK，只能推 GitHub Actions 编译；不要在本机反复试构建 | 第三节 |
| 27 | 图标全是字母「A」，背景图不显示 | 渠道图标是 `res/mipmap-xhdpi/ic_ch_<id>.png`，背景图是 `res/drawable-nodpi/bg_hero.png`；缺了就补资源，不要改代码绕过 | 资源目录 |

---

## 三、命令

本机**没有 JDK 和 Android SDK**，编译验证只能走 GitHub Actions。

### 推 CI 构建

```bash
cd /sdcard/AI工作区/ribbon-gateway
git add -A
git commit -m "<改动说明>"
git push origin HEAD        # 由 verifier 负责推送，Lead 不要直接 push
```

CI 工作流：`.github/workflows/android-build.yml`，跑 `./gradlew assembleDebug --no-daemon --stacktrace`。

### 拿构建结果

```bash
# 查最近一次 run id
python3 /tmp/dl.py <owner/repo> <run_id>     # 302 重定向，需要 NoRedirect opener
```

产物 artifact 名 `ribbon-gateway-debug`，下载到 `/sdcard/Download/DSH-Go/`。

### 只读检查（不写脚本）

```bash
# 单个文件的括号配平（一次性统计，不是批量扫描）
grep -o '{' path/to/File.kt | wc -l
grep -o '}' path/to/File.kt | wc -l

# 找某个标识符的定义处
grep -n 'identifier' path/to/File.kt

# 看注册表里登记了哪些渠道
grep -n 'register(' channel/ChannelRegistry.kt
```

⚠ **不要**写 `for f in *.kt; do ...; done` 这类批量扫描，也不要写 python 脚本做聚合统计。
需要跨文件确认时，逐个 `read`。

---

## 四、两个交付门

**门 1 · 代码交付**（给用户能装之前）

```
□ 该渠道的 loginKind 有出处行号（旧项目或参考项目）
□ 渠道类真的实现了对应协议，UI 真的调用了它
□ 无实现的端点返回 null，且注释里写了原因
□ 注释只写「这段代码是干嘛的」，没有叙事
□ 改动没用脚本改、没用脚本检查
□ 括号配平，符号定义处都在
```

**门 2 · 出包**（说「做完了」之前）

```
□ 提交已推到 CI，构建成功
□ APK 已下载到 /sdcard/Download/DSH-Go/
□ 装到手机能起，登录入口能点
```

⚠ **没过门 2 不许说「做完了」。** 只提交过就说做完，是在用印象代替验证。

---

## 五、渠道怎么复刻

27 个渠道，**每个渠道一个文件**：`channel/impl/XxxChannel.kt`。

### 加渠道的两步

1. 在 `channel/impl/` 下写 `XxxChannel.kt`，实现 [Channel]（需要对话再实现 [ChatChannel]，
   需要凭据生命周期再实现 [CredentialChannel]）。
2. 在 [ChannelRegistry.kt](./channel/ChannelRegistry.kt) 的 `init` 里加一行 `register(...)`。

界面按注册表自动生成登录入口，**不需要**改别处。

### 三接口分离

| 接口 | 管什么 | 渠道什么时候实现 |
|---|---|---|
| [Channel](./channel/Channel.kt) | 身份与能力（`id` / `displayName` / `loginKind` / `capabilities` / `fetchModels`） | 每个渠道都要 |
| [ChatChannel](./channel/ChatChannel.kt) | 对话（`chat()`，返回 `ChatResult`） | 提供对话的渠道 |
| [CredentialChannel](./channel/CredentialChannel.kt) | 凭据生命周期（`refresh()` / `credits()` / `checkin()`） | 有这些能力的渠道 |

**不要**把对话逻辑塞进 `Channel` 的默认实现里。三接口分离的意义就是
「一个渠道可以只接对话不接额度」，硬塞进基类会让所有渠道都背上不需要的能力。

### 登录协议在 `channel/auth/`

| 文件 | 是什么 | 谁用 |
|---|---|---|
| [SmsProtocol.kt](./channel/auth/SmsProtocol.kt) | 发码 + 提交换账号 | AutoClaw、AutoClawCN、Loomy、Raccoon |
| [OAuthProtocol.kt](./channel/auth/OAuthLoopback.kt) | `start()` 拿授权地址，`complete(payload)` 换票 | CodeArts（码道云）、Trae、QoderCN、Dumate、MiniMax、QwenOffice、WorkBuddy |
| [DeviceCodeProtocol.kt](./channel/auth/DeviceCodeProtocol.kt) | 生成码 + 轮询换账号 | MiniMax |
| [CookieLoginChannel.kt](./channel/auth/CookieCredential.kt) | 从 cookie 换票（定义在 CookieCredential.kt 内） | 登录方式是 COOKIE 的渠道；SMS / OAUTH 渠道也常保留一份作兜底入口 |
| [OAuthLoopback.kt](./channel/auth/OAuthLoopback.kt) | loopback 端口 / 回调前缀 / 换票通用件 | OAUTH 渠道 |
| [Pkce.kt](./channel/auth/Pkce.kt) / [DPoP.kt](./channel/auth/DPoP.kt) | PKCE 与 DPoP 密钥 | CodeArts |
| [TraeLogin.kt](./channel/auth/TraeLogin.kt) / [BuddyLogin.kt](./channel/auth/BuddyLogin.kt) / [LoomyLogin.kt](./channel/auth/LoomyLogin.kt) | 渠道专属登录流程 | 对应渠道 |
| [CookieCredential.kt](./channel/auth/CookieCredential.kt) | cookie 分段清洗 / 域名映射 / 通用兜底取 token | BROWSER 与 COOKIE 渠道 |

**新增一种登录方式**时：先在 `channel/auth/` 加协议接口，再在各渠道实现，
最后在 `ui/LoginDialog.kt` 加分支。协议接口是共享层，渠道只实现不重复写流程。

### 登录方式的判定顺序

1. 旧项目有这个渠道 → 照抄旧项目的 `loginKind` 与实现（`ap-aggregator-open/.../upstream/XxxClient.kt`）。
2. 旧项目没有、参考项目有 → 照参考项目（`reference/xdpool/pack.js` 与 `channel-roster.ts`）。
3. 两者都没有实现、只有 roster 元数据 → **保持现状**，注释写明「无可用登录方式」。
   不要为了「能点登录」而谎报成 BROWSER。

---

## 六、文档地图

| 文件 | 管什么 | 什么时候读 |
|---|---|---|
| [README.md](./README.md) | 项目是什么、怎么用 | 第一次接触时 |
| [PROJECT_STATUS.md](./PROJECT_STATUS.md) | 架构地图、渠道实现状态、构建方式 | 要改架构 / 加渠道 / 出包时 |
| [AGENTS.md](./AGENTS.md) | 本文件：验收标准与静默出错的坑 | **每次动手前** |
| `channel/Channel.kt` | 三接口契约（字段级） | 写渠道实现时 |
| `channel/ChannelCapabilities.kt` | 能力标识（哪些字段写错会关掉能力） | 改能力声明时 |
| `ui/LoginDialog.kt` | 登录分支（六种 loginKind） | 改登录时 |
| `server/GatewayServer.kt` | 网关入口（闸门 / 串行锁 / 记录） | 改转发逻辑时 |

---

## 七、手机端与桌面端的差别（这一节是本项目独有的）

两个真源都是**电脑端**的：旧项目是 Android 抓包工具，参考项目是 Node 插件。
照抄协议没问题，但下面这些地方**不能照抄**。

### 7.1 没有桌面客户端的本地登录态可读

参考项目能直接读 `%APPDATA%\...\cookies.json` 复用桌面客户端登录（它的 0.3 节）。
**手机上没有这条路**：我们的 App 就是那个客户端，不存在「另一个更权威的客户端」。
所以登录必须自己完成，不能指望「读到别人的登录态」。

### 7.2 loopback 回调在手机上不可靠

参考项目用 `http://127.0.0.1:<port>/callback` 收 OAuth 回调。手机上的问题：

- App 可能被系统随时冻结，本地 HTTP 服务会断
- 浏览器和 App 是**两个进程**，切回来时端口可能已经释放
- 部分渠道的授权页在外部浏览器里，回跳不到我们的 WebView

**做法**：`OAuthProtocol.start()` 返回的 `waitForCallback` 就是给这个用的 ——
`false` 表示上游不回调本机，靠 `complete(null)` 内部轮询。
能在 App 内 WebView 完成的，用 WebView 拦 `callbackPrefix`；
必须外部浏览器的，走 poll 型。

### 7.3 Cookie 要从 WebView 里取，不是从浏览器 profile 里读

参考项目开一次性 Chromium profile 再从 CDP 取 Cookie。我们的做法是
`ui/WebLoginActivity.kt` 里的内置 WebView + `CookieManager`。

**注意**：

- `cookieDomain` 必须带 scheme（`https://x.com`），bare host 会让
  `URI(x).host` 返回 null，`hostBelongsTo` / `clearLoginCookiesFor` 全部失效
- 跨域 cookie（如豆包的 `sessionid` 在 `.bytedance.com`）可能取不全 ——
  取不全时如实返回 null 并日志写明缺哪个，**不要拿半个 cookie 当登录成功**
- `monkeycode_ai_session` 这类会话名是渠道固定的，不要在共享层按站点写分支

### 7.4 没有 `node`，逻辑要落到 Kotlin

参考项目里 `solveChallenge`（PoW 验证码）、SSE 解析、签名算法都是 `.mjs`。
手机上要**逐行翻译成 Kotlin**，放到渠道文件或 `channel/auth/` 下的共享件里。

已翻译好的通用件：

| 参考项目模块 | 本项目的 Kotlin 对应 |
|---|---|
| `src/oauth-pkce.mjs` | `channel/auth/Pkce.kt` + `channel/auth/OAuthLoopback.kt` |
| `src/openai-sse.mjs` | `net/SseParser.kt` |
| `src/rotation-captcha.mjs` | 无（需要时为该渠道单独写） |
| PoW `solveChallenge` | `channel/impl/MonkeyCodeChannel.kt` 里的 `fnv1a32` / `prng` / `solveOne`（monkeycode 的验证码题） |

### 7.5 长任务会被系统杀掉

参考项目是常驻 Node 进程。手机上有 Doze / 后台限制：

- 网关服务靠 `GatewayService.kt`（前台服务）+ `ReviveAlarm.kt`（闹钟拉起）
- 续期靠 `core/RefreshScheduler.kt`（1 小时提前 + 抖动 + 双档重试）
- **不要把长任务塞进 `LaunchedEffect`**：App 一进后台就被取消。需要跨后台的，
  交给前台服务里的协程

### 7.6 用户能直接看到错误

桌面插件的错误进日志；我们的错误直接弹在手机屏幕上。所以：

- 错误消息要能指导下一步动作（「请重新登录」而不是「请求失败」）
- 不要把上游原始 JSON 直接弹给用户
- 密码 / 验证码 / 密钥**绝不**进 Toast、日志、错误消息

### 7.7 APK 是交付物，不是 npm 包

参考项目的交付是 `npm publish` + Release。我们的交付是**一个能装到手机的 APK**：

- 本机没有 JDK / SDK，必须推 GitHub Actions
- 产物在 Actions artifact `ribbon-gateway-debug`
- 下载到 `/sdcard/Download/DSH-Go/`
- **没装到手机能起，就不算做完**（门 2）

---

## 八、这份文件的维护规矩

1. **任何新增/改写一条「会静默出错」的结论，就在第二节加一行**（症状 → 判据 → 出处）。
   不加的后果：这张表会慢慢过期，而 AI 会照样信它。
2. 第二节只放一句话判据，**论证留在出处那一份**。别在这里复制长段落 —— 两份会打架。
3. 新增一份文档，就要在第六节加一行，并说明「什么时候读」。
4. 判据要能**当场验证**（能跑的命令、能看的字段）。写不成判据的，是感想，不是规矩。

---

## 九、脱敏

> **仓库会推到 GitHub。** 把带真手机号的那次提交删掉不算数 ——
> 历史里那份还在，任何人 `git log -p`、下载任意旧 commit 都能看到。

### 必须脱的

| 类 | 例子 | 为什么 |
|---|---|---|
| **真凭证** | `sk-…` / `eyJ…` JWT / 带值的 `Cookie` / `refresh_token` | 等于账号被人用；**公开即视为已泄露，只能轮换**，删掉不算 |
| **个人身份** | 手机号、邮箱、真实昵称 | 会被爬 |
| **内网 / 本机** | `192.168.x.x`、`C:\Users\<登录名>`、手机内部存储绝对路径 | 机器指纹 + 内网拓扑 |
| **上游账号标识** | 上游 `user_id`、未公开的接口地址 / 封顶 | 业务敏感 |

**不用脱的**：相对路径、项目约定的端口、示例域名（`example.com`）、已经打码的串。

### 判据

```bash
# 提交前扫暂存区，0 = 干净
git diff --cached | grep -nE 'sk-[A-Za-z0-9]{20,}|eyJ[A-Za-z0-9_-]{20,}'
```

密码、验证码、密钥**绝不进日志、错误消息、返回值**——不只是脱敏问题，
是会被写进日志文件、被用户截图、被崩溃上报带走。
