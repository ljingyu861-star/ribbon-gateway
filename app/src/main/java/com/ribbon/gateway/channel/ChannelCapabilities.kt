package com.ribbon.gateway.channel

/**
 * 渠道能力标识。**集中在这里，不散落在 Channel 接口里**。
 *
 * 能力标识（签到形态、续期策略、积分/流式/工具支持等）如果混进协议接口，
 * 加一个渠道要读几十个字段才知道该覆盖哪些，改一个通用行为要动所有渠道文件。
 *
 * 这里拆成**一个数据类**，每个渠道声明一个实例。
 * Channel 接口只保留「我是谁、怎么发请求」，能力标识走这里。
 *
 * ## 三类能力
 * 1. **签到（Checkin）** —— 每日签到、活动任务、积分领取
 * 2. **续期（Refresh）** —— 凭据刷新、续期策略
 * 3. **展示（Display）** —— 界面要不要显示某个入口
 */
data class ChannelCapabilities(
    /** 签到能力。null 表示这个渠道没有签到。 */
    val checkin: CheckinCapability? = null,

    /** 续期能力。null 表示凭据永久有效或不需要续期。 */
    val refresh: RefreshCapability? = null,

    /** 是否支持积分查询。 */
    val supportsCredits: Boolean = false,

    /** 是否支持模型列表拉取（而不是本地写死）。 */
    val supportsModelList: Boolean = true,

    /** 是否支持流式响应。 */
    val supportsStreaming: Boolean = true,

    /** 是否支持工具调用（function calling）。 */
    val supportsTools: Boolean = false,

    /** 是否支持图片输入。 */
    val supportsImages: Boolean = false,

    /** 是否支持推理强度参数（reasoning_effort）。 */
    val supportsReasoningEffort: Boolean = false,

    /** 会话粘性：同一个对话是否必须留在同一个账号上（上游缓存按账号隔离）。 */
    val stickySession: Boolean = false,

    /** 额度单位（如「积分」「tokens」）。空串表示不显示单位。 */
    val creditUnit: String = "",

    /** 同渠道同模型是否必须串行发车（上游按模型限流）。 */
    val serializeUpstream: Boolean = false,
) {
    // ── 派生读法 ────────────────────────────────────────────────────
    // 这些是从 checkin / refresh 推出来的，不能放进主构造参数：
    // data class 的主构造参数只能声明存储属性，写 `val x: Boolean get() = ...`
    // 是语法错误（Expecting comma or ')'）。

    /** 签到是否按活动灰度下发（查不到活动 ≠ 不支持签到）。 */
    val checkinActivityScoped: Boolean get() = checkin?.activityScoped == true

    /** 是否支持签到（便捷读法，等价于 checkin != null && checkin.daily）。 */
    val supportsCheckin: Boolean get() = checkin?.daily == true

    /** 积分是否由服务端自动发放（不需要手动签到）。 */
    val autoDailyGrant: Boolean get() = checkin?.autoDailyGrant == true

    /** 是否支持续期。 */
    val supportsRefresh: Boolean get() = refresh?.supported == true
}

/**
 * 签到能力。
 *
 * @param daily 是否有每日签到接口。
 * @param repeatable 一天内是否可多次签到（多数渠道一天一次）。
 * @param activityScoped 活动是否按账号灰度下发（查不到活动≠不支持签到）。
 * @param autoDailyGrant 积分是否由服务端自动发放（不需要手动签到）。
 */
data class CheckinCapability(
    val daily: Boolean = false,
    val repeatable: Boolean = false,
    val activityScoped: Boolean = false,
    val autoDailyGrant: Boolean = false,
)

/**
 * 续期能力。
 *
 * @param supported 是否支持续期。
 * @param oneShot refresh_token 是否一次性（用一次就作废，必须立即写回）。
 * @param lifespanMs 凭据寿命（毫秒）。用于计算续期提前量。
 * @param renewAtPercent 寿命的百分之多少时开始续期（触发计算按 1..99 夹取）。
 * @param mode 续期方式。
 */
data class RefreshCapability(
    val supported: Boolean = false,
    val oneShot: Boolean = false,
    val lifespanMs: Long = 0L,
    val renewAtPercent: Int = 50,
    val mode: RefreshMode = RefreshMode.TOKEN,
) {
    enum class RefreshMode {
        /** 用 refresh_token 换新的 access_token。 */
        TOKEN,

        /** 用 AK/SK/ST 三元组换新的（华为云）。 */
        STS,

        /** 重新扫码登录。 */
        RE_LOGIN,

        /** 固定到期点：续期只换票、不延长有效期（expires_at 不变），到点仍需重新登录。 */
        FIXED,
    }

    /** 是否固定到期点（续期不续命），等价于 mode == FIXED。 */
    val isFixedExpiry: Boolean get() = mode == RefreshMode.FIXED
}

/**
 * 从 Channel 接口读出能力标识。
 *
 * 用法：`val caps = capabilitiesOf(channel)`
 *
 * 这样 Channel 接口保持极简，能力标识集中在数据类里。
 */
fun capabilitiesOf(channel: Channel): ChannelCapabilities = when (channel) {
    is ChannelWithCapabilities -> channel.capabilities
    else -> ChannelCapabilities() // 取 ChannelCapabilities 默认值（注意其中 supportsModelList/supportsStreaming 默认是 true）
}

/** 有能力标识的渠道实现这个接口。 */
interface ChannelWithCapabilities {
    val capabilities: ChannelCapabilities
}
