# Ribbon 网关

把多个 AI 渠道的模型，聚合成一个 **OpenAI 兼容的本地网关**，装在 Android 手机上。

手机上有了一堆 AI 客户端，每个都要单独登录、单独记额度、单独看限流。
Ribbon 把这些账号统一收进来，对外只暴露一个 `http://127.0.0.1:<端口>/v1`：
任何支持 OpenAI 协议的客户端（IDE 插件、聊天工具、脚本）填这个地址就能用，
背后自动选号、自动换号、自动续期。

## 它解决什么

| 问题 | Ribbon 的做法 |
|---|---|
| 多种渠道各有登录方式 | 统一登录入口，登录方式按渠道自动判定 |
| 不知道哪个号还有额度 | 额度卡片 + 额度排序，优先用剩得多的 |
| 某个号限流了要手动换 | 429 / 额度耗尽自动 failover 到下一个号 |
| 凭据过期了要重登 | 到期前 1 小时自动续期，失败的进续期日志 |
| 不知道请求花在哪个渠道 | 请求日志、每日统计、实时流向图 |

## 快速开始

1. 装 APK（release 页或 CI artifact `ribbon-gateway-debug`）
2. 打开 App，**渠道** tab → 选一个渠道 → 点登录
3. 登录成功后账号出现在列表里，额度会自动拉取
4. **设置** → 看网关端口，默认 `127.0.0.1:8790`
5. 客户端里把 API Base 填 `http://127.0.0.1:8790/v1`，模型名填渠道/模型或直接填模型名

## 支持的渠道

当前在册 12 个渠道，按登录方式分组：

- **短信登录（SMS）**：AutoClaw、Loomy
- **设备码登录（DEVICE_CODE）**：MiniMax Code
- **OAuth 授权（OAUTH）**：TRAE、Qoder、Dumate 搭子、千问办公、
  WorkBuddy、WorkBuddy 国际版
- **Cookie 登录（COOKIE）**：Raccoon、Xfyun（讯飞星辰）、Meoo

**所有在册渠道都是真实登录**，没有网页兜底 —— 每个渠道的 `loginKind`
与对应协议实现都已对齐。

具体每个渠道的额度 / 签到 / 续期支持情况见 [PROJECT_STATUS.md](./PROJECT_STATUS.md)。

## 界面

五个 tab：

- **控制台** —— 对话测试
- **渠道** —— 账号列表、额度、登录、活动任务
- **模型** —— 模型列表、同步、校验
- **日志** —— 请求日志、原始日志、统计
- **设置** —— 网关、网络、策略、保活、韧性、访问控制

实时流向图在**控制台** tab（在途请求的实时走向），不在日志 tab。

## 开发

**动手前先读 [AGENTS.md](./AGENTS.md)** —— 七条验收标准、27 条会静默出错的坑都在那里。

架构地图与渠道实现状态见 [PROJECT_STATUS.md](./PROJECT_STATUS.md)。

### 构建

本机没有 JDK 和 Android SDK，编译验证只能走 GitHub Actions：

```bash
git add -A && git commit -m "<说明>"
# push 由 verifier 负责
```

工作流 `.github/workflows/android-build.yml`，产物 artifact `ribbon-gateway-debug`，
下载到 `/sdcard/Download/DSH-Go/`。

### 环境

- Kotlin 2.4.21 + Jetpack Compose
- `compileSdk = 37`，`minSdk = 26`，Java 17
- OkHttp 5.5.1，org.json

## 许可

私有项目。
