package com.ribbon.gateway.channel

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
