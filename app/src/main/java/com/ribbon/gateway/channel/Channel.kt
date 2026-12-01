package com.ribbon.gateway.channel

import com.ribbon.gateway.store.Account
import org.json.JSONObject

/**
 * 上游渠道契约，三接口分离：[Channel] 身份与能力、[ChatChannel] 对话、
 * [CredentialChannel] 凭据生命周期。按需实现，没实现的能力就是没有。
 */
interface Channel {
    /** 稳定标识。落盘、路由、日志都用它，改了等于换一个渠道。 */
    val id: String

    /** 界面显示名。 */
    val displayName: String

    /** 厂商名。 */
    val vendor: String

    /** 品牌色，0 表示不指定。 */
    val brandColor: Long get() = 0L

    /** 额度单位（界面用），转发到 capabilities。 */
    val creditUnit: String get() = capabilitiesOf(this).creditUnit

    /** 是否支持积分查询（界面用），转发到 capabilities。 */
    val supportsCredits: Boolean get() = capabilitiesOf(this).supportsCredits

    /** 拉取模型 id 列表；元数据由 ModelCatalog 从响应解析。无接口的渠道用默认空实现。 */
    suspend fun fetchModels(account: com.ribbon.gateway.store.Account): List<String> = emptyList()

    /** 是否支持续期（界面用）。转发到 capabilities。 */
    val supportsRefresh: Boolean get() = capabilitiesOf(this).supportsRefresh

    /** 是否支持签到（界面用）。转发到 capabilities。 */
    val supportsCheckin: Boolean get() = capabilitiesOf(this).supportsCheckin

    /** 签到是否按活动灰度下发。转发到 capabilities。 */
    val checkinActivityScoped: Boolean
        get() = capabilitiesOf(this).checkinActivityScoped

    /** 积分是否由服务端自动发放。转发到 capabilities。 */
    val autoDailyGrant: Boolean
        get() = capabilitiesOf(this).autoDailyGrant

    /** 是否支持活动自动化。转发到 capabilities。 */
    val supportsActivityAutomation: Boolean
        get() = capabilitiesOf(this).supportsActivityAutomation

    /** 同渠道同模型是否必须串行发车。转发到 capabilities。 */
    val serializeUpstream: Boolean get() = capabilitiesOf(this).serializeUpstream

    /** 续期能力，转发到 capabilities；无续期时返回 supported=false 的实例。 */
    fun refreshPolicy(): RefreshCapability =
        capabilitiesOf(this).refresh
            ?: RefreshCapability(supported = false)

    /** 续期策略的一句话描述（界面显示）。 */
    val refreshPolicyText: String
        get() {
            val cap = refreshPolicy()
            if (!cap.supported) return "不续期"
            val lifeMin = cap.lifespanMs / 60_000
            val renewAt = cap.renewAtPercent
            return when {
                cap.isFixedExpiry -> "固定到期点 · 寿命 ${lifeMin}min · 续期不续命"
                cap.oneShot -> "一次性 · 寿命 ${lifeMin}min"
                else -> "寿命 ${lifeMin}min · ${renewAt}% 时续期"
            }
        }

    /** 图标资源名（不含扩展名），界面查 R.drawable；空串用默认图标。 */
    val iconName: String get() = "ic_ch_$id"

    /** 登录方式。决定界面上弹什么登录面板。 */
    val loginKind: LoginKind get() = LoginKind.NONE

    enum class LoginKind {
        /** 不需要登录（本地模型、免鉴权端点）。 */
        NONE,

        /** 内置浏览器登录：弹 WebView，用户扫码或点授权。 */
        BROWSER,

        /** 手机号短信登录：用户输入手机号，收验证码，自动提交。 */
        SMS,

        /** 设备码登录：显示一个码，用户在别处输入，轮询拿凭据。 */
        DEVICE_CODE,

        /** OAuth loopback：浏览器授权后回调到本机端口，取 code 换票。 */
        OAUTH,

        /** Cookie 登录：浏览器登录后从 WebView 取 cookie 换票。 */
        COOKIE,
    }

    /** 默认模型 id。空串表示没有默认，必须显式指定。 */
    val defaultModel: String get() = ""

    companion object {
        /** 固定寿命渠道的续期提前量：寿命的一成，下限 30 分钟、上限 6 小时。 */
        fun fixedGraceMs(lifespanMs: Long): Long {
            if (lifespanMs <= 0) return 30 * 60_000L
            return (lifespanMs / 10).coerceIn(30 * 60_000L, 6 * 3600_000L)
        }
    }
}

/**
 * 对话能力：把请求体转成上游协议、把响应流交回；
 * SSE 拆帧与错误分类由上层统一处理。
 */
interface ChatChannel : Channel {

    /**
     * 发起一次对话。
     *
     * @param account 用哪个账号的凭据。
     * @param body OpenAI 格式请求体，模型名与参数已归一；实现者不改写用户显式设置的值。
     *             例外：上游硬约束的最小改写（如 max_tokens 下限、身份前缀），只改不改必失败的字段。
     * @return 成功时给出响应流；失败时给出结构化的错误。
     */
    suspend fun chat(account: Account, body: JSONObject): ChatResult
}

/** 对话结果。 */
sealed interface ChatResult {
    /**
     * 上游开始返回数据，调用方负责读完并关闭 [stream]。
     * 非 OpenAI 形状的流由渠道内部转成 OpenAI chunk 再交出。
     */
    data class Streaming(
        val stream: java.io.InputStream,
        val contentType: String?,
        /** 上游原样响应头，用于取 `Retry-After` 之类的限流提示。 */
        val headers: Map<String, String> = emptyMap(),
    ) : ChatResult

    /**
     * 失败。[code] 是 HTTP 状态码（-1 = 没走到网络层），
     * [kind] 是结构化分类，界面按它决定颜色与文案。
     */
    data class Failed(
        val code: Int,
        val kind: ErrorKind,
        val message: String,
        /** 上游原始响应体，仅用于日志与排障。 */
        val raw: String = "",
        /** 上游给的限流重置提示。 */
        val retryAfter: String? = null,
    ) : ChatResult
}

/** 错误分类枚举，界面颜色与文案的唯一判定入口。 */
enum class ErrorKind {
    /** 额度用尽 / 积分不足。 */
    Quota,

    /** 账号被上游封禁或策略拦截。 */
    PolicyBlocked,

    /** 客户端指纹被拒（UA、设备信息不符）。 */
    ClientFingerprint,

    /** 凭据失效，需要重新登录。 */
    AuthInvalid,

    /** 整体限流。 */
    RateLimited,

    /** 单个模型限流。 */
    ModelRateLimited,

    /** 上游排队中，稍后重试可能成功。 */
    Queued,

    /** 模型已下线或不可用。 */
    ModelGone,

    /** 参数错误（我们自己发错了）。 */
    ParamError,

    /** 认不出的错误。 */
    Unknown,
}

/** 凭据能力：登录、续期、额度、签到，与对话能力独立。 */
interface CredentialChannel : Channel {

    /**
     * 续期。返回新 [Account]，调用方负责写回账号池。
     * null = 不需要续期；抛异常 = 失败，异常类型决定重试（见 [RefreshFailure]）。
     */
    suspend fun refresh(account: Account): Account? = null

    /** 查询额度。null = 渠道不提供或查不到，界面显示「上游不告知」。 */
    suspend fun credits(account: Account): Credits? = null

    /** 每日签到。null = 没有签到；写操作，不做自动重试。 */
    suspend fun checkin(account: Account): CheckinResult? = null

    /** 只读查询签到状态，不发领取请求。null = 渠道不提供只读查询。 */
    suspend fun checkinStatus(account: Account): com.ribbon.gateway.store.CheckinStatus? = null

    /** 凭据到期时间（毫秒）。0 表示永久有效或未知。 */
    fun expiresAt(account: Account): Long = 0L
}

/** 额度快照。 */
data class Credits(
    val total: Double,
    val unit: String,
    /** 各子包的明细，没有就留空。 */
    val packages: List<CreditPackage> = emptyList(),
)

/** 渠道返回的分项包类型，与存储/UI 侧共用 CreditSummary.Package。 */
typealias CreditPackage = com.ribbon.gateway.store.CreditSummary.Package

/** 签到结果。 */
sealed interface CheckinResult {
    /** 领取成功。[credit] 是本次获得的量，0 表示上游没告知具体数值。 */
    data class Claimed(val credit: Double = 0.0, val unit: String = "") : CheckinResult

    /** 今天已经领过了。这是正常状态，不是错误。 */
    data object AlreadyClaimed : CheckinResult

    /** 这个账号不参与签到活动（不是积分计费账号 / 没下发活动）。 */
    data class NotEligible(val reason: String) : CheckinResult

    /** 失败。 */
    data class Failed(val message: String) : CheckinResult
}

/** 续期失败类型，决定调度器的重试策略。 */
sealed class RefreshFailure(message: String) : Exception(message) {
    /** 网络层失败（DNS / 连接 / 代理）。快速重试。 */
    class Network(message: String) : RefreshFailure(message)

    /** 凭据彻底失效。不重试，需要用户重新登录。 */
    class TokenExpired(message: String) : RefreshFailure(message)

    /** 其他失败（上游 5xx、解析失败）。慢速重试。 */
    class Other(message: String) : RefreshFailure(message)
}
