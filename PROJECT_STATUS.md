# Ribbon 网关 · 项目状态

> 最后更新：2026-11-28（0→1 全面重审 + 修复进行中）

## 规模

- **约 123 个 Kotlin 文件**
- **12 个在册渠道**，注册见 `channel/ChannelRegistry.kt`（含 WorkBuddy 国际版）
- 渠道调参模块已整体删除（用户裁决），参数一律裸常量

## 构建

本机**没有 JDK 和 Android SDK**，编译验证只能走 GitHub Actions：

```bash
cd /sdcard/AI工作区/ribbon-gateway
git add -A && git commit -m "<说明>"
# push 由 verifier 负责，Lead 不直接 push
```

工作流 `.github/workflows/android-build.yml` 跑 `./gradlew assembleDebug`。
产物 artifact `ribbon-gateway-debug`，下载到 `/sdcard/Download/DSH-Go/`。

**没装到手机能起，不算做完。**

## 验收标准与坑

动手前先读 [AGENTS.md](./AGENTS.md)。七条用户下达的验收标准、会静默出错的坑
都在那里，优先级高于本文。

## 架构

```
channel/           渠道契约（三接口分离）
├── Channel.kt             身份与能力 + ChatChannel + CredentialChannel
├── ChannelCapabilities.kt 能力标识（集中）
├── ErrorClassifier.kt     错误分类（单一入口）
├── ChannelRegistry.kt     注册表
└── impl/                  渠道实现
    └── auth/              登录协议（轮询/PKCE/短信/cosy 编码）

core/              基础设施
├── RLog.kt                唯一日志入口
├── RefreshScheduler.kt    续期调度
└── TimeSource.kt          唯一时间入口

net/               网络
├── Http.kt                OkHttp 单例
├── Crypto.kt              SHA256/HMAC/pctEncode
└── SseParser.kt           SSE 拆帧（全渠道共用）

server/            网关
├── GatewayServer.kt       HTTP 服务（收/鉴权/分发/failover）
├── Router.kt              选号（模型解析 + 熔断 + 路由组）
├── Forwarder.kt           转发（SSE + 非流式聚合 + 错误归一）
├── GatewayRuntime.kt      运行时状态
└── InFlight.kt            在途请求

store/             存储
├── Account.kt             账号模型
├── AccountPool.kt         账号池（原子写）
├── AccountStore.kt        续期/额度/签到编排
├── RoutingGroups.kt       路由组
└── StickySession.kt       会话粘性

data/              数据层
├── ModelCatalog.kt        模型目录
├── DailyLogStore.kt       每日统计
├── CircuitBreaker.kt      熔断器
└── ConcurrencyGate.kt     并发限流

ui/                界面
├── MainActivity.kt        入口（5 个 tab）
├── LoginDialog.kt         登录弹窗
├── LoginPanels.kt         登录面板
├── WebLoginActivity.kt    内置浏览器
└── screen/                各页面
```

## 渠道登录方式

| 登录方式 | 渠道 |
|---|---|
| **SMS** | AutoClaw、Loomy |
| **DEVICE_CODE** | MiniMax Code |
| **OAUTH** | TRAE、Qoder、Dumate 搭子、千问办公、WorkBuddy、WorkBuddy 国际版 |
| **COOKIE** | Raccoon、Xfyun（讯飞星辰）、Meoo |

**在册渠道全部有真实登录，没有 BROWSER 兜底。**

真源：旧项目 `ap-aggregator-open`、参考项目 `reference/xdpool`、
GitHub magpie 渠道仓库。协议以真源为准但分辨好坏（AGENTS 0.3），
桌面端假设不照搬。

## 已知限制

当前无已知限制项。

## 0→1 重审结论（2026-11-28）

三路审计（核心链路 / 渠道实现 / UI+构建）确认：
- **可信地基**：net 加密/签名/SSE、数据模型、三接口契约、RLog。
- **需大修**：GatewayServer（启停/failover/鉴权注入）、AccountPool（原子写）、
  AccountStore（uid 键/写回基底/签到查询分离）、RefreshScheduler（醒来补续）。
- **重建中**：账号健康状态写回、后台任务执行层、每日统计持久化、策略设置消费。
- **渠道清理**：国际版渠道（`buddy_intl`）仍在册并注册于 `ChannelRegistry`；
  0→1 审计时记的「不再注册」与代码不符，以代码为准。

修复已全部落地：gateway / channel-p0 / store-keepalive / ui 四路。
详见 [ISSUES.md](./ISSUES.md)。