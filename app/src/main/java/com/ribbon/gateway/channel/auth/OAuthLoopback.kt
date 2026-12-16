package com.ribbon.gateway.channel.auth

import com.ribbon.gateway.store.Account
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URLDecoder

/**
 * OAuth loopback 登录的通用工具。
 *
 * 「loopback」指回调地址是 `http://127.0.0.1:<port>/<path>`：用户授权完由上游
 * 跳回本机端口。Android 上没有常驻 HTTP 服务，所以由 WebView 拦这个地址，
 * 因此界面必须拿到和授权 URL 里同一套回调前缀 —— 用 [OAuthProtocol] 交出去。
 */
object OAuthLoopback {

    /** 回调等待上限：180 秒。 */
    const val CALLBACK_TIMEOUT_MS = 180_000L

    /** 回调端口下限。低于这个值由系统临时分配，上游可能不认。 */
    const val MIN_CALLBACK_PORT = 10_000

    /**
     * 端口是否可绑。
     *
     * 用来在授权前确认回调端口没被别的进程占着 —— 被占着时上游回调会打到别人身上，
     * 用户侧表现为「授权完成但没反应」。
     */
    fun portFree(port: Int): Boolean = runCatching {
        ServerSocket().use {
            it.reuseAddress = true
            it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        }
        true
    }.getOrDefault(false)

    /**
     * 挑一个回调端口。
     *
     * 先试 [preferred]；不可用就取系统临时端口，低于 [MIN_CALLBACK_PORT] 时
     * 在 `[MIN_CALLBACK_PORT, 65536)` 里随机重试。全部失败抛异常（不能返回已知被占端口）。
     */
    fun pickCallbackPort(preferred: Int): Int {
        if (preferred in MIN_CALLBACK_PORT..65535 && portFree(preferred)) return preferred
        val ephemeral = runCatching {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }.getOrDefault(0)
        if (ephemeral >= MIN_CALLBACK_PORT) return ephemeral
        repeat(16) {
            val candidate = MIN_CALLBACK_PORT + SecureRandomHolder.next(65536 - MIN_CALLBACK_PORT)
            if (portFree(candidate)) return candidate
        }
        throw IllegalStateException("本机没有可用的回调端口，请关闭其他登录页后重试")
    }

    /** 随机 hex。登录时给 state / machineId / ticketId 用。 */
    fun randomHex(n: Int): String {
        val bytes = ByteArray((n + 1) / 2)
        SecureRandomHolder.fill(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(n)
    }

    /** 从 URL 取查询参数。取不到返回空串。 */
    fun queryParam(url: String, key: String): String {
        val q = url.indexOf('?')
        if (q < 0) return ""
        val query = url.substring(q + 1).substringBefore('#')
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            if (pair.substring(0, eq) != key) continue
            return runCatching {
                URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }.getOrDefault(pair.substring(eq + 1))
        }
        return ""
    }

    /** URL 的 host（小写），取不到返回空串。 */
    fun hostOf(url: String): String = runCatching {
        java.net.URI(url).host.orEmpty().lowercase()
    }.getOrDefault("")

    /** URL 的 path，取不到返回空串。 */
    fun pathOf(url: String): String = runCatching {
        java.net.URI(url).path.orEmpty()
    }.getOrDefault("")

    /** URL 的端口，取不到返回 -1。 */
    fun portOf(url: String): Int = runCatching {
        java.net.URI(url).port
    }.getOrDefault(-1)

    /**
     * 是不是某个 loopback 回调。
     *
     * @param callbackPrefix 形如 `http://127.0.0.1:18080/authorize`。
     */
    fun isLoopbackCallback(url: String, callbackPrefix: String): Boolean {
        if (callbackPrefix.isEmpty()) return false
        val host = hostOf(url)
        if (host != "127.0.0.1") return false
        val port = portOf(url)
        val prefixPort = portOf(callbackPrefix)
        if (prefixPort in 1..65535 && port != prefixPort) return false
        val prefixPath = pathOf(callbackPrefix)
        return prefixPath.isEmpty() || pathOf(url) == prefixPath
    }

    /** 内部随机源，集中一处便于替换。 */
    private object SecureRandomHolder {
        private val random = java.security.SecureRandom()
        fun fill(b: ByteArray) = random.nextBytes(b)
        fun next(bound: Int): Int = random.nextInt(bound)
    }
}

/** 授权页启动结果。 */
data class OAuthStart(
    /** 要打开的授权地址。 */
    val authUrl: String,

    /** 回调前缀，形如 `http://127.0.0.1:18080/authorize`。空串表示上游不会回调到本机。 */
    val callbackPrefix: String,

    /**
     * true = 等回调 URL（loopback 型）；
     * false = 用户关掉授权页后由 [OAuthProtocol.complete] 自己轮询（poll 型，如 WorkBuddy）。
     */
    val waitForCallback: Boolean = true,

    /** 授权 URL 里带的 state，WebView 用它做回调归属校验。空串不校验。 */
    val expectState: String = "",

    /**
     * 上游回调走**自定义协议**（如 `loomy-desktop://`），本机没有注册者。
     *
     * 这种渠道必须用内置 WebView：WebView 能在跳转发生前把 URL 拦下交给
     * [OAuthProtocol.complete]，交给系统浏览器只会跳转失败。面板据此把
     * 「打开浏览器」指向内置 WebView 而不是系统浏览器。
     */
    val customSchemeCallback: Boolean = false,
)

/**
 * 授权页登录协议。
 *
 * 渠道实现这个接口后把 `loginKind` 标成 `Channel.LoginKind.OAUTH`。
 * 界面流程：`start()` 拿授权地址 → 内置浏览器打开 → 拿到回调（或用户关闭）
 * → `complete(payload)` 换账号。
 */
interface OAuthProtocol {

    /** 启动授权，返回授权地址与回调前缀。失败抛异常。 */
    suspend fun start(): OAuthStart

    /**
     * 完成登录。
     *
     * @param payload 回调 URL；poll 型渠道传空串或 null（表示「用户已关闭授权页」）。
     *                实现方应在内部把 cookie 兜底也算上。
     * @return 账号；没拿到凭据返回 null，失败抛异常。
     */
    suspend fun complete(payload: String?): Account?
}
