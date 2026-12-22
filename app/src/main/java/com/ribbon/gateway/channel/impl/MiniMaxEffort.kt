package com.ribbon.gateway.channel.impl

/**
 * MiniMax 推理强度（reasoning_effort）档位的纯逻辑，不依赖 Android / 网络，可单独编译做检查。
 *
 * 上游 `GET /mavis/api/v1/models?region=cn&buildEnv=prod`（免鉴权可读）2026-12-22 实测：
 *
 * | 键 | effort_options | thinking_config.mode |
 * |---|---|---|
 * | MiniMax-M4 | low, medium, high, xhigh, max, default | forced_on |
 * | DeepSeek-Flash | low, medium, high, xhigh, max, default | forced_on |
 * | MiniMax-M3.1-Flash | default, low, medium, high, xhigh, max | forced_on |
 * | MiniMax-M3 | （无） | switchable |
 *
 * 旧表里写的是 `MiniMax-M3.1-Flash-Preview`，上游**没有这个键**，于是查不到档位、
 * `reasoning_effort` 被静默丢弃；M4 与 DeepSeek-Flash 同样不在表里、同样会被丢。
 */
object MiniMaxEffort {

    /** 强制开思考的模型前缀（上游 thinking_config.mode = forced_on）。 */
    const val ADAPTIVE_ONLY_PREFIX = "MiniMax-M3.1"

    /** 各模型支持的 reasoning_effort 取值，与上游 `effort_options` 一一对应。 */
    private val EFFORT_OPTIONS: Map<String, Set<String>> = mapOf(
        "MiniMax-M3.1-Flash" to setOf("default", "low", "medium", "high", "xhigh", "max"),
        "MiniMax-M4" to setOf("low", "medium", "high", "xhigh", "max", "default"),
        "DeepSeek-Flash" to setOf("low", "medium", "high", "xhigh", "max", "default"),
        "MiniMax-M3" to setOf("on", "none"),
        // 上游模型列表已无这两个键，留着只是不让旧配置里的模型名一上来就少一层声明。
        "MiniMax-M2.7-highspeed" to emptySet<String>(),
        "MiniMax-M2.7" to emptySet<String>(),
    )

    /** 该模型声明支持的档位；上游没这个模型时返回 null。 */
    fun optionsOf(model: String): Set<String>? = EFFORT_OPTIONS[model]

    /**
     * 这次请求真正该发出去的档位。
     *
     * 没声明、模型不认识、档位不在该模型支持列表里时返回 null —— 宁可不发，也不把
     * 上游不认的档位原样透传（那会被上游判参数非法）。
     */
    fun resolve(model: String, requested: String): String? =
        requested.takeIf { it.isNotEmpty() && EFFORT_OPTIONS[model]?.contains(it) == true }
}
