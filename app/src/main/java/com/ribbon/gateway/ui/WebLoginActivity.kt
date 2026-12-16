package com.ribbon.gateway.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.core.net.toUri
import com.ribbon.app.R
import com.ribbon.gateway.channel.auth.CookieCredential

class WebLoginActivity : android.app.Activity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"
        const val EXTRA_CALLBACK_PREFIX = "callback_prefix"
        const val EXTRA_CALLBACK_URL = "callback_url"
        const val EXTRA_KEEP_OPEN = "keep_open"
        const val EXTRA_REAL_UA = "real_ua"
        const val EXTRA_SKIP_ENV_INJECT = "skip_env_inject"
        const val EXTRA_POLL_ONLY = "poll_only"

        /** true = 上游回跳自定义协议（如 loomy-desktop://），页内要给「完成登录」按钮。 */
        const val EXTRA_CUSTOM_SCHEME = "custom_scheme"

        /** true = 本渠道明确需要桌面 UA；默认走本机移动 UA。 */
        const val EXTRA_DESKTOP_UA = "desktop_ua"
        const val EXTRA_EXPECT_STATE = "expect_state"
        const val EXTRA_MIRROR_LOG = "mirror_log"
        const val EXTRA_INTERCEPT_API = "intercept_api"

        const val EXTRA_SSO_HOP_HOST = "sso_hop_host"

        /**
         * 上游中转 URL 里代表凭据的查询键（逗号分隔）；空 = 中转一律放行。
         * 判据是「中转里有没有票」：无这些键放行让中转跳回，有则拦下交付调用方解析。
         */
        const val EXTRA_SSO_TICKET_KEYS = "sso_ticket_keys"

        const val EXTRA_COOKIE_EVIDENCE_HOST = "cookie_evidence_host"
        const val EXTRA_CALLER_LISTENS = "caller_listens"

        const val COOKIE_EVIDENCE_PREFIX = "trae-cookie:"

        private const val COOKIE_EVIDENCE_MAX_TRIES = 6

        const val EXTRA_EXPECT_TRACE = "expect_trace"

        private const val EVIDENCE_PROBE_WARMUP = 35

        @Volatile
        private var evidenceValidator: ((String) -> Boolean)? = null

        @Volatile
        private var evidenceValidatorUa: ((String, String) -> Boolean)? = null

        fun setEvidenceValidator(
            uaAware: ((cookie: String, ua: String) -> Boolean)? = null,
            v: ((String) -> Boolean)? = null,
        ) {
            evidenceValidatorUa = uaAware
            evidenceValidator = v
        }

        const val EXTRA_COOKIE_DOMAIN = "cookie_domain"

        private val COOKIE_LOGIN_HINTS = listOf(
            "session", "token", "auth", "uid", "userid", "user_id",
            "bduss", "passport", "login", "ticket", "sid", "account",
        )

        private const val LOADING_HINT = "正在加载授权页…"

        @Volatile private var pendingResult: ((String?) -> Unit)? = null
        private val resultClaimed = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile private var pendingCaptured: ((String?) -> Unit)? = null

        fun flushPending() {
            pendingResult = null
            resultClaimed.set(false)
            pendingCaptured = null
            cookieValidator = null
            clearEvidenceValidators()
        }

        private fun clearEvidenceValidators() {
            evidenceValidator = null
            evidenceValidatorUa = null
        }

        private fun setPendingCaptured(
            callback: (String?) -> Unit,
            validator: ((String) -> Boolean)?,
        ) {
            pendingCaptured = callback
            cookieValidator = validator
        }

        fun startCapture(
            host: Activity, url: String, title: String,
            interceptApi: String,
            captureCookieDomain: String = "",
            onCaptured: (String?) -> Unit
        ) {
            pendingCaptured = onCaptured
            cookieValidator = null
            host.startActivity(Intent(host, WebLoginActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_INTERCEPT_API, interceptApi)
                .putExtra(EXTRA_CAPTURE_COOKIE_DOMAIN, captureCookieDomain))
        }

        @Volatile
        var cookieValidator: ((String) -> Boolean)? = null

        fun startCookieLogin(
            host: Activity, url: String, title: String, cookieDomain: String,
            urlCredKeys: String = "",
            channelId: String = "",
            validator: ((String) -> Boolean)? = null,
            onCaptured: (String?) -> Unit
        ) {
            // cookie 登录与 OAuth 共用单飞锁：已有未完成的授权页时拒绝第二个，避免回调错投
            synchronized(resultClaimed) {
                if (!resultClaimed.compareAndSet(false, true)) {
                    val holder = current
                    val holderDead = holder == null || holder.isFinishing || holder.isDestroyed
                    if (!holderDead) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            runCatching {
                                android.widget.Toast.makeText(
                                    host.applicationContext,
                                    "已有一个登录在进行中，请先完成或关闭那个授权页",
                                    android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                        onCaptured(null)
                        return
                    }
                    pendingResult = null
                    clearEvidenceValidators()
                    resultClaimed.set(true)
                }
                setPendingCaptured(onCaptured, validator)
            }
            // cookie 域留空时按渠道表补，调用方只传渠道 id 也能落到正确域上
            val domain = cookieDomain.ifBlank { CookieCredential.cookieDomainOf(channelId) }
            val intent = Intent(host, WebLoginActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_INTERCEPT_API, "")
                .putExtra(EXTRA_COOKIE_DOMAIN, domain)
                .putExtra(EXTRA_URL_CRED_KEYS, urlCredKeys)
            // 阿里云滑块风控会检测 defineProperty 篡改痕迹（webdriver/plugins 假对象）：
            // 小浣熊域不做环境注入，桌面 UA + 原生 WebView 环境即可过。
            if (domain.contains("xiaohuanxiong.com")) {
                intent.putExtra(EXTRA_DESKTOP_UA, true)
                intent.putExtra(EXTRA_SKIP_ENV_INJECT, true)
            }
            runCatching { host.startActivity(intent) }
                .onFailure { deliverCaptured(null) }
        }

        private const val EXTRA_URL_CRED_KEYS = "dsh.url_cred_keys"
        private const val EXTRA_CAPTURE_COOKIE_DOMAIN = "dsh.capture_cookie_domain"

        /** 桌面端自定义协议回调前缀；带 code= 时拦下当回调交付。 */
        private const val CUSTOM_SCHEME_PREFIX = "loomy-desktop://"

        private fun deliverCaptured(body: String?) {
            val cb = pendingCaptured
            pendingCaptured = null
            cookieValidator = null
            // 释放单飞锁，允许下一次登录
            resultClaimed.set(false)
            cb?.invoke(body)
        }

        fun start(
            host: Activity, url: String, title: String,
            callbackPrefix: String,
            keepOpenOnCallback: Boolean = false,
            realUserAgent: Boolean = true,
            desktopUa: Boolean = false,
            expectState: String = "",
            expectTrace: String = "",
            mirrorLog: Boolean = false,
            ssoHopHost: String = "",
            ssoTicketKeys: String = "",
            cookieEvidenceHost: String = "",
            callerListens: Boolean = false,
            pollOnly: Boolean = false,
            customScheme: Boolean = false,
            onResult: (String?) -> Unit
        ) {
            synchronized(resultClaimed) {
                if (!resultClaimed.compareAndSet(false, true)) {
                    // 持锁的授权页已死（进程回收/异常退出）：复位后放行本次登录
                    val holder = current
                    val holderDead = holder == null || holder.isFinishing || holder.isDestroyed
                    if (!holderDead) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            runCatching {
                                android.widget.Toast.makeText(
                                    host.applicationContext,
                                    "已有一个登录在进行中，请先完成或关闭那个授权页",
                                    android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                        onResult(null)
                        return
                    }
                    pendingResult = null
                    clearEvidenceValidators()
                    resultClaimed.set(true)
                }
                pendingResult = onResult
            }
            runCatching {
            host.startActivity(
                intent(host, url, title, callbackPrefix)
                    .putExtra(EXTRA_KEEP_OPEN, keepOpenOnCallback)
                    .putExtra(EXTRA_REAL_UA, realUserAgent)
                    .putExtra(EXTRA_DESKTOP_UA, desktopUa)
                    .putExtra(EXTRA_EXPECT_STATE, expectState)
                    .putExtra(EXTRA_EXPECT_TRACE, expectTrace)
                    .putExtra(EXTRA_MIRROR_LOG, mirrorLog)
                    .putExtra(EXTRA_SSO_HOP_HOST, ssoHopHost)
                    .putExtra(EXTRA_SSO_TICKET_KEYS, ssoTicketKeys)
                    .putExtra(EXTRA_COOKIE_EVIDENCE_HOST, cookieEvidenceHost)
                    .putExtra(EXTRA_CALLER_LISTENS, callerListens)
                    .putExtra(EXTRA_POLL_ONLY, pollOnly)
                    .putExtra(EXTRA_CUSTOM_SCHEME, customScheme))
            }.onFailure { deliver(null) }
        }

        @Volatile private var current: WebLoginActivity? = null

        fun closeCurrent() {
            val a = current
            if (a == null || a.isFinishing || a.isDestroyed) {
                // 授权页已不在：复位单飞锁，避免下次登录被「已有一个登录在进行中」拒绝
                flushPending()
                return
            }
            runCatching { a.finish() }
        }

        fun isAlive(): Boolean = runCatching {
            val a = current ?: return false
            !a.isFinishing && !a.isDestroyed
        }.getOrDefault(false)

        fun currentPageUrl(): String = runCatching {
            val a = current ?: return ""
            if (a.isFinishing || a.isDestroyed) return ""
            a.lastKnownPageUrl.take(120)
        }.getOrDefault("")

        fun diagText(ctx: Context): String = runCatching {
            val f = java.io.File(ctx.filesDir, "weblogin-diag.txt")
            if (f.exists()) f.readText() else ""
        }.getOrDefault("")

        fun showDiagDialog(host: Activity, title: String) {
            val ctx = host.applicationContext
            var body = diagText(ctx)
            if (body.isBlank()) body = " · 没有诊断记录，授权页可能没启动"
            val shown = if (body.length > 12000) body.takeLast(12000) else body
            runCatching {
                buildDiagDialog(host, title, shown, "复制全文", body) { text ->
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                            as? android.content.ClipboardManager
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("诊断", text))
                    }.onFailure {
                        com.ribbon.gateway.core.RLog.w("Gate", "复制诊断失败: ${it.message}")
                    }
                    android.widget.Toast.makeText(
                        host, "诊断全文已复制", android.widget.Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                android.widget.Toast.makeText(
                    ctx, "诊断弹窗失败：" + it.message, android.widget.Toast.LENGTH_LONG).show()
            }
        }

        internal fun buildDiagDialog(
            host: Activity,
            title: String,
            shown: String,
            copyLabel: String,
            clipboardText: String,
            onCopied: (String) -> Unit,
        ): android.app.Dialog {
            val res = host.resources
            val padH = res.getDimensionPixelSize(R.dimen.page_margin)
            val padTop = res.getDimensionPixelSize(R.dimen.gap_lg)
            val padBottom = res.getDimensionPixelSize(R.dimen.gap_lg)
            val gapSm = res.getDimensionPixelSize(R.dimen.gap_sm)
            val gapMd = res.getDimensionPixelSize(R.dimen.gap_md)
            val gapLg = res.getDimensionPixelSize(R.dimen.gap_lg)
            val btnH = res.getDimensionPixelSize(R.dimen.touch_min)

            val root = android.widget.LinearLayout(host).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_dialog_card)
                setPadding(padH, padTop, padH, padBottom)
            }

            val titleView = TextView(host).apply {
                text = title
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    res.getDimension(R.dimen.text_heading))
                setTextColor(host.getColor(R.color.text_primary))
                typeface = android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.BOLD)
            }
            root.addView(titleView, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val tv = TextView(host).apply {
                text = shown
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    res.getDimension(R.dimen.text_caption))
                setTextColor(host.getColor(R.color.text_secondary))
                setTextIsSelectable(true)
                typeface = android.graphics.Typeface.MONOSPACE
                setLineSpacing(res.getDimension(R.dimen.line_spacing), 1f)
            }
            val scroll = android.widget.ScrollView(host).apply {
                isFillViewport = false
                addView(tv, android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT))
            }

            val screenH = res.displayMetrics.heightPixels
            val screenW = res.displayMetrics.widthPixels
            val panelW = (screenW * 0.90f).toInt()
            val bodyCap = minOf(
                (screenH * 0.52f).toInt(),
                screenH - padTop - padBottom - gapLg * 4 - btnH,
            ).coerceAtLeast(btnH)
            tv.measure(
                View.MeasureSpec.makeMeasureSpec(
                    (panelW - padH * 2).coerceAtLeast(padH * 4), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val bodyH = minOf(tv.measuredHeight, bodyCap).coerceAtLeast(btnH)
            root.addView(scroll, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, bodyH).apply {
                topMargin = gapMd
            })

            val buttons = android.widget.LinearLayout(host).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
            }
            val copyBtn = TextView(host).apply {
                text = copyLabel
                gravity = android.view.Gravity.CENTER
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    res.getDimension(R.dimen.text_body))
                setTextColor(host.getColor(R.color.on_accent))
                typeface = android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.btn_primary)
            }
            val closeBtn = TextView(host).apply {
                text = "关闭"
                gravity = android.view.Gravity.CENTER
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                    res.getDimension(R.dimen.text_body))
                setTextColor(host.getColor(R.color.text_secondary))
                setBackgroundResource(R.drawable.btn_ghost)
            }
            buttons.addView(copyBtn, android.widget.LinearLayout.LayoutParams(
                0, btnH, 1f).apply { marginEnd = gapSm })
            buttons.addView(closeBtn, android.widget.LinearLayout.LayoutParams(
                0, btnH, 1f))
            root.addView(buttons, android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = gapLg
            })

            val dialog = android.app.Dialog(host)
            dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            dialog.setContentView(root)
            dialog.setCanceledOnTouchOutside(true)
            copyBtn.setOnClickListener {
                onCopied(clipboardText)
                dialog.dismiss()
            }
            closeBtn.setOnClickListener { dialog.dismiss() }
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT))
            dialog.show()
            dialog.window?.let { w ->
                w.setLayout(panelW, ViewGroup.LayoutParams.WRAP_CONTENT)
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                w.setDimAmount(0.55f)
            }
            return dialog
        }

        fun notifyStatus(text: String, warn: Boolean = false) {
            runCatching {
                val a = current ?: return
                if (a.isFinishing || a.isDestroyed) return
                a.statusView.visibility = View.VISIBLE
                a.statusView.text = text
                a.statusView.setTextColor(
                    a.getColor(if (warn) R.color.warn else R.color.text_secondary))
            }
        }

        private fun deliver(callbackUrl: String?) {
            val cb = synchronized(resultClaimed) {
                val current = pendingResult
                pendingResult = null
                resultClaimed.set(false)
                clearEvidenceValidators()
                current
            }
            cb?.invoke(callbackUrl)
        }

        fun intent(host: Activity, url: String, title: String, callbackPrefix: String): Intent =
            Intent(host, WebLoginActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_CALLBACK_PREFIX, callbackPrefix)
    }

    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var web: WebView

    private var startUrl = ""
    private var callbackPrefix = ""

    private var keepOpenOnCallback = false

    private var realUa = true

    /** 跳过环境一致性注入：风控检测 defineProperty 痕迹的渠道用。 */
    private var skipEnvInject = false

    /** poll 型授权页：只展示网页，禁止 hook/探测自动交付（换票由调用方轮询）。 */
    private var pollOnly = false

    /** 上游回跳自定义协议（loomy-desktop://）：页内显示「完成登录」按钮。 */
    private var customScheme = false

    /** 渠道明确要求桌面 UA 时才用 [desktopUaString]。 */
    private var desktopUa = false

    private var expectState = ""

    private var expectTrace = ""

    private var mirrorLog = false

    private var ssoHopHost = ""

    /**
     * 上游中转 URL 里代表凭据的键（见 [EXTRA_SSO_TICKET_KEYS]）；空 = 中转一律放行。
     */
    private var ssoTicketKeys: List<String> = emptyList()

    private var cookieEvidenceHost = ""

    private var cookieEvidenceSent = false

    private var cookieEvidenceAttempts = 0

    private var cookieEvidenceBaseline = -1

    /** cookie 登录模式的基线（清登录态之后的长度）。 */
    private var cookieDomainBaseline = -1

    /** 自动探测提示过的 Cookie，同一串不重复交付。 */
    private var cookieDomainLastSeen = ""

    /** 上一轮看到的 Cookie，连续两轮相同才交付。 */
    private var cookieDomainPending = ""

    private var evidenceProbeRunning = false

    private var evidenceProbeLeft = 0

    private var cookieEvidenceChecking = false

    /**
     * 上一轮换票失败时用的 Cookie 串；同一串不重复去换票。
     *
     * 用户登录前后，该域 Cookie 会一直变（埋点、指纹、会话续期），
     * 每变一次就换一次票的话，6 次配额很快被「还不可用」的中间态吃完。
     * 只有 Cookie **实质变化**（用户真的登录成功了）才值得再换一次。
     */
    private var cookieEvidenceLastTried = ""

    private var uaRetried = false

    private var wafWaits = 0

    /** 桌面 UA，仅 [desktopUa]=true 的渠道使用。 */
    private val desktopUaString =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    /** 本机默认 WebView UA 去掉 wv / Version 标记后的移动 UA。 */
    private fun mobileUa(): String {
        val raw = runCatching { WebSettings.getDefaultUserAgent(this) }
            .getOrNull()?.takeIf { it.isNotEmpty() }
            ?: return desktopUaString
        return sanitizeWebViewUa(raw)
    }

    /** 抹平 webdriver 标志、补 plugins/languages，使 JS 环境与 UA 一致。 */
    private fun injectEnvConsistency(desktop: Boolean) {
        if (skipEnvInject) return
        val platform = if (desktop) "Win32" else "Linux armv8l"
        val maxTouch = if (desktop) 0 else 5
        val js = """
(function(){
  if (window.__wbEnvOk) return;
  window.__wbEnvOk = true;
  try { Object.defineProperty(Navigator.prototype, 'webdriver', { get: function(){ return false; }, configurable: true }); } catch (e) {}
  try { Object.defineProperty(navigator, 'platform', { get: function(){ return '$platform'; }, configurable: true }); } catch (e) {}
  try { Object.defineProperty(navigator, 'maxTouchPoints', { get: function(){ return $maxTouch; }, configurable: true }); } catch (e) {}
  try {
    var langs = navigator.languages;
    if (!langs || langs.length === 0) {
      var l = navigator.language || 'zh-CN';
      Object.defineProperty(navigator, 'languages', { get: function(){ return [l, l.split('-')[0]]; }, configurable: true });
    }
  } catch (e) {}
  try {
    if (!navigator.plugins || navigator.plugins.length === 0) {
      var mk = function(n, f, d){ return { name: n, filename: f, description: d }; };
      var arr = [
        mk('PDF Viewer', 'internal-pdf-viewer', 'Portable Document Format'),
        mk('Chrome PDF Viewer', 'internal-pdf-viewer', 'Portable Document Format'),
        mk('Chromium PDF Viewer', 'internal-pdf-viewer', 'Portable Document Format')
      ];
      arr.item = function(i){ return this[i] || null; };
      arr.namedItem = function(n){ for (var i=0;i<this.length;i++) if (this[i].name===n) return this[i]; return null; };
      arr.refresh = function(){};
      Object.defineProperty(navigator, 'plugins', { get: function(){ return arr; }, configurable: true });
    }
  } catch (e) {}
})();
""".trimIndent()
        runCatching { web.evaluateJavascript(js, null) }
    }

    private fun sanitizeWebViewUa(raw: String): String {
        var u = raw
        u = u.replace(Regex(";\\s*wv\\b"), "")
        u = u.replace(Regex("\\bVersion/\\d+(\\.\\d+)*\\s*"), "")
        u = u.replace(Regex("\\s{2,}"), " ")
        return u.trim()
    }

    private var delivered = false

    private var errorPage = false

    private var interceptApis: List<String> = emptyList()

    private var captureMode = false

    private val bridgeNonce: String = java.util.UUID.randomUUID().toString().replace("-", "")

    @Volatile private var bridgeNonceRejectLogged = false



    private var cookieDomain: String = ""
    private var captureCookieDomain: String = ""

    @Volatile private var capturedBody: String? = null

    private var callerListens: Boolean = false

    private val navLog = ArrayList<String>()

    private val apiCalls = ArrayList<String>()

    private val diag = StringBuilder()

    private var callbackServer: java.net.ServerSocket? = null
    private var callbackServerThread: Thread? = null

    private fun startCallbackServer(port: Int) {
        if (callbackServer != null) return
        if (port <= 0) return
        // bind 与挑端口之间有时间窗：失败换临时端口重试，最多 3 次。
        // 换了端口后 loopback 拦截按路径放行（isLoopbackCallback 只比路径），
        // 但授权 URL 里的端口已固定，所以只在 bind 失败时才换。
        var ss: java.net.ServerSocket? = null
        var boundPort = port
        for (attempt in 1..3) {
            val r = runCatching {
                java.net.ServerSocket().apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress(
                        java.net.InetAddress.getByName("127.0.0.1"), boundPort))
                }
            }
            if (r.isSuccess) { ss = r.getOrNull(); break }
            appendDiag("LOCAL 回调服务 bind 失败（第 $attempt 次）：" +
                r.exceptionOrNull()?.javaClass?.simpleName)
            if (attempt < 3) {
                // 换系统临时端口再试；仍失败则下轮继续换
                boundPort = runCatching {
                    java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
                        .use { it.localPort }
                }.getOrDefault(0)
                if (boundPort <= 0) break
            }
        }
        val server = ss
        if (server == null) {
            appendDiag("LOCAL 回调服务启动失败（已重试 3 次），本次登录只能走 cookie 兜底")
            return
        }
        callbackServer = server
        callbackServerThread = Thread({
            while (callbackServer?.isClosed == false) {
                val sock = try { server.accept() } catch (e: Exception) { break }
                runCatching { handleCallbackSocket(sock) }
            }
        }, "wb-callback-http").apply { isDaemon = true; start() }
        appendDiag("LOCAL 回调服务已启动 127.0.0.1:$boundPort" +
            if (expectState.isNotEmpty() || expectTrace.isNotEmpty()) " · 会话绑定已启用" else "")
    }

    /** 回调归属校验：state 或 trace 必须与本次登录会话一致。 */
    private fun callbackBindingOk(uri: android.net.Uri): Boolean {
        if (expectState.isEmpty() && expectTrace.isEmpty()) return true
        val state = runCatching { uri.getQueryParameter("state").orEmpty() }.getOrDefault("")
        if (expectState.isNotEmpty() && state.isNotEmpty() && state == expectState) return true
        val trace = runCatching {
            uri.getQueryParameter("loginTraceID").orEmpty()
                .ifEmpty { uri.getQueryParameter("loginTraceId").orEmpty() }
        }.getOrDefault("")
        if (expectTrace.isNotEmpty() && trace.isNotEmpty() && trace == expectTrace) return true
        return false
    }

    private fun writeHttp(sock: java.net.Socket, code: Int, body: String, cors: String = "") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            204 -> "No Content"
            200 -> "OK"
            403 -> "Forbidden"
            405 -> "Method Not Allowed"
            else -> "OK"
        }
        val resp = "HTTP/1.1 " + code + " " + reason + "\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: " + bytes.size + "\r\n" +
            "Cache-Control: no-store\r\n" +
            cors +
            "Connection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(resp.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun stopCallbackServer() {
        runCatching { callbackServer?.close() }
        callbackServer = null
        callbackServerThread = null
    }

    private fun callbackDoneBody(): String =
        "<!doctype html><meta charset=utf-8>" +
            "<title>登录完成</title>" +
            "<div style=\"font:16px -apple-system,sans-serif;padding:48px 24px;text-align:center\">" +
            "<h2 style=\"font-size:20px\">登录完成</h2>" +
            "<p style=\"color:#888\">可以关掉这个页面，回到 App 继续。</p></div>"

    private fun callbackDeniedBody(): String =
        "<!doctype html><meta charset=utf-8>" +
            "<title>已拒绝</title>" +
            "<div style=\"font:16px -apple-system,sans-serif;padding:48px 24px;text-align:center\">" +
            "<h2 style=\"font-size:20px\">已拒绝这次回调</h2>" +
            "<p style=\"color:#888\">回调缺少本次登录的会话令牌，请回到 App 重新发起登录。</p></div>"

    private fun corsEchoOrigin(origin: String): String {
        if (origin.isEmpty()) return ""
        if (origin.indexOf('\r') >= 0 || origin.indexOf('\n') >= 0 || origin.indexOf(' ') >= 0) return ""
        val uri = runCatching { java.net.URI(origin) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return ""
        if (host != "127.0.0.1" && host != "localhost" && host != "::1") {
            if (scheme != "https") return ""
            val bare = host.removePrefix("www.")
            val roots = trustedBridgeHosts()
            if (roots.none { it.isNotEmpty() && (bare == it || host.endsWith("." + it)) }) return ""
        }
        val port = uri.port
        return scheme + "://" + host + if (port > 0) ":" + port else ""
    }

    private fun corsHeaders(origin: String, requestedHeaders: String = ""): String {
        val echo = corsEchoOrigin(origin)
        if (echo.isEmpty()) return ""
        val asked = requestedHeaders.filter { it != '\r' && it != '\n' }.take(512)
        val allowHeaders = asked.ifEmpty { "Content-Type, Authorization, X-Requested-With" }
        return "Access-Control-Allow-Origin: " + echo + "\r\n" +
            "Access-Control-Allow-Methods: GET, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: " + allowHeaders + "\r\n" +
            "Access-Control-Allow-Credentials: true\r\n" +
            "Access-Control-Allow-Private-Network: true\r\n" +
            "Access-Control-Max-Age: 600\r\n" +
            "Vary: Origin\r\n"
    }

    private fun handleCallbackSocket(sock: java.net.Socket) {
        sock.use { s ->
            s.soTimeout = 5000
            val input = s.getInputStream().bufferedReader()
            val requestLine = input.readLine().orEmpty()
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0).orEmpty().uppercase()
            val path = parts.getOrNull(1).orEmpty()
            if (path.isEmpty()) return
            var origin = ""
            var wantHeaders = ""
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val sep = line.indexOf(':')
                if (sep <= 0) continue
                val name = line.substring(0, sep).trim()
                val value = line.substring(sep + 1).trim()
                if (origin.isEmpty() && name.equals("Origin", true)) origin = value
                if (wantHeaders.isEmpty() &&
                    name.equals("Access-Control-Request-Headers", true)
                ) {
                    wantHeaders = value
                }
            }
            val pathOnly = path.substringBefore('?').take(120)
            val full = "http://127.0.0.1:" + (callbackServer?.localPort ?: 0) + path
            val cors = corsHeaders(origin, wantHeaders)
            appendDiag("LOCAL 收到 $method $pathOnly")
            if (origin.isNotEmpty()) appendDiag("LOCAL Origin=$origin")
            appendDiag("LOCAL CORS=" + if (cors.isEmpty()) "无" else "已回显")

            if (method == "OPTIONS") {
                runCatching { writeHttp(s, 204, "", cors) }
                return
            }

            val uri = runCatching { full.toUri() }.getOrNull()
            if (uri == null || !callbackBindingOk(uri)) {
                appendDiag("LOCAL 回调没有本次登录会话的令牌，已拒绝交付")
                runCatching { writeHttp(s, 403, callbackDeniedBody(), cors) }
                return
            }

            runCatching { writeHttp(s, 200, callbackDoneBody(), cors) }
            runOnUiThread { runCatching { intercept(full) } }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current?.let { prev ->
            if (prev !== this) {
                runCatching { prev.stopCallbackServer() }
            }
        }
        current = this
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { handleBack() }
        }
        window.statusBarColor = getColor(R.color.bg)
        window.navigationBarColor = getColor(R.color.surface)
        setContentView(R.layout.page_weblogin)
        applyWindowInsets()

        val v = findViewById<View>(R.id.root)
        titleView = v.findViewById(R.id.title)
        statusView = v.findViewById(R.id.progress_hint)
        web = v.findViewById(R.id.web)

        val extras = intent
        startUrl = extras?.getStringExtra(EXTRA_URL).orEmpty()
        callbackPrefix = extras?.getStringExtra(EXTRA_CALLBACK_PREFIX).orEmpty()
        keepOpenOnCallback = extras?.getBooleanExtra(EXTRA_KEEP_OPEN, false) == true
        realUa = extras?.getBooleanExtra(EXTRA_REAL_UA, true) != false
        skipEnvInject = extras?.getBooleanExtra(EXTRA_SKIP_ENV_INJECT, false) == true
        pollOnly = extras?.getBooleanExtra(EXTRA_POLL_ONLY, false) == true
        customScheme = extras?.getBooleanExtra(EXTRA_CUSTOM_SCHEME, false) == true
        desktopUa = extras?.getBooleanExtra(EXTRA_DESKTOP_UA, false) == true
        callerListens = extras?.getBooleanExtra(EXTRA_CALLER_LISTENS, false) == true
        expectState = extras?.getStringExtra(EXTRA_EXPECT_STATE).orEmpty()
        expectTrace = extras?.getStringExtra(EXTRA_EXPECT_TRACE).orEmpty()
        mirrorLog = extras?.getBooleanExtra(EXTRA_MIRROR_LOG, false) == true
        ssoHopHost = extras?.getStringExtra(EXTRA_SSO_HOP_HOST).orEmpty()
        ssoTicketKeys = extras?.getStringExtra(EXTRA_SSO_TICKET_KEYS).orEmpty()
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
        cookieEvidenceHost = extras?.getStringExtra(EXTRA_COOKIE_EVIDENCE_HOST).orEmpty()
        captureMode = extras?.hasExtra(EXTRA_INTERCEPT_API) == true
        // TRAE 授权页：调用方没显式给兜底参数时按渠道常量补上（cookie 兜底 + SSO 中转识别）
        if (!captureMode && runCatching { java.net.URI(startUrl).host.orEmpty() }
                .getOrDefault("").let { it == "www.trae.cn" || it == "trae.cn" }) {
            val trae = com.ribbon.gateway.channel.auth.TraeLogin
            if (cookieEvidenceHost.isEmpty()) cookieEvidenceHost = trae.COOKIE_EVIDENCE_HOST
            if (ssoHopHost.isEmpty()) ssoHopHost = trae.SSO_CALLBACK_HOST
            if (ssoTicketKeys.isEmpty()) ssoTicketKeys = trae.SSO_TICKET_KEYS.split(",")
            if (extras?.hasExtra(EXTRA_DESKTOP_UA) != true) desktopUa = trae.webDesktopUa()
            val (st, tr) = trae.sessionBinding()
            if (expectState.isEmpty()) expectState = st
            if (expectTrace.isEmpty()) expectTrace = tr
            // cookie 兜底交付前先真换票校验，访客态不交付；换票带本页 UA
            if (evidenceValidator == null && evidenceValidatorUa == null) {
                setEvidenceValidator(uaAware = { cookie, ua ->
                    runCatching {
                        trae.loginFromWebPayload(cookie, ua)
                    }.getOrNull() != null
                })
            }
        }
        cookieDomain = withScheme(extras?.getStringExtra(EXTRA_COOKIE_DOMAIN).orEmpty())
        captureCookieDomain =
            withScheme(extras?.getStringExtra(EXTRA_CAPTURE_COOKIE_DOMAIN).orEmpty())
        urlCredKeys = extras?.getStringExtra(EXTRA_URL_CRED_KEYS).orEmpty()
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        interceptApis = extras?.getStringExtra(EXTRA_INTERCEPT_API)
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        titleView.text = extras?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "登录授权"
        titleView.setOnLongClickListener { hardReload(); true }
        statusView.setOnLongClickListener { showDiagDialog(); true }
        val diagChip = TextView(this)
        diagChip.text = "诊断 · 点开可复制"
        diagChip.textSize = 10f
        diagChip.gravity = android.view.Gravity.END
        diagChip.setPadding(0, 6, 28, 10)
        diagChip.setTextColor(getColor(R.color.text_tertiary))
        diagChip.setOnClickListener { showDiagDialog() }
        (v as? ViewGroup)?.addView(
            diagChip,
            android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        if (cookieEvidenceHost.isNotEmpty()) {
            appendDiag("COOKIE 兜底通道已启用 host=$cookieEvidenceHost · 基线在清理登录态后记录")
        }

        v.findViewById<TextView>(R.id.btn_close).setOnClickListener { cancelAndFinish() }
        val btnDone = v.findViewById<TextView>(R.id.btn_done)
        if (pollOnly) {
            // poll 型：页内完成授权后点「确认登录」交付，换票由渠道自己轮询
            btnDone.visibility = View.VISIBLE
            btnDone.text = "确认登录"
            btnDone.setOnClickListener { cancelAndFinish() }
        }
        if (customScheme) {
            // 上游回跳自定义协议：自动跳转会被本机拦下（无注册者），但拦下的回调
            // 已经交付。这里给个按钮，让用户卡住时有路可走 —— 点它会触发页面自己的
            // 「打开 Loomy」跳转，那次跳转同样会被 intercept 拦下当回调交付。
            btnDone.visibility = View.VISIBLE
            btnDone.text = "完成登录"
            btnDone.setOnClickListener {
                statusView.visibility = View.VISIBLE
                statusView.text = "正在从网页取回登录凭据…"
                statusView.setTextColor(getColor(R.color.text_secondary))
                triggerDesktopCallback()
            }
        }
        if (cookieEvidenceHost.isNotEmpty() && !captureMode && cookieDomain.isEmpty()) {
            btnDone.visibility = View.VISIBLE
            btnDone.text = "我已在网页登录"
            btnDone.setOnClickListener {
                statusView.visibility = View.VISIBLE
                statusView.text = "正在读取网页登录状态…"
                statusView.setTextColor(getColor(R.color.text_secondary))
                cookieEvidenceAttempts = 0
                cookieEvidenceSent = false
                // 手动确认是用户明确说「我已经登录好了」：清掉失败缓存，
                // 允许用同一串 Cookie 再换一次票（否则会被自动探测的失败记录挡住）。
                cookieEvidenceLastTried = ""
                when (tryCookieEvidence("手动确认")) {
                    EvidenceOutcome.CHECKING -> Unit
                    EvidenceOutcome.DELIVERED -> Unit
                    EvidenceOutcome.NO_COOKIE -> {
                        statusView.text = getString(R.string.weblogin_no_cookie)
                        statusView.setTextColor(getColor(R.color.bad))
                    }
                    EvidenceOutcome.UNCHANGED -> {
                        statusView.text = getString(R.string.weblogin_state_unchanged)
                        statusView.setTextColor(getColor(R.color.bad))
                    }
                }
            }
        }
        if (captureMode) {
            btnDone.visibility = View.VISIBLE
            btnDone.setOnClickListener {
                statusView.visibility = View.VISIBLE
                statusView.text = "正在读取登录凭据…"
                statusView.setTextColor(getColor(R.color.text_secondary))
                dumpStorage()
                web.postDelayed({ if (capturedBody == null) reportPageState() }, 1200)
            }
        }
        if (cookieDomain.isNotEmpty()) {
            btnDone.visibility = View.VISIBLE
            btnDone.text = "已完成登录"
            btnDone.setOnClickListener {
                statusView.visibility = View.VISIBLE
                statusView.text = "正在读取登录状态…"
                statusView.setTextColor(getColor(R.color.text_secondary))
                val c = bestCookie(cookieDomain)
                appendDiag("手动确认：cookie 长度=${c.length}")
                dumpStorageThen(c) { merged ->
                    if (merged.isBlank()) {
                        statusView.text = "还没读到登录状态，请确认已经登录成功"
                        statusView.setTextColor(getColor(R.color.bad))
                    } else {
                        val cookieOnly = merged.substringBefore("---STORAGE---")
                        val names = cookieOnly.split(";")
                            .map { it.trim().substringBefore("=").trim() }
                            .filter { it.isNotEmpty() }
                        appendDiag("回传：cookie=${cookieOnly.length} 总长=${merged.length}")
                        appendDiag("cookie 键名=${names.joinToString(",")}")
                        statusView.visibility = View.VISIBLE
                        statusView.textSize = 9f
                        statusView.setText(
                            getString(
                                R.string.weblogin_cookie_read,
                                cookieOnly.length,
                                names.take(12).joinToString(","),
                                if (names.size > 12) "…" else "",
                            )
                        )
                        statusView.setTextColor(getColor(R.color.text_secondary))
                        if (cookieValidator != null) {
                            // 校验器吃完整捕获体（cookie+STORAGE），localStorage 型渠道靠 STORAGE 段
                            cookieUsable(merged, "手动确认登录") { ok ->
                                if (ok && !delivered) finishWithCaptured(merged)
                                else if (!ok) statusView.text = "登录还没完成，请继续完成页面上的步骤"
                            }
                        } else {
                            finishWithCaptured(merged)
                        }
                    }
                }
            }
        }
        statusView.setOnClickListener { retry() }

        clearLoginCookiesFor(startUrl, cookieDomain)

        // Cookie 基线在清理登录态之后记录，兜底通道用「长度 > 基线」判新登录
        if (cookieEvidenceHost.isNotEmpty()) {
            cookieEvidenceBaseline = bestCookie(cookieEvidenceHost).length
            appendDiag("COOKIE 兜底基线 · 清理后记录长度=$cookieEvidenceBaseline")
        }
        if (cookieDomain.isNotEmpty()) {
            cookieDomainBaseline = bestCookie(cookieDomain).length
            appendDiag("COOKIE 登录基线 · 清理后长度=$cookieDomainBaseline")
        }

        setupWeb()

        if (startUrl.isBlank()) {
            showError("缺少授权地址 · url")
        } else {
            runCatching {
                val p = callbackPrefix.toUri().port
                if (p > 0 && !callerListens) startCallbackServer(p)
            }
            web.loadUrl(startUrl)
        }

        appendDiag(
            "=== WebLogin capture=$captureMode\n=== url=$startUrl\n" +
                    "=== apiFilter=${if (interceptApis.isEmpty()) "(空=不过滤)" else interceptApis.toString()}"
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWeb() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        // 移动 UA 时按设备宽度渲染（尊重页面 viewport）；桌面 UA 才用宽视口缩放。
        val mobileLayout = !desktopUa && realUa && !uaRetried
        s.loadWithOverviewMode = !mobileLayout
        s.useWideViewPort = !mobileLayout
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        @Suppress("DEPRECATION")
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        // UA 选择：渠道声明桌面 UA → 桌面串；否则本机移动 UA（realUa=false 才退桌面）。
        val chosenUa = when {
            desktopUa -> desktopUaString
            realUa && !uaRetried -> mobileUa()
            else -> desktopUaString
        }
        s.userAgentString = chosenUa
        appendDiag("ENV UA=${chosenUa} realUa=$realUa desktopUa=$desktopUa")

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)

        val wvPkg = WebView.getCurrentWebViewPackage()
        val thirdParty = runCatching { cm.acceptThirdPartyCookies(web) }.getOrDefault(false)
        appendDiag(
            "ENV 机型=${android.os.Build.MANUFACTURER}/${android.os.Build.BRAND}/" +
                "${android.os.Build.MODEL} Android=${android.os.Build.VERSION.RELEASE} " +
                "SDK=${android.os.Build.VERSION.SDK_INT}")
        appendDiag(
            "ENV WebView内核=${wvPkg?.packageName ?: "(API<26 读不到)"}/" +
                "${wvPkg?.versionName ?: "-"} " +
                "domStorage=${s.domStorageEnabled} 第三方Cookie=$thirdParty " +
                "混合内容=${when (s.mixedContentMode) {
                    WebSettings.MIXED_CONTENT_ALWAYS_ALLOW -> "ALWAYS_ALLOW"
                    WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE -> "COMPATIBILITY"
                    else -> "DEFAULT"
                }}")

        web.setBackgroundColor(getColor(R.color.surface))
        web.isVerticalScrollBarEnabled = true

        if (captureMode) {
            web.addJavascriptInterface(Bridge(), "AndroidBridge")
        }

        web.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean {
                val u = request?.url?.toString().orEmpty()
                if (u.isNotEmpty()) logNav("JUMP " + u)
                if (intercept(u)) return true
                if (!isWebScheme(u)) {
                    appendDiag("拦下非网页 scheme，交给系统处理：" + u.take(80))
                    openExternalScheme(u)
                    return true
                }
                return false
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                val u = url.orEmpty()
                if (intercept(u)) return true
                if (u.isNotEmpty() && !isWebScheme(u)) {
                    appendDiag("拦下非网页 scheme，交给系统处理：" + u.take(80))
                    openExternalScheme(u)
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: android.webkit.WebResourceRequest?
            ): android.webkit.WebResourceResponse? {
                sniffCookie(request)
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (errorPage) return
                if (!url.isNullOrEmpty()) lastKnownPageUrl = url
                logNav("LOAD " + url.orEmpty())
                statusView.visibility = View.VISIBLE
                statusView.text = LOADING_HINT
                statusView.setTextColor(getColor(R.color.text_secondary))
                injectEnvConsistency(desktopUa || !realUa || uaRetried)
                injectHook()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (errorPage) return
                logNav("DONE " + url.orEmpty())
                val kind = classifyCallback(url.orEmpty())
                val kindText = when (kind) {
                    CallbackKind.LOOPBACK -> "loopback"
                    CallbackKind.SSO_HOP -> "sso-callback"
                    CallbackKind.NONE -> "都没命中"
                }
                appendDiag(
                    "DONE 最终URL=${url.orEmpty().take(160)}" +
                        " 回调路=$kindText" +
                        " 命中回调前缀=${url.orEmpty().startsWith(callbackPrefix) && callbackPrefix.isNotEmpty()}")
                statusView.visibility = View.GONE
                watchBlankPage()
                injectEnvConsistency(desktopUa || !realUa || uaRetried)
                injectHook()
                installRequestHook()
                startLoginProbe()
                startStateProbe()
                startCookieEvidenceProbe()
                startCookieLoginProbe()
            }

            override fun onReceivedError(
                view: WebView?, request: WebResourceRequest?, error: WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return
                val failedUrl = request?.url?.toString().orEmpty()
                if (failedUrl.isNotEmpty() && classifyCallback(failedUrl) == CallbackKind.SSO_HOP) {
                    // ⚠ 顺序不能反：中转**带票**时，加载失败也得先把票收下来。
                    // 否则这里直接走「等待 Cookie 兜底」并 return，票就随这个
                    // 失败的页面一起丢了 —— 现象仍是「认证中…」。
                    if (ssoHopHasTicket(failedUrl)) {
                        appendDiag("ERR 上游中转带票但加载失败，直接结算 ${failedUrl.take(160)}")
                        if (intercept(failedUrl)) return
                    }
                    appendDiag("ERR 上游中转加载失败 · 等待 Cookie 兜底${failedUrl.take(160)}")
                    statusView.visibility = View.VISIBLE
                    statusView.text = "上游跳转失败，正在从登录状态补齐…"
                    statusView.setTextColor(getColor(R.color.warn))
                    tryCookieEvidence("中转失败")
                    return
                }
                if (failedUrl.isNotEmpty() && intercept(failedUrl)) return
                val desc = error?.description?.toString().orEmpty().ifBlank { "未知错误" }
                val code = error?.errorCode ?: -1
                appendDiag(
                    "ERR 主文档 code=$code desc=$desc url=${failedUrl.take(180)} " +
                        "cur=${view?.url.orEmpty().take(140)} ua=${view?.settings?.userAgentString?.take(60)}")
                if (realUa && !desktopUa && !uaRetried && !errorPage &&
                    !(callbackPrefix.isNotEmpty() && failedUrl.startsWith(callbackPrefix))) {
                    uaRetried = true
                    appendDiag("UA 降级：本机移动 UA 加载失败，改用桌面 UA 重试一次")
                    runCatching {
                        view?.settings?.userAgentString = desktopUaString
                        view?.loadUrl(failedUrl.ifEmpty { startUrl })
                    }
                    return
                }
                showError("$desc · $code")
            }

            override fun onReceivedHttpError(
                view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame != true) return
                val code = errorResponse?.statusCode ?: -1
                val u = request?.url?.toString().orEmpty()
                val isCallback = u.startsWith(callbackPrefix) && callbackPrefix.isNotEmpty()
                appendDiag(
                    "HTTPERR ${if (isCallback) "回调" else "主文档"} $code url=${u.take(180)} " +
                        "mime=${errorResponse?.mimeType.orEmpty()} reason=${errorResponse?.reasonPhrase.orEmpty()}")
                if (code >= 400) {
                    showError(
                        if (isCallback) "云端拒绝了这次授权回调 · HTTP $code"
                        else "授权页返回 HTTP $code")
                }
            }

            override fun onReceivedSslError(
                view: WebView?, handler: SslErrorHandler?, error: SslError?
            ) {
                handler?.cancel()
                showError("证书校验失败 ${error?.primaryError ?: -1}")
            }
        }
    }

    private fun nonceOk(nonce: String?): Boolean {
        if (nonce != null && nonce == bridgeNonce) return true
        if (!bridgeNonceRejectLogged) {
            bridgeNonceRejectLogged = true
            runCatching { appendDiag("桥调用未带本页会话令牌，已忽略 · 可能来自子帧或外部脚本") }
        }
        return false
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onApiCall(nonce: String?, url: String?, hasToken: Boolean) {
            if (!nonceOk(nonce)) return
            if (url.isNullOrEmpty()) return
            if (!isBridgeCallTrusted()) return
            val short = url.substringAfter("://", url).take(70)
            runOnUiThread {
                if (apiCalls.lastOrNull() != short) {
                    apiCalls.add(short)
                    while (apiCalls.size > 12) apiCalls.removeAt(0)
                    appendDiag("API " + short + if (hasToken) "   <<< 含 access_token >>>" else "")
                }
            }
        }

        @JavascriptInterface
        fun onApiResponse(nonce: String?, url: String?, body: String?) {
            if (!nonceOk(nonce)) return
            if (capturedBody != null || body.isNullOrEmpty()) return
            if (!isBridgeCallTrusted()) { appendDiag("onApiResponse 来源不可信，已忽略"); return }
            if (pollOnly) return
            if (cookieDomain.isNotEmpty()) {
                appendDiag("onApiResponse 忽略 · Cookie 模式渠道url=${url?.take(50)}")
                return
            }
            if (interceptApis.isNotEmpty() &&
                interceptApis.none { url?.contains(it) == true }) return
            if (!body.contains("\"access_token\"")) return
            val tok = Regex("\"access_token\"\\s*:\\s*\"([^\"]+)\"").find(body)
                ?.groupValues?.get(1).orEmpty()
            if (tok.isNotEmpty() && isVisitorToken(tok)) {
                runOnUiThread { appendDiag("忽略访客 token · 来自响应 $url") }
                return
            }
            capturedBody = body
            runOnUiThread {
                appendDiag("CAPTURED url=${url?.take(70)} len=${body.length}")
                finishWithCaptured(body)
            }
        }

        @JavascriptInterface
        fun onAuthHeader(nonce: String?, value: String?) {
            if (!nonceOk(nonce)) return
            if (capturedBody != null || value.isNullOrEmpty()) return
            if (!isBridgeCallTrusted()) { appendDiag("onAuthHeader 来源不可信，已忽略"); return }
            if (pollOnly) {
                appendDiag("onAuthHeader 忽略 · poll 型授权页不自动交付")
                return
            }
            if (cookieDomain.isNotEmpty()) {
                appendDiag("onAuthHeader 忽略 · Cookie 模式渠道不自动完成")
                return
            }
            val token = value.removePrefix("Bearer ").removePrefix("bearer ").trim()
            if (token.length < 20) return
            capturedBody = token
            runOnUiThread { finishWithCaptured("{\"access_token\":\"$token\"}") }
        }

        @JavascriptInterface
        fun onStorageDump(nonce: String?, dump: String?) {
            if (!nonceOk(nonce)) return
            if (capturedBody != null || dump.isNullOrEmpty()) return
            if (!isBridgeCallTrusted()) { appendDiag("onStorageDump 来源不可信，已忽略"); return }
            appendDiag("STORAGE 到达：${dump.length} 字符，" +
                "键数≈${dump.count { it == '\n' } + 1}，" +
                "含access_token=${dump.contains("access_token")}，" +
                "含JWT=${dump.contains("eyJ")}")
            storageDumpSink?.let { sink ->
                storageDumpSink = null
                runOnUiThread { sink(dump) }
                return
            }
            val looksLikeRealToken = dump.contains("\"access_token\":\"eyJ") ||
                dump.contains("\"accessToken\":\"eyJ") ||
                Regex("\"raccoon_token\"\\s*:\\s*\"[A-Za-z0-9._-]{20,}\"").containsMatchIn(dump)
            if (looksLikeRealToken && cookieDomain.isEmpty()) {
                capturedBody = dump
                runOnUiThread { finishWithCaptured(dump) }
            } else {
                runOnUiThread {
                    statusView.visibility = View.VISIBLE
                    statusView.textSize = 9f
                    statusView.setTextColor(getColor(R.color.bad))
                    statusView.text = "没有读到登录态，请重试"
                    appendDiag("页面存储里没有登录态，原文长度=" + dump.length)
                    com.ribbon.gateway.core.RLog.e("WebLogin",
                        "页面存储里没有登录态，原文前400字符（已脱敏）=" +
                            redactSecrets(dump.take(400)))
                }
            }
        }
    }

    private fun injectHook() {
        if (!captureMode) return
        if (cookieDomain.isNotEmpty()) return
        val targets = interceptApis.joinToString(",") { "'" + it + "'" }
        val js = """
(function(){
  if (typeof AndroidBridge === 'undefined') return;
  if (window.__dshHook) return;
  window.__dshHook = true;
  var N = '$bridgeNonce';
  var T = [$targets];
  function hit(u){
    if (T.length === 0) return true;   // 空 = 不按路径过滤，任何响应都看
    if (!u) return false;
    for (var i = 0; i < T.length; i++) { if (u.indexOf(T[i]) >= 0) return true; }
    return false;
  }
  function report(u, t){
    try {
      var hasT = !!(t && t.indexOf('access_token') >= 0);
      AndroidBridge.onApiCall(N, String(u || ''), hasT);
      if (!hasT) return;
      if (!hit(u)) return;
      AndroidBridge.onApiResponse(N, String(u || ''), t);
    } catch (e) {}
  }
  // ⚠ 拦请求头：页面登录后必然发带 Authorization 的请求，
  // 从这里抓 token 不受 httpOnly cookie 限制，最可靠
  try {
    var SRH = XMLHttpRequest.prototype.setRequestHeader;
    XMLHttpRequest.prototype.setRequestHeader = function(k, v){
      try {
        if (k && String(k).toLowerCase() === 'authorization' && v && String(v).length > 24) {
          AndroidBridge.onAuthHeader(N, String(v));
        }
      } catch (e) {}
      return SRH.apply(this, arguments);
    };
  } catch (e) {}
  try {
    var OFH = window.fetch;
    if (OFH) {
      window.fetch = function(input, init){
        try {
          var h = (init && init.headers) || (input && input.headers);
          if (h) {
            if (typeof h.get === 'function') {
              var av = h.get('authorization') || h.get('Authorization');
              if (av) AndroidBridge.onAuthHeader(N, String(av));
            } else if (typeof h === 'object') {
              for (var kk in h) {
                if (kk.toLowerCase() === 'authorization' && h[kk]) {
                  AndroidBridge.onAuthHeader(N, String(h[kk]));
                }
              }
            }
          }
        } catch (e) {}
        return OFH.apply(this, arguments);
      };
    }
  } catch (e) {}
  // ⚠ Raccoon 的 token 在 cookie `xhx_token`（非 httpOnly），轮询它
  try {
    var lastTok = '';
    setInterval(function(){
      try {
        var m = document.cookie.match(/(?:^|;\s*)xhx_token=([^;]*)/);
        if (m) {
          var t = decodeURIComponent(m[1]);
          if (t && t !== lastTok && t.split('.').length === 3) {
            lastTok = t;
            window.__DSH_TOKEN__ = t;
            try { AndroidBridge.onAuthHeader(N, 'Bearer ' + t); } catch (e) {}
          }
        }
      } catch (e) {}
    }, 1200);
  } catch (e) {}
  try {
    var XO = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function(m, u){ this.__u = u; return XO.apply(this, arguments); };
    var XS = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.send = function(){
      var self = this;
      this.addEventListener('load', function(){ report(self.__u || self.responseURL, self.responseText); });
      return XS.apply(this, arguments);
    };
  } catch (e) {}
  try {
    var OF = window.fetch;
    if (OF) {
      window.fetch = function(input, init){
        var u = (typeof input === 'string') ? input : (input && input.url);
        return OF.apply(this, arguments).then(function(r){
          try { r.clone().text().then(function(t){ report(u, t); }); } catch (e) {}
          return r;
        });
      };
    }
  } catch (e) {}
  // SPA 换页走 history API，不触发 WebView 任何回调 —— 记下来才知道页面有没有偷偷跳走
  try {
    var OP = history.pushState, OR = history.replaceState;
    function nav(kind, u){
      try { AndroidBridge.onApiCall(N, 'SPA ' + kind + ' -> ' + String(u), false); } catch (e) {}
    }
    history.pushState = function(){ nav('pushState', arguments[2]); return OP.apply(this, arguments); };
    history.replaceState = function(){ nav('replaceState', arguments[2]); return OR.apply(this, arguments); };
  } catch (e) {}
})();
""".trimIndent()
        runCatching { web.evaluateJavascript(js, null) }
        startLoginProbe()
    }

    private var stateProbeLeft = 0
    private var lastHref = ""
    private var stateProbeRunning = false

    private fun startCookieEvidenceProbe() {
        if (cookieEvidenceHost.isEmpty() || evidenceProbeRunning) return
        evidenceProbeRunning = true
        evidenceProbeLeft = 40
        evidenceProbeTick()
    }

    private fun evidenceProbeTick() {
        if (evidenceProbeLeft <= 0 || delivered || isFinishing || isDestroyed) return
        val round = evidenceProbeLeft
        evidenceProbeLeft--
        if (round <= EVIDENCE_PROBE_WARMUP) {
            tryCookieEvidence("自动探测")
        }
        if (delivered) return
        runCatching { web.postDelayed({ evidenceProbeTick() }, 3000) }
    }

    private fun startStateProbe() {
        if (!captureMode || stateProbeRunning) return
        stateProbeRunning = true
        stateProbeLeft = 24
        stateProbeTick()
    }

    private var cookieLoginProbeRunning = false
    private var cookieLoginProbeLeft = 0

    /** cookie 登录模式的自动探测：登录后 cookie 变长即交付。 */
    private fun startCookieLoginProbe() {
        if (cookieDomain.isEmpty() || cookieLoginProbeRunning) return
        cookieLoginProbeRunning = true
        cookieLoginProbeLeft = 40
        cookieLoginProbeTick()
    }

    private fun cookieLoginProbeTick() {
        if (cookieLoginProbeLeft <= 0 || delivered || isFinishing || isDestroyed) return
        cookieLoginProbeLeft--
        tryCookieLoginAuto()
        if (delivered) return
        runCatching { web.postDelayed({ cookieLoginProbeTick() }, 3000) }
    }

    /** 自动探测最近一次 dump 的 cookie 原文；没变就跳过整段 JS dump。 */
    private var cookieAutoLastDumped = ""

    /** 同一串 cookie 连续跳过的轮数；每 5 轮兜底 dump 一次，兜住 storage 单独变化的渠道。 */
    private var cookieAutoSameRounds = 0

    /** 检测到登录态变化时交付；同一捕获体只校验一次，成败都记指纹。 */
    private fun tryCookieLoginAuto() {
        if (delivered || cookieDomain.isEmpty()) return
        val cookie = bestCookie(cookieDomain)
        // localStorage 型渠道（麦吉）cookie 全是埋点、没有登录特征键：
        // 有校验器时空 cookie 也往下走，凭据由 STORAGE 段供给、校验器判真伪。
        if (cookie.isBlank() && cookieValidator == null) return
        if (cookie.isNotEmpty() && !hasLoginHintKey(cookie) && cookieValidator == null) return
        // cookie 原文没变时跳过 dump；每 5 轮兜底一次，兜住 storage 单独变化的渠道
        if (cookieValidator != null && cookie == cookieAutoLastDumped) {
            cookieAutoSameRounds++
            if (cookieAutoSameRounds % 5 != 0) return
        } else {
            cookieAutoSameRounds = 0
        }
        cookieAutoLastDumped = cookie
        appendDiag("COOKIE 登录探测：长度=${cookie.length} 基线=$cookieDomainBaseline")
        dumpStorageThen(cookie) { merged ->
            if (merged.isBlank() || delivered) return@dumpStorageThen
            if (cookieValidator != null) {
                // 校验器吃完整捕获体：localStorage 型渠道（麦吉等）凭据在 STORAGE 段。
                // cookieUsable 按捕获体指纹去重，访客态失败后同串不再重试。
                cookieUsable(merged, "自动探测") { ok ->
                    if (ok && !delivered) finishWithCaptured(merged)
                }
            } else {
                // 无校验器：连续两轮同一串 cookie 才交付，防半成品访客态
                if (cookie == cookieDomainLastSeen) return@dumpStorageThen
                if (cookie != cookieDomainPending) {
                    cookieDomainPending = cookie
                    appendDiag("COOKIE 登录候选：长度=${cookie.length} 等下一轮确认")
                    return@dumpStorageThen
                }
                cookieDomainLastSeen = cookie
                finishWithCaptured(merged)
            }
        }
    }

    /** cookie 里是否有登录态特征键。 */
    private fun hasLoginHintKey(cookie: String): Boolean {
        for (kv in cookie.split(";")) {
            val k = kv.substringBefore('=').trim().lowercase()
            if (k.isEmpty()) continue
            if (COOKIE_LOGIN_HINTS.any { k.contains(it) }) return true
        }
        return false
    }

    private fun stateProbeTick() {
        if (stateProbeLeft <= 0 || capturedBody != null || delivered) return
        if (isFinishing || isDestroyed) return
        stateProbeLeft--
        reportPageState()
        runCatching { web.postDelayed({ stateProbeTick() }, 1500) }
    }

    private fun reportPageState() {
        val js = """
(function(){
  var hasLogin = !!(document.getElementById('login-title') ||
                    document.querySelector('.auth-card, [aria-labelledby="login-title"]'));
  var txt = (document.body ? (document.body.innerText || '') : '').slice(0, 200);
  var nls = -1; try { nls = localStorage.length; } catch (e) {}
  var ck = -1; try { ck = (document.cookie || '').length; } catch (e) {}
  return JSON.stringify({
    href: location.href,
    title: document.title || '',
    login: hasLogin,
    cookie: ck,
    ls: nls,
    hook: !!window.__dshHook,
    head: txt.replace(/\s+/g, ' ').slice(0, 90)
  });
})();
""".trimIndent()
        runCatching {
            web.evaluateJavascript(js, android.webkit.ValueCallback { r ->
                if (r == null || r == "null") return@ValueCallback
                val obj = runCatching {
                    org.json.JSONObject(org.json.JSONTokener(r).nextValue() as String)
                }.getOrNull() ?: return@ValueCallback
                val href = obj.optString("href")
                if (href.isNotEmpty() && href != lastHref) {
                    if (lastHref.isNotEmpty()) appendDiag("HREF 变化 $lastHref -> $href")
                    lastHref = href
                }
                appendDiag(
                    "STATE url=" + obj.optString("href") +
                            " title=" + obj.optString("title") +
                            " 登录框=" + obj.optBoolean("login") +
                            " hook=" + obj.optBoolean("hook") +
                            " cookie=" + obj.optInt("cookie") +
                            " ls=" + obj.optInt("ls") +
                            " head=" + obj.optString("head").take(50)
                )
            })
        }
    }

    private fun logNav(entry: String) {
        val line = entry.replace("https://xiaohuanxiong.com", "").take(56)
        if (navLog.lastOrNull() == line) return
        navLog.add(line)
        while (navLog.size > 8) navLog.removeAt(0)
        appendDiag("NAV " + entry)
    }

    private fun appendDiag(line: String) {
        synchronized(diag) {
            if (diag.length > 20000) diag.setLength(0)
            val safe = redactSecrets(line).replace("\n", " ")
            diag.append(safe).append('\n')
            writeDiagFile(diag.toString())
            if (mirrorLog) {
                runCatching { com.ribbon.gateway.core.RLog.i("WebLogin", "[登录页] $safe") }
            }
        }
    }

    private fun redactSecrets(s: String): String {
        var out = s
        out = Regex("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}")
            .replace(out) { "<JWT已脱敏:${it.value.length}>" }
        out = Regex(
            "([\"']?(?:access_token|accessToken|refresh_token|refreshToken|" +
            "id_token|session_token|sessionid|cookie|secret|password|appSecret)" +
            "[\"']?\\s*[:=]\\s*)(\"[^\"]{4,}\"|'[^']{4,}'|[A-Za-z0-9._\\-]{8,})",
            RegexOption.IGNORE_CASE
        ).replace(out) { m -> m.groupValues[1] + "<已脱敏:${m.groupValues[2].length}>" }
        out = Regex("[A-Za-z0-9_-]{32,}").replace(out) { "<长串已脱敏:${it.value.length}>" }
        return out
    }

    private fun writeDiagFile(text: String) {
        runCatching {
            java.io.File(filesDir, "weblogin-diag.txt").writeText(text)
        }.onFailure {
            com.ribbon.gateway.core.RLog.w("Gate", "诊断写入私有目录失败: ${it.message}")
        }
    }

    private fun clearLoginCookiesFor(startUrl: String, cookieDomain: String) {
        val hosts = LinkedHashSet<String>()

        fun addWithParents(rawUrl: String) {
            if (rawUrl.isBlank()) return
            val host = runCatching {
                java.net.URI(rawUrl).host?.lowercase()
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
            hosts.add(host)
            val parts = host.split(".")
            for (i in 1 until parts.size - 1) {
                hosts.add(parts.drop(i).joinToString("."))
            }
        }

        addWithParents(startUrl)
        addWithParents(cookieDomain)
        if ((startUrl + cookieDomain).contains("trae.cn") ||
            (startUrl + cookieDomain).contains("trae.com.cn")) {
            hosts.add("trae.cn")
            hosts.add("www.trae.cn")
            hosts.add("api.trae.cn")
            hosts.add("trae.com.cn")
            hosts.add("api.trae.com.cn")
        }
        val isBaidu = (startUrl + cookieDomain).contains("baidu.com")
        if (isBaidu) {
            hosts.add("baidu.com")
            hosts.add("bce.baidu.com")
            hosts.add("passport.baidu.com")
        }

        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        var removed = 0
        for (h in hosts) {
            for (scheme in listOf("https", "http")) {
                val url = "$scheme://$h"
                val before = runCatching { cm.getCookie(url) }.getOrNull().orEmpty()
                if (before.isEmpty()) continue
                runCatching { cm.setCookie(url, "") }
                for (kv in before.split(";")) {
                    val k = kv.substringBefore('=').trim()
                    if (k.isEmpty()) continue
                    runCatching { cm.setCookie(url, "$k=; Max-Age=0; Path=/") }
                    for (path in listOf("/", "/passport/", "/v2/", "/api/", "/console/")) {
                        runCatching { cm.setCookie(url, "$k=; Max-Age=0; Path=$path") }
                    }
                    runCatching {
                        cm.setCookie(url, "$k=; Max-Age=0; Path=/; Domain=.baidu.com")
                    }
                }
                removed++
                appendDiag("清理登录态：$url 原有 ${before.length} 字符")
            }
        }
        runCatching { cm.flush() }
        val isTrae = (startUrl + cookieDomain).contains("trae.cn") ||
            (startUrl + cookieDomain).contains("trae.com.cn")
        if (isBaidu || isTrae) {
            runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
            runCatching { web.clearFormData() }
            runCatching { web.clearHistory() }
        }
        appendDiag("清 cookie 完成：命中 $removed 个域（范围 ${hosts.joinToString(",")}）")
    }

    private fun hardReload() {
        errorPage = false
        navLog.clear()
        statusView.visibility = View.GONE
        val target = web.url?.takeIf { it.startsWith("http") } ?: startUrl
        if (target.isNotBlank()) web.loadUrl(target) else showError("缺少授权地址 · url")
    }

    private fun activateLogin() {
        // poll 型授权页不自动点击任何元素：设备码页输入手机号时误触会跳页
        if (pollOnly) return
        val js = """
(function(){
  function visible(el){
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) return false;
    var s = window.getComputedStyle(el);
    return s.display !== 'none' && s.visibility !== 'hidden' && s.opacity !== '0';
  }
  // 已有登录框：只滚动到位，不自动点击
  var ids = ['login-title','loginForm','login-form'];
  for (var i = 0; i < ids.length; i++) {
    var el = document.getElementById(ids[i]);
    if (visible(el)) { el.scrollIntoView({block:'center'}); return 'form'; }
  }
  var card = document.querySelector('.auth-card, [aria-labelledby="login-title"]');
  if (visible(card)) { card.scrollIntoView({block:'center'}); return 'card'; }
  // 营销首页：替用户点开「立即登录/登录」入口，省一步手动找
  var texts = ['立即登录','登录/注册','登录 / 注册','登录','Sign in','Log in'];
  var els = document.querySelectorAll('a,button,div[role="button"],span');
  for (var t = 0; t < texts.length; t++) {
    for (var j = 0; j < els.length; j++) {
      var t2 = (els[j].textContent || '').trim();
      if (t2 === texts[t] && visible(els[j])) { els[j].click(); return 'clicked'; }
    }
  }
  return 'none';
})();
""".trimIndent()
        runCatching {
            web.evaluateJavascript(js, android.webkit.ValueCallback { result ->
                if (result != null && result != "null" && !result.contains("none")) {
                    loginProbeLeft = 0
                }
            })
        }
    }

    private var loginProbeLeft = 0

    private fun startLoginProbe() {
        loginProbeLeft = 10
        probeTick()
    }

    private fun probeTick() {
        if (loginProbeLeft <= 0) return
        loginProbeLeft--
        activateLogin()
        if (loginProbeLeft > 0) {
            web.postDelayed({ probeTick() }, 1200)
        }
    }

    private fun installRequestHook() {
        val js = """
(function(){
  if (window.__wbHooked) return;
  window.__wbHooked = true;
  window.__wbCaptured = [];
  function push(o) {
    try {
      if (window.__wbCaptured.length > 40) window.__wbCaptured.shift();
      window.__wbCaptured.push(o);
    } catch (e) {}
  }
  // fetch
  var of = window.fetch;
  if (of) {
    window.fetch = function(input, init) {
      try {
        var u = (typeof input === "string") ? input : (input && input.url) || "";
        var h = (init && init.headers) || {};
        var auth = "";
        try {
          if (typeof h.get === "function") auth = h.get("authorization") || h.get("Authorization") || "";
          else if (Array.isArray(h)) { for (var i=0;i<h.length;i++) { var kv=h[i]; if (kv && String(kv[0]).toLowerCase()==="authorization") auth=kv[1]; } }
          else { for (var k in h) { if (k.toLowerCase() === "authorization") auth = h[k]; } }
        } catch (e) {}
        push({ u: String(u).slice(0, 200), m: (init && init.method) || "GET", a: String(auth).slice(0, 4000) });
      } catch (e) {}
      return of.apply(this, arguments);
    };
  }
  // XHR
  var oo = XMLHttpRequest.prototype.open;
  var os = XMLHttpRequest.prototype.setRequestHeader;
  XMLHttpRequest.prototype.open = function(m, u) {
    try { this.__wbU = String(u).slice(0, 200); this.__wbM = m; this.__wbA = ""; } catch (e) {}
    return oo.apply(this, arguments);
  };
  XMLHttpRequest.prototype.setRequestHeader = function(k, v) {
    try { if (String(k).toLowerCase() === "authorization") this.__wbA = String(v).slice(0, 4000); } catch (e) {}
    return os.apply(this, arguments);
  };
  var send = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.send = function() {
    try { if (this.__wbU) push({ u: this.__wbU, m: this.__wbM, a: this.__wbA || "" }); } catch (e) {}
    return send.apply(this, arguments);
  };
})();
""".trimIndent()
        runCatching { web.evaluateJavascript(js, null) }
            .onFailure { appendDiag("注入请求 hook 失败: " + it.message) }
    }

    private fun collectCapturedRequests(then: (String) -> Unit) {
        val js = "(function(){try{return JSON.stringify(window.__wbCaptured||[])}catch(e){return \"[]\"}})()"
        runCatching {
            web.evaluateJavascript(js) { raw ->
                val text = runCatching {
                    org.json.JSONTokener(raw).nextValue() as? String
                }.getOrNull() ?: "[]"
                then(text)
            }
        }.onFailure { then("[]") }
    }
    private fun dumpStorageThen(cookie: String, then: (String) -> Unit) {
        val js = """
(function(){
  var N = '$bridgeNonce';
  var out = [];
  try {
    for (var i = 0; i < localStorage.length; i++) {
      var k = localStorage.key(i);
      var v = localStorage.getItem(k);
      if (v && v.length < 8192) out.push("ls:" + k + "=" + v);
    }
  } catch (e) {}
  try {
    for (var i = 0; i < sessionStorage.length; i++) {
      var k = sessionStorage.key(i);
      var v = sessionStorage.getItem(k);
      if (v && v.length < 8192) out.push("ss:" + k + "=" + v);
    }
  } catch (e) {}
  try { AndroidBridge.onStorageDump(N, out.join("\n")); } catch (e) {}
})();
""".trimIndent()
        val emitted = java.util.concurrent.atomic.AtomicBoolean(false)
        val prev = storageDumpSink
        storageDumpSink = { dump ->
            if (emitted.compareAndSet(false, true)) {
                storageDumpSink = prev
                collectCapturedRequests { reqs ->
                    val merged = buildString {
                        append(cookie)
                        if (dump.isNotBlank()) {
                            append("\n---STORAGE---\n").append(dump)
                        }
                        if (reqs.isNotBlank() && reqs != "[]") {
                            append("\n---REQUESTS---\n").append(reqs)
                        }
                    }
                    appendDiag("storage=${dump.length} reqs=${reqs.length}")
                    then(merged)
                }
            }
        }
        runCatching { web.evaluateJavascript(js, null) }
        web.postDelayed({
            if (emitted.compareAndSet(false, true)) {
                storageDumpSink = prev
                appendDiag("storage dump 超时，仅回传 cookie")
                then(cookie)
            }
        }, 1500)
    }

    @Volatile private var storageDumpSink: ((String) -> Unit)? = null
    private fun dumpStorage() {
        val js = """
(function(){
  var N = '$bridgeNonce';
  function cv(name){
    var parts = (document.cookie || '').split(';');
    for (var i = 0; i < parts.length; i++) {
      var kv = parts[i].trim(), j = kv.indexOf('=');
      if (j <= 0) continue;
      var k = kv.substring(0, j);
      if (k === name || k.slice(-name.length) === name) {
        try { return decodeURIComponent(kv.substring(j + 1)); } catch (e) { return kv.substring(j + 1); }
      }
    }
    return '';
  }
  // 官网把登录态写成 <prefix>raccoon_token cookie，直接拼成登录响应的形状回传
  try {
    var at = cv('raccoon_token'), rt = cv('raccoon_refresh_token');
    if (at) { AndroidBridge.onStorageDump(N, JSON.stringify({access_token: at, refresh_token: rt})); return; }
  } catch (e) {}
  var out = {};
  try {
    for (var i = 0; i < localStorage.length; i++) {
      var k = localStorage.key(i);
      out['ls:' + k] = localStorage.getItem(k);
    }
  } catch (e) {}
  try {
    for (var i = 0; i < sessionStorage.length; i++) {
      var k = sessionStorage.key(i);
      out['ss:' + k] = sessionStorage.getItem(k);
    }
  } catch (e) {}
  try { out['cookie'] = document.cookie; } catch (e) {}
  try { AndroidBridge.onStorageDump(N, JSON.stringify(out)); } catch (e) {}
})();
""".trimIndent()
        runCatching { web.evaluateJavascript(js, null) }
    }

    private fun jwtPayloadJson(token: String): org.json.JSONObject? = try {
        val parts = token.split(".")
        if (parts.size < 2) null else {
            val p = parts[1]
            val padded = p + "=".repeat((4 - p.length % 4) % 4)
            org.json.JSONObject(String(android.util.Base64.decode(
                padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)))
        }
    } catch (e: Exception) {
        null
    }

    private fun isVisitorToken(token: String): Boolean =
        jwtPayloadJson(token)?.optString("owner_type") == "visitors"

    @Volatile private var lastKnownPageUrl: String = ""

    /** 域名补 scheme：纯 host 补成 https://host，已带 scheme 的原样返回。 */
    private fun withScheme(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        if (t.contains("://")) return t
        return "https://" + t.substringBefore('/')
    }

    private fun uriHostOf(raw: String): String {
        if (raw.isBlank()) return ""
        return runCatching { java.net.URI(raw).host?.lowercase().orEmpty() }
            .getOrDefault("").removePrefix("www.")
    }

    private fun trustedBridgeHosts(): Set<String> {
        val out = LinkedHashSet<String>()
        fun add(raw: String) {
            val h = uriHostOf(raw)
            if (h.isNotEmpty()) out.add(h)
        }
        add(startUrl)
        add(cookieDomain)
        add(cookieEvidenceHost)
        if (ssoHopHost.isNotEmpty()) out.add(ssoHopHost.lowercase().removePrefix("www."))
        return out
    }

    private fun isBridgeCallTrusted(): Boolean {
        val curHost = uriHostOf(lastKnownPageUrl)
        if (curHost.isEmpty()) return false
        return trustedBridgeHosts().contains(curHost)
    }



    private val sniffedCookies = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun sniffCookie(request: android.webkit.WebResourceRequest?) {
        try {
            val h = request?.requestHeaders?.get("Cookie")
                ?: request?.requestHeaders?.get("cookie")
                ?: return
            if (h.isEmpty() || !h.contains(";")) return
            val reqUrl = request?.url ?: return
            val host = runCatching {
                java.net.URI(reqUrl.toString()).host?.lowercase()
            }.getOrNull() ?: return
            if (host.isEmpty()) return
            val prev = sniffedCookies[host]
            if (prev == null || h.length > prev.length) {
                sniffedCookies[host] = h
                appendDiag("嗅探 Cookie 头 host=$host 长度=${h.length}")
            }
        } catch (e: Exception) { }
    }

    private fun hostBelongsTo(host: String, domainUrl: String): Boolean {
        val target = runCatching {
            java.net.URI(domainUrl).host?.lowercase()
        }.getOrNull()?.removePrefix("www.") ?: return false
        val h = host.lowercase().removePrefix(".")
        if (h == target) return true
        return h.endsWith("." + target) || target.endsWith("." + h)
    }

    private fun bestCookie(domainUrl: String): String {
        val fromManager = collectCookie(domainUrl)
        val fromSniff = sniffedCookies.entries
            .filter { hostBelongsTo(it.key, domainUrl) }
            .sortedByDescending { it.value.length }
            .firstOrNull()?.value
            ?: ""
        if (fromSniff.isEmpty()) return fromManager
        if (fromManager.isEmpty()) return fromSniff
        appendDiag("Cookie 来源域=" + sniffedCookies.keys.filter { hostBelongsTo(it, domainUrl) })

        val seen = LinkedHashSet<String>()
        val out = StringBuilder()
        for (kv in (fromManager + "; " + fromSniff).split(";")) {
            val t = kv.trim()
            if (t.isEmpty()) continue
            val k = t.substringBefore("=").trim()
            if (k.isEmpty() || !seen.add(k)) continue
            if (out.isNotEmpty()) out.append("; ")
            out.append(t)
        }
        appendDiag("合并后 Cookie 长度=${out.length}（manager=${fromManager.length} sniff=${fromSniff.length}）")
        return out.toString()
    }
    private var urlCredKeys: List<String> = emptyList()

    private fun collectCookie(domainUrl: String): String {
        val host = domainUrl.substringAfter("://").substringBefore('/')
        val hosts = LinkedHashSet<String>()
        hosts.add("https://$host")
        val parts = host.split(".")
        for (i in 1 until parts.size) {
            val parent = parts.drop(i).joinToString(".")
            if (parent.count { it == '.' } >= 1 || parent == "baidu.com") {
                hosts.add("https://$parent")
            }
        }
        if (host.endsWith("baidu.com")) hosts.add("https://baidu.com")

        val rootDomain = parts.takeLast(2).joinToString(".")

        val RELATED_HOSTS = mapOf(
            "coze.cn" to listOf(
                "www.coze.cn", "space.coze.cn", "api.coze.cn", "code.coze.cn",
                "passport.coze.cn", "coze.cn",
                "www.volcengine.com", "console.volcengine.com", "volcengine.com",
                "console.volccloudidentity.com", "volccloudidentity.com",
            ),
            "qwenwork.cn" to listOf(
                "www.qwenwork.cn", "gateway.qwenwork.cn", "qwenwork.cn",
                "managed-agent.qwenwork.cn",
                "www.aliyun.com", "account.aliyun.com", "aliyun.com",
            ),
            "xfyun.cn" to listOf("sso.xfyun.cn", "agent.xfyun.cn", "xfyun.cn"),
            // 讯飞账号体系：登录在 xfyun.cn，业务在 xunfei.cn / xf-yun.com / xfinfr.com
            "xunfei.cn" to listOf(
                "loomyad.xunfei.cn", "www.xunfei.cn", "xunfei.cn",
                "sso.xfyun.cn", "agent.xfyun.cn", "www.xfyun.cn", "xfyun.cn",
                "account.xfinfr.com",
            ),
            // 百度：登录在 passport.baidu.com，控制台在 console.bce.baidu.com
            "baidu.com" to listOf(
                "passport.baidu.com", "console.bce.baidu.com", "login.bce.baidu.com",
                "bce.baidu.com", "dumate.baidu.com", "dumate-svc.baidu.com", "baidu.com",
            ),
            // 腾讯：WorkBuddy 业务在 copilot.tencent.com，授权页可能跳 QQ/微信登录
            "qq.com" to listOf(
                "qq.com", "www.qq.com", "graph.qq.com",
                "open.weixin.qq.com", "weixin.qq.com",
                "copilot.tencent.com", "www.workbuddy.cn", "www.codebuddy.cn",
                "workbuddy.cn", "codebuddy.cn", "tencent.com",
            ),
            // WorkBuddy 国际站
            "workbuddy.ai" to listOf(
                "www.workbuddy.ai", "workbuddy.ai", "codebuddy.ai", "www.codebuddy.ai",
            ),
            // MiniMax：国内 minimax.cn / minimaxi.com 两套域
            "minimax.cn" to listOf(
                "account.minimax.cn", "agent.minimax.cn", "minimax.cn",
                "www.minimaxi.com", "api.minimaxi.com", "minimaxi.com",
            ),
            "minimaxi.com" to listOf(
                "www.minimaxi.com", "api.minimaxi.com", "minimaxi.com",
                "account.minimax.cn", "agent.minimax.cn", "minimax.cn",
            ),
            // Qoder 国内站走阿里账号，登录在 account.aliyun.com
            "qoder.com.cn" to listOf(
                "qoder.com.cn", "www.qoder.com.cn", "gateway.qoder.com.cn",
                "openapi.qoder.com.cn", "account.aliyun.com", "www.aliyun.com",
                "aliyun.com", "signin.aliyun.com",
            ),
            // 商汤：小浣熊登录与业务同在 xiaohuanxiong.com
            "xiaohuanxiong.com" to listOf(
                "xiaohuanxiong.com", "www.xiaohuanxiong.com", "api.xiaohuanxiong.com",
            ),
        )
        RELATED_HOSTS[rootDomain]?.forEach { h -> hosts.add("https://$h") }

        listOf("www", "space", "passport", "api", "console", "account", "login").forEach { sub ->
            hosts.add("https://$sub.$rootDomain")
        }
        hosts.add("https://$rootDomain")
        val seen = LinkedHashSet<String>()
        val out = StringBuilder()
        for (h in hosts) {
            val c = runCatching { CookieManager.getInstance().getCookie(h) }
                .getOrNull().orEmpty()
            if (c.isEmpty()) continue
            for (kv in c.split(";")) {
                val k = kv.substringBefore('=').trim()
                if (k.isEmpty() || !seen.add(k)) continue
                if (out.isNotEmpty()) out.append("; ")
                out.append(kv.trim())
            }
        }
        val hitDomains = hosts.count { h ->
            runCatching { CookieManager.getInstance().getCookie(h) }.getOrNull()?.isNotEmpty() == true
        }
        appendDiag("cookie 域：尝试 ${hosts.size} 个，命中 ${hitDomains} 个，总长=${out.length}")
        return out.toString()
    }

    private var lastValidatedCookie: String = ""
    private var validating = false
    private var validationToken = 0
    private var cookieValidationDone = false

    /** 自动探测已校验失败的捕获体指纹；同串不重试，手动确认不受限。 */
    private val autoTriedFingerprints = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun captureFingerprint(s: String): String = runCatching {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .take(8).joinToString("") { "%02x".format(it) }
    }.getOrDefault(s.length.toString())

    private fun cookieUsable(cookie: String, what: String, onValid: (Boolean) -> Unit) {
        val validator = cookieValidator
        if (validator == null || cookieValidationDone) {
            onValid(true)
            return
        }
        if (cookie == lastValidatedCookie) {
            onValid(true)
            return
        }
        val fp = captureFingerprint(cookie)
        if (what == "自动探测" && autoTriedFingerprints.contains(fp)) return
        if (validating) return
        validating = true
        val token = ++validationToken
        lastValidatedCookie = cookie
        statusView.visibility = View.VISIBLE
        statusView.text = "正在确认登录状态…"
        statusView.setTextColor(getColor(R.color.text_secondary))
        appendDiag("开始校验凭据 · $what，长度=${cookie.length}")
        try {
            Thread {
                val ok = runCatching { validator(cookie) }.getOrDefault(false)
                runOnUiThread {
                    if (token != validationToken || isFinishing || isDestroyed || delivered) return@runOnUiThread
                    validating = false
                    if (ok) {
                        cookieValidationDone = true
                    } else {
                        lastValidatedCookie = ""
                        if (what == "自动探测") {
                            if (autoTriedFingerprints.size > 64) autoTriedFingerprints.clear()
                            autoTriedFingerprints.add(fp)
                        }
                        statusView.text = "登录还没完成，请继续完成页面上的步骤"
                    }
                    appendDiag("校验凭据 · $what→ ${if (ok) "可用" else "还不可用，继续等待"}")
                    onValid(ok)
                }
            }.apply { isDaemon = true }.start()
        } catch (t: Throwable) {
            validating = false
            lastValidatedCookie = ""
        }
    }

    private fun finishWithCaptured(body: String) {
        if (delivered) return
        delivered = true
        val withCookie = if (captureCookieDomain.isNotEmpty()) {
            val ck = runCatching { collectCookie(captureCookieDomain) }.getOrNull().orEmpty()
            if (ck.isEmpty()) body else body + "\n---COOKIE---\n" + ck
        } else body
        setResult(RESULT_OK, Intent().putExtra(EXTRA_CALLBACK_URL, withCookie))
        deliverCaptured(withCookie)
        finish()
    }

    private enum class EvidenceOutcome { DELIVERED, CHECKING, NO_COOKIE, UNCHANGED }

    private fun tryCookieEvidence(reason: String): EvidenceOutcome {
        if (cookieEvidenceHost.isEmpty() || delivered || cookieEvidenceSent) {
            return EvidenceOutcome.UNCHANGED
        }
        if (cookieEvidenceChecking) return EvidenceOutcome.CHECKING
        if (cookieEvidenceAttempts >= COOKIE_EVIDENCE_MAX_TRIES) return EvidenceOutcome.UNCHANGED
        // 换票配额只在真的发起一次换票时消耗，空值/未超基线不扣
        val cookie = bestCookie(cookieEvidenceHost)
        if (cookie.isBlank()) {
            appendDiag("COOKIE 兜底($reason)：该域还没有 Cookie，暂不交付")
            return EvidenceOutcome.NO_COOKIE
        }
        if (cookieEvidenceBaseline >= 0 && cookie.length <= cookieEvidenceBaseline) {
            appendDiag(
                "COOKIE 兜底($reason)：长度 ${cookie.length} 未超过基线 " +
                    "$cookieEvidenceBaseline，说明还没登录")
            return EvidenceOutcome.UNCHANGED
        }
        val validator = evidenceValidator
        val validatorUa = evidenceValidatorUa
        if (validator == null && validatorUa == null) {
            cookieEvidenceAttempts++
            deliverCookieEvidence(cookie, reason)
            return EvidenceOutcome.DELIVERED
        }
        // 真正发起换票才扣配额；同一串 Cookie 不重复换票，实质变化才再试
        val manual = reason == "手动确认"
        if (!manual && cookie == cookieEvidenceLastTried) {
            appendDiag("COOKIE 兜底($reason)：这串 Cookie 已换票失败过，等它实质变化")
            return EvidenceOutcome.UNCHANGED
        }
        if (!manual) cookieEvidenceLastTried = cookie
        cookieEvidenceAttempts++
        val ua = runCatching { web.settings.userAgentString.orEmpty() }.getOrDefault("")
        cookieEvidenceChecking = true
        Thread {
            val ok = runCatching {
                validatorUa?.invoke(cookie, ua) ?: validator?.invoke(cookie) ?: false
            }.getOrDefault(false)
            runOnUiThread {
                cookieEvidenceChecking = false
                if (delivered) return@runOnUiThread
                if (ok) {
                    deliverCookieEvidence(cookie, reason)
                } else {
                    appendDiag("COOKIE 兜底($reason)：换票校验未通过，页面保持打开")
                    statusView.visibility = View.VISIBLE
                    statusView.text = getString(R.string.weblogin_evidence_pending)
                    statusView.setTextColor(getColor(R.color.warn))
                }
            }
        }.apply { isDaemon = true }.start()
        return EvidenceOutcome.CHECKING
    }

    private fun deliverCookieEvidence(cookie: String, reason: String) {
        if (delivered || cookieEvidenceSent) return
        cookieEvidenceSent = true
        appendDiag("COOKIE 兜底($reason)：交付网页登录态，Cookie 长度=${cookie.length}")
        val payload = COOKIE_EVIDENCE_PREFIX + cookie
        delivered = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_CALLBACK_URL, payload))
        deliver(payload)
        statusView.visibility = View.VISIBLE
        statusView.text = "正在用网页登录状态完成登录…"
        statusView.setTextColor(getColor(R.color.text_secondary))
        finish()
    }

    private enum class CallbackKind { NONE, LOOPBACK, SSO_HOP }

    /**
     * 这条中转 URL 里**是否带着凭据**（见 [EXTRA_SSO_TICKET_KEYS]）。
     *
     * 纯判定，不改任何状态：中转可能被拦截多次（跳转 + 主文档加载 + 请求嗅探），
     * 每次都要能得出同样结论。
     */
    private fun ssoHopHasTicket(url: String): Boolean {
        if (ssoTicketKeys.isEmpty()) return false
        if (url.isEmpty()) return false
        val uri = runCatching { url.toUri() }.getOrNull() ?: return false
        if (ssoHopHost.isEmpty()) return false
        if (!uri.host.equals(ssoHopHost, ignoreCase = true)) return false
        if (uri.encodedPath != "/sso-callback") return false
        return ssoTicketKeys.any { key ->
            runCatching { uri.getQueryParameter(key).orEmpty() }.getOrDefault("").isNotEmpty()
        }
    }

    private fun classifyCallback(url: String): CallbackKind {
        if (url.isEmpty()) return CallbackKind.NONE
        val uri = runCatching { url.toUri() }.getOrNull()
            ?: return CallbackKind.NONE
        if (callbackPrefix.isNotEmpty() && url.startsWith(callbackPrefix)) {
            return CallbackKind.LOOPBACK
        }
        if (ssoHopHost.isNotEmpty() &&
            uri.host.equals(ssoHopHost, ignoreCase = true) &&
            uri.encodedPath == "/sso-callback" &&
            (!uri.getQueryParameter("code").orEmpty().isEmpty() || ssoHopHasTicket(url))) {
            return CallbackKind.SSO_HOP
        }
        return CallbackKind.NONE
    }

    private fun isWebScheme(url: String): Boolean {
        val low = url.lowercase()
        return low.startsWith("http://") || low.startsWith("https://") ||
            low.startsWith("about:") || low.startsWith("javascript:") ||
            low.startsWith("data:") || low.startsWith("blob:")
    }

    private fun openExternalScheme(url: String) {
        runCatching {
            startActivity(android.content.Intent(
                android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        }.onFailure {
            appendDiag("外部 scheme 无法唤起：" + (it.javaClass.simpleName))
        }
    }

    private fun intercept(url: String): Boolean {
        if (url.isEmpty()) return false

        // 自定义协议回调（如 Loomy 的 loomy-desktop://auth/callback?code=…）：
        // 桌面端协议在本机没有注册者，交给系统只会失败，直接拦下当回调交付。
        if (url.startsWith(CUSTOM_SCHEME_PREFIX) && url.contains("code=") && !delivered) {
            appendDiag("自定义协议回调拦下：${url.take(120)}")
            delivered = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_CALLBACK_URL, url))
            deliver(url)
            // 必须收页：换票在后台跑，结果显示在授权面板里。留着这一页会盖住
            // 面板，用户只看到「正在完成登录」却不知道成没成。
            statusView.visibility = View.VISIBLE
            statusView.text = "已拿到登录凭据，正在完成登录…"
            statusView.setTextColor(getColor(R.color.text_secondary))
            finish()
            return true
        }

        if (urlCredKeys.isNotEmpty()) {
            val hit = urlCredKeys.any { url.contains("$it=") }
            if (hit && !delivered) {
                appendDiag("URL 凭据命中：${url.take(120)}")
                finishWithCaptured(url)
                return true
            }
        }

        if (classifyCallback(url) == CallbackKind.SSO_HOP) {
            // SSO 中转页两种形态：
            // ① 只带 code：给上游服务端消费的一次性票据，必须放行让中转脚本跳回授权页
            // ② 带 refreshToken / data / userJwt：票已到中转，拦下交给调用方解析
            if (ssoHopHasTicket(url)) {
                val keysHit = ssoTicketKeys.filter { k ->
                    runCatching {
                        url.toUri().getQueryParameter(k).orEmpty()
                    }.getOrDefault("").isNotEmpty()
                }
                appendDiag("CB 上游中转**带票** · 拦下交付键=${keysHit.joinToString(",")} " +
                    "url=${url.take(150)}")
                if (!delivered) {
                    delivered = true
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_CALLBACK_URL, url))
                    deliver(url)
                    statusView.visibility = View.VISIBLE
                    statusView.text = "已拿到登录凭据，正在完成登录…"
                    statusView.setTextColor(getColor(R.color.text_secondary))
                    finish()
                }
                return true
            }
            val hopCodeLen = runCatching {
                url.toUri().getQueryParameter("code").orEmpty().length
            }.getOrDefault(0)
            appendDiag(
                "CB 上游中转 · 放行code 长度=$hopCodeLen" +
                    "该 code 不可换票，需 Cookie 兜底 · " + url.take(150))
            statusView.visibility = View.VISIBLE
            statusView.text = "正在完成上游跳转…"
            statusView.setTextColor(getColor(R.color.text_secondary))
            return false
        }
        if (callbackPrefix.isEmpty()) return false
        if (!url.startsWith(callbackPrefix)) return false
        appendDiag("CB 命中 loopback 回调")

        val cbUri = runCatching { url.toUri() }.getOrNull()
        if (cbUri != null && !callbackBindingOk(cbUri)) {
            appendDiag("CB 拒绝：回调没有本次登录会话的令牌")
            statusView.visibility = View.VISIBLE
            statusView.text = "登录会话已过期，请关闭后重新发起登录"
            statusView.setTextColor(getColor(R.color.bad))
            return true
        }
        if (!delivered) {
            delivered = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_CALLBACK_URL, url))
            deliver(url)
            if (keepOpenOnCallback) {
                com.ribbon.gateway.core.RLog.i(
                    "WebLogin", "登录回调放行给云端: " + redactSecrets(url))
                showCallbackDone()
                return false
            }
            finish()
        }
        return true
    }

    private fun showCallbackDone() {
        runCatching {
            statusView.visibility = View.VISIBLE
            statusView.text = "授权成功，正在完成登录…"
            statusView.setTextColor(getColor(R.color.text_secondary))
        }
        web.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            statusView.visibility = View.VISIBLE
            statusView.text = getString(R.string.weblogin_auth_done_not_finished)
            statusView.setTextColor(getColor(R.color.warn))
        }, 60_000)
    }

    /**
     * 触发上游页面自己的「打开客户端」跳转，让它再发一次 `loomy-desktop://` 回调。
     *
     * 页面授权完成后本来会自动跳，但自动跳转有时赶在 WebView 就绪前、或被页面自己
     * 的超时判定吞掉。这里按页面实际渲染出的按钮点一次，跳转会被 [intercept] 拦下
     * 当回调交付。找不到按钮时提示用户回页面点「打开 Loomy」。
     */
    private fun triggerDesktopCallback() {
        val js = """
(function(){
  var els = document.querySelectorAll('button,a,div[role="button"]');
  var hit = null;
  for (var i = 0; i < els.length; i++) {
    var t = (els[i].textContent || '').trim();
    if (t === '打开 Loomy' || t.indexOf('打开') === 0 || t.indexOf('打开客户端') === 0) {
      hit = els[i]; break;
    }
  }
  if (hit) { hit.click(); return 'clicked'; }
  // 按钮还没渲染（页面仍在轮询状态）：退而求其次，找页面里现成的回调地址
  var m = document.body.innerHTML.match(/loomy-desktop:\/\/auth\/callback\?[^"'\s<>]+/);
  if (m) { return 'url:' + m[0]; }
  return 'none';
})();
""".trimIndent()
        runCatching {
            web.evaluateJavascript(js, android.webkit.ValueCallback { r ->
                val v = r?.trim()?.trim('"').orEmpty()
                appendDiag("触发页内回调跳转：$v")
                when {
                    v.startsWith("url:") -> {
                        val url = v.removePrefix("url:")
                        if (!intercept(url)) {
                            statusView.text = "已从网页取到登录凭据，正在完成登录…"
                        }
                    }
                    v == "clicked" -> {
                        statusView.text = "已触发跳转，正在取回登录凭据…"
                        // 页面跳转是异步的：兜底再扫一次地址，WebView 没拦到也不至于卡死
                        web.postDelayed({
                            if (isFinishing || isDestroyed || delivered) return@postDelayed
                            statusView.text = "还没取到登录凭据，请回到网页点「打开 Loomy」"
                            statusView.setTextColor(getColor(R.color.warn))
                        }, 4_000)
                    }
                    else -> {
                        statusView.text = "网页上还没出现「打开 Loomy」，请完成网页登录后再点一次"
                        statusView.setTextColor(getColor(R.color.warn))
                    }
                }
            })
        }.onFailure {
            statusView.text = "无法操作网页，请回到网页手动点「打开 Loomy」"
            statusView.setTextColor(getColor(R.color.warn))
        }
    }

    private fun cancelAndFinish() {
        if (!delivered) {
            delivered = true
            setResult(RESULT_CANCELED)
            deliver(null)
            deliverCaptured(null)
        }
        finish()
    }

    private fun showError(message: String) {
        errorPage = true
        statusView.visibility = View.VISIBLE
        statusView.text = getString(R.string.weblogin_load_failed, message)
        statusView.setTextColor(getColor(R.color.bad))
        web.loadDataWithBaseURL(null, errorHtml(message), "text/html", "utf-8", null)
    }

    private fun watchBlankPage() {
        web.postDelayed({
            if (isFinishing || errorPage) return@postDelayed
            web.evaluateJavascript(
                "(function(){" +
                        "var b=document.body;" +
                        "if(!b) return '0';" +
                        "var t=(b.innerText||'').trim();" +
                        "return String(t.length);" +
                        "})()"
            ) { raw ->
                val len = raw?.trim()?.trim('"')?.toIntOrNull()
                appendDiag(
                    "BLANK len=${len ?: -1} url=${web.url.orEmpty().take(160)} " +
                        "realUa=$realUa retried=$uaRetried")
                web.evaluateJavascript(
                    "(function(){" +
                            "var d=document.documentElement;" +
                            "var h=d?d.innerHTML:'';" +
                            "var t=document.body?(document.body.innerText||''):'';" +
                            "var waf=(h.indexOf('acw_sc__v2')>=0);" +
                            "var bad=(t.indexOf('网络错误')>=0||t.indexOf('请刷新页面')>=0);" +
                            "return (waf?'W':(bad?'B':'-'));})()"
                ) { raw ->
                    val flag = raw?.trim()?.trim('"').orEmpty()
                    when {
                        flag == "W" -> {
                            appendDiag("检测到 WAF 挑战脚本，等待页面自行完成校验 · 不重载" +
                                " url=${web.url.orEmpty().take(120)}")
                            showDiagOverlay()
                            if (wafWaits == 0) {
                                wafWaits++
                                web.postDelayed({
                                    if (isFinishing) return@postDelayed
                                    web.evaluateJavascript(
                                        "(function(){var h=document.documentElement?" +
                                            "document.documentElement.innerHTML:'';" +
                                            "return h.indexOf('gfkadpd')>=0?'1':'0';})()"
                                    ) { still ->
                                        appendDiag(if (still?.contains("1") == true)
                                            "WAF 挑战 12 秒仍未通过，等用户处理"
                                        else "WAF 挑战已通过或页面已跳转")
                                    }
                                }, 12_000)
                            }
                        }
                        flag == "B" -> {
                            appendDiag("页面处于渲染失败态，等用户手动刷新" +
                                " url=${web.url.orEmpty().take(120)}")
                        }
                    }
                }
                if (len != null && len <= 3 && statusView.visibility != View.VISIBLE) {
                    statusView.visibility = View.VISIBLE
                    statusView.text = getString(R.string.weblogin_blank_page)
                    statusView.setTextColor(getColor(R.color.warn))
                    statusView.setOnClickListener { hardReload() }
                }
            }
        }, 3000)
    }

    private fun showDiagOverlay() {
        if (isFinishing || errorPage) return
        runCatching {
            val lines = synchronized(diag) {
                diag.toString().trimEnd().lines().takeLast(12)
            }
            if (lines.isEmpty()) return
            val summary = lines.joinToString("\n")
            statusView.visibility = View.VISIBLE
            statusView.setTextColor(getColor(R.color.warn))
            statusView.text = summary.ifEmpty { "页面渲染失败态" }
        }
    }

    private fun showDiagDialog() {
        if (isFinishing) return
        runCatching {
            val lines = synchronized(diag) {
                diag.toString().trimEnd().lines().takeLast(200)
            }
            val body = lines.joinToString("\n").ifEmpty { "暂无诊断输出" }
            buildDiagDialog(this, "登录诊断 · 最近 200 行", body, "复制", body) { text ->
                runCatching {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as? android.content.ClipboardManager
                    cm?.setPrimaryClip(
                        android.content.ClipData.newPlainText("weblogin-diag", text))
                }.onFailure {
                    appendDiag("复制诊断失败：${it.javaClass.simpleName} ${it.message}")
                }
                statusView.visibility = View.VISIBLE
                statusView.text = "诊断已复制，粘贴到聊天里发我"
                statusView.setTextColor(getColor(R.color.warn))
            }
        }.onFailure {
            appendDiag("诊断浮层打开失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    private fun retry() {
        if (!errorPage) return
        errorPage = false
        statusView.text = LOADING_HINT
        statusView.setTextColor(getColor(R.color.text_secondary))
        if (startUrl.isNotBlank()) web.loadUrl(startUrl) else showError("缺少授权地址 · url")
    }

    private fun errorHtml(message: String): String {
        val bg = hex(getColor(R.color.bg))
        val fg = hex(getColor(R.color.text_secondary))
        val strong = hex(getColor(R.color.text_primary))
        val safe = message
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"></head>" +
                "<body style=\"margin:0;height:100vh;display:flex;align-items:center;" +
                "justify-content:center;background:$bg;color:$fg;font-family:sans-serif;" +
                "text-align:center;padding:24px\"><div>" +
                "<div style=\"font-size:15px;color:$strong\">授权页加载失败</div>" +
                "<div style=\"font-size:11px;margin-top:8px;line-height:1.6\">$safe</div>" +
                "</div></body></html>"
    }

    private fun hex(color: Int): String =
        "#" + Integer.toHexString(color and 0xFFFFFF).padStart(6, '0')

    private fun applyWindowInsets() {
        val root = findViewById<View>(android.R.id.content)
        val baseTop = root.paddingTop
        val baseBottom = root.paddingBottom
        root.setOnApplyWindowInsetsListener { v, insets ->
            val top: Int
            val bottom: Int
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                            android.view.WindowInsets.Type.displayCutout())
                top = bars.top; bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            v.setPadding(v.paddingLeft, baseTop + top, v.paddingRight, baseBottom + bottom)
            insets
        }
        root.requestApplyInsets()
    }

    private fun handleBack() {
        if (this::web.isInitialized && web.canGoBack()) web.goBack() else cancelAndFinish()
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
            android.os.Build.VERSION.SDK_INT < 33) {
            handleBack()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        stopCallbackServer()
        val wasCurrent = current === this
        if (wasCurrent) current = null
        if (this::web.isInitialized) {
            web.stopLoading()
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        if (isFinishing && !delivered) {
            delivered = true
            deliver(null)
            deliverCaptured(null)
        }
        // 本页仍是当前授权页时复位单飞锁（deliver 已复位时这里是幂等的）；
        // 已被新授权页顶替时不动锁，避免释放别人的会话。
        if (wasCurrent) {
            synchronized(resultClaimed) {
                pendingResult = null
                resultClaimed.set(false)
                clearEvidenceValidators()
            }
        }
        super.onDestroy()
    }
}
