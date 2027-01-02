package com.ribbon.gateway.ui

import kotlinx.coroutines.launch
import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelRegistry
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account

/**
 * 渠道登录弹窗。按 [Channel.loginKind] 选面板，成功后写入账号池。
 */
@Composable
fun StLoginDialog(
    channel: Channel,
    onDismiss: () -> Unit,
    onDone: () -> Unit,
) {
    when (channel.loginKind) {
        Channel.LoginKind.BROWSER -> {
            val context = LocalContext.current
            // 渠道换票要发网络，回调必须在协程里处理
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val browserUrl = loginUrlOf(channel)
            // 换票失败原因写回面板（errorText），不只弹 toast：toast 消失后用户不知道为什么没登上
            var exchangeError by remember(channel.id) { mutableStateOf("") }
            if (browserUrl.isEmpty()) {
                LaunchedEffect(Unit) {
                    android.widget.Toast.makeText(
                        context,
                        ChannelRegistry.labelOf(channel.id) + " 还没有配置网页登录地址",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onDismiss()
                }
            } else BrowserLoginPanel(
                channel = channel,
                url = browserUrl,
                useOAuthCallback = false,
                cookieValidator = oauthCookieValidator(channel),
                errorText = exchangeError,
                onResult = { result ->
                    if (result != null) {
                        scope.launch {
                            val account = resolveBrowserLogin(channel, result, channel.displayName)
                            if (account != null) {
                                val saved = saveAccount(context, account)
                                if (saved == null) {
                                    // 保存失败不能当登录成功关窗：账号没进池，用户以为登上了
                                    exchangeError = "登录信息保存失败，请重试"
                                    return@launch
                                }
                                loginSuccessToast(context, channel)
                                onDone()
                            } else {
                                exchangeError = "登录失败：未拿到登录信息，请重试"
                                RLog.w("Login", "${channel.id} 网页登录态换不到凭据")
                            }
                        }
                    }
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.SMS -> {
            // LocalContext 必须在 Composable 作用域取，闭包里取会编译失败
            val context = LocalContext.current
            val smsProto = channel as? com.ribbon.gateway.channel.auth.SmsProtocol
            SmsLoginPanel(
                channel = channel,
                // 面板内部用协程执行，这里只传 suspend lambda
                onSendCode = { phone -> runCatching { sendSmsCode(channel, phone) } },
                onSubmit = { phone, code ->
                    runCatching { submitSmsLogin(channel, phone, code) }
                },
                onResult = { account ->
                    val saved = saveAccount(context, account) != null
                    if (saved) {
                        loginSuccessToast(context, channel)
                        onDone()
                    }
                    saved
                },
                requiresCaptcha = smsProto?.requiresCaptcha == true,
                onCaptcha = { param -> smsProto?.setCaptchaParam(param) },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.DEVICE_CODE -> {
            val context = LocalContext.current
            DeviceCodeLoginPanel(
                channel = channel,
                onStart = {
                    runCatching {
                        val proto = channel as? com.ribbon.gateway.channel.auth.DeviceCodeProtocol
                            ?: (channel as? com.ribbon.gateway.channel.impl.MiniMaxChannel)?.deviceLogin
                            ?: error("${ChannelRegistry.labelOf(channel.id)} 暂不支持设备码登录")
                        proto.start()
                    }
                },
                onResult = { account ->
                    val saved = saveAccount(context, account) != null
                    if (saved) {
                        loginSuccessToast(context, channel)
                        onDone()
                    }
                    saved
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.NONE -> {
            // 无登录方式的渠道：进副作用关窗，不在 composition 里直调。
            LaunchedEffect(Unit) { onDismiss() }
        }

        Channel.LoginKind.COOKIE -> {
            val context = LocalContext.current
            val scope = androidx.compose.runtime.rememberCoroutineScope()
            val url = loginUrlOf(channel)
            // 换票失败原因写回面板（errorText），不只弹 toast
            var exchangeError by remember(channel.id) { mutableStateOf("") }
            // 网页登录：弹内置浏览器，用户在页面里完成登录
            if (url.isEmpty()) {
                LaunchedEffect(Unit) {
                    android.widget.Toast.makeText(
                        context,
                        ChannelRegistry.labelOf(channel.id) + " 还没有配置网页登录地址",
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    onDismiss()
                }
            } else BrowserLoginPanel(
                channel = channel,
                url = url,
                useOAuthCallback = false,
                cookieValidator = oauthCookieValidator(channel),
                errorText = exchangeError,
                onResult = { result ->
                    if (result != null) {
                        scope.launch {
                            val account = resolveBrowserLogin(channel, result, channel.displayName)
                            if (account != null) {
                                // 保存失败不能当登录成功关窗：账号没进池，用户以为登上了
                                if (saveAccount(context, account) == null) {
                                    exchangeError = "登录信息保存失败，请重试"
                                    return@launch
                                }
                                loginSuccessToast(context, channel)
                                onDone()
                            } else {
                                exchangeError = "登录失败：未拿到登录信息，请重试"
                                RLog.w("Login", "${channel.id} 网页登录态换不到凭据")
                            }
                        }
                    }
                },
                onDismiss = onDismiss,
            )
        }

        Channel.LoginKind.OAUTH -> {
            val context = LocalContext.current
            // 换票挂进程级作用域：关窗不掐断换票，UI 只观察结果。
            val appScope = (context.applicationContext as com.ribbon.gateway.RibbonApp).appScope
            val proto = channel as? com.ribbon.gateway.channel.auth.OAuthProtocol
            var start by remember(channel.id) {
                androidx.compose.runtime.mutableStateOf<
                    com.ribbon.gateway.channel.auth.OAuthStart?>(null)
            }
            var startError by remember(channel.id) { mutableStateOf("") }
            var finishError by remember(channel.id) { mutableStateOf("") }
            var busy by remember(channel.id) { mutableStateOf(false) }
            // 进行中的换票任务，「取消」时终止它
            var finishJob by remember(channel.id) {
                mutableStateOf<kotlinx.coroutines.Job?>(null)
            }

            /** 换票。payload 为空表示 poll 型，由渠道自己轮询。失败原因显示在面板里。 */
            fun finish(payload: String?) {
                val p = proto ?: return
                if (busy) return
                busy = true
                finishError = ""
                finishJob = appScope.launch {
                    val result = runCatching { p.complete(payload) }
                    if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
                        return@launch
                    }
                    busy = false
                    val account = result.getOrNull()
                    if (account != null) {
                        // 保存失败不能当登录成功关窗：面板显示原因，用户可重试
                        if (saveAccount(context, account) == null) {
                            finishError = "登录信息保存失败，请重试"
                            return@launch
                        }
                        loginSuccessToast(context, channel)
                        onDone()
                    } else {
                        val err = result.exceptionOrNull()
                        finishError = err?.message?.takeIf { it.isNotBlank() }
                            ?: "登录失败：未拿到登录信息，请重试"
                    }
                }
            }

            LaunchedEffect(channel.id) {
                if (proto == null) {
                    startError = ChannelRegistry.labelOf(channel.id) + " 未实现授权登录协议"
                    return@LaunchedEffect
                }
                // start 可能发网络（BuddyLogin.fetchState 是阻塞调用），切 IO 防主线程网络异常
                // 用户关窗取消协程时 proto.start 抛 CancellationException：必须继续抛，
                // 不能被 runCatching 转成 startError 去弹「登录失败」Toast
                val result = runCatching {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        proto.start()
                    }
                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                start = result.getOrNull()
                if (start == null) {
                    startError = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                        ?: "启动授权失败，请重试"
                }
            }

            val s = start
            when {
                startError.isNotEmpty() -> {
                    // 启动失败：Toast 具体原因后关窗，用户可重新点登录
                    LaunchedEffect(startError) {
                        android.widget.Toast.makeText(
                            context,
                            ChannelRegistry.labelOf(channel.id) + " 登录失败：" + startError,
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        onDismiss()
                    }
                }
                s == null -> BusyLoginPanel(
                    title = "登录 " + loginTitleOf(channel),
                    status = "正在准备授权",
                    onDismiss = onDismiss,
                )
                else -> BrowserLoginPanel(
                    channel = channel,
                    url = s.authUrl,
                    // 回调型（waitForCallback=true，含双协议 Trae）走 loopback 完整链路；
                    // 双协议里 waitForCallback=false 的（Dumate/QwenOffice）走 cookie 捕获换票；
                    // 其余 poll 型（无 CookieLoginChannel）走系统浏览器 + 面板内换票按钮。
                    useOAuthCallback = s.waitForCallback ||
                        com.ribbon.gateway.channel.auth.CookieLoginChannel.of(channel) == null,
                    callbackPrefix = s.callbackPrefix,
                    // cookie 捕获先经渠道真实换票校验，访客态不交付
                    cookieValidator = oauthCookieValidator(channel),
                    busy = busy,
                    errorText = finishError,
                    expectState = s.expectState,
                    // poll 型：面板给「完成登录」按钮，换票只在点它时触发
                    pollOnly = !s.waitForCallback &&
                        com.ribbon.gateway.channel.auth.CookieLoginChannel.of(channel) == null,
                    onResult = { result -> finish(result) },
                    onDismiss = {
                        // busy 时「取消」＝放弃登录：终止换票任务并关窗。
                        if (busy) {
                            finishJob?.cancel()
                        }
                        onDismiss()
                    },
                )
            }
        }
    }
}

/** 弹窗标题：产品名 + 区服，同产品两区服靠它区分。 */
private fun loginTitleOf(channel: Channel): String =
    com.ribbon.gateway.channel.ChannelRegistry.labelOf(channel.id)

/**
 * OAUTH cookie 捕获的换票校验器。只许后台线程调用（内部 runBlocking）。
 *
 * 实现了 CookieLoginChannel 的渠道用 loginFromCookie 真换票，换不到账号不交付；
 * 其余 poll 型渠道（complete 内部轮询）不做 cookie 校验，返回 null。
 * 校验成功的账号进 [validatedAccount] 缓存，交付时复用，真换票渠道只打一次上游。
 */
private fun oauthCookieValidator(channel: Channel): ((String) -> Boolean)? {
    val impl = com.ribbon.gateway.channel.auth.CookieLoginChannel.of(channel) ?: return null
    return { raw ->
        val acc = kotlinx.coroutines.runBlocking {
            runCatching { impl.loginFromCookie(raw, channel.displayName) }.getOrNull()
        }
        if (acc != null) {
            validatedChannelId = channel.id
            validatedPayload = raw
            validatedAccount = acc
        }
        acc != null
    }
}

/** cookie 校验成功的账号缓存：key 是渠道 id + 捕获体原文，交付一次后清空。 */
@Volatile private var validatedChannelId = ""
@Volatile private var validatedPayload = ""
@Volatile private var validatedAccount: Account? = null

/** 渠道登录入口 URL。COOKIE/BROWSER 渠道用；指向登录页而不是营销首页。 */
private fun loginUrlOf(channel: Channel): String {
    val domain = when (channel.id) {
        "raccoon" -> "https://xiaohuanxiong.com/login?lang=zh"
        else -> ""
    }
    // vendor 是中文，不能拼域名
    return domain
}

/**
 * 浏览器登录回调的分发器。
 *
 * cookie 形态交给渠道自己换票，渠道没实现的走通用 cookie 解析；
 * 非 cookie 形态不认识，返回 null。
 */
private suspend fun resolveBrowserLogin(
    channel: Channel,
    payload: String,
    nickname: String,
): Account? {
    val cookieMode = com.ribbon.gateway.channel.auth.CookieCredential
        .looksLikeCookiePayload(payload) ||
        payload.contains("---STORAGE---") ||
        payload.contains("---REQUESTS---")
    if (!cookieMode) {
        RLog.w("Login", "${channel.id} 凭据形态不认识")
        return null
    }

    val impl = com.ribbon.gateway.channel.auth.CookieLoginChannel.of(channel)
    if (impl != null) {
        // 校验阶段已换到票的渠道直接复用缓存，不再重复换票
        if (validatedChannelId == channel.id && validatedPayload == payload) {
            val cached = validatedAccount
            validatedAccount = null
            validatedPayload = ""
            validatedChannelId = ""
            if (cached != null) return cached
        }
        // 渠道已实现自己的换票，拿不到凭据即换票失败。
        return impl.loginFromCookie(payload, nickname)
    }
    return com.ribbon.gateway.channel.auth.CookieCredential
        .accountFrom(channel, payload)
}

/** 写入账号池；返回 null 表示没写进去（拿不到 Application），调用方不能当登录成功关窗。 */
private fun saveAccount(context: android.content.Context, account: Account): Account? {
    val app = context.applicationContext as? com.ribbon.gateway.RibbonApp
    if (app == null) {
        RLog.e("Login", "无法获取 RibbonApp，账号未保存")
        return null
    }
    // 同 uid 重新登录：凭据以本次登录为准（refresh_token 为空就清空，不沿用作废的旧票），
    // 额度/签到/模型/优先级/冷却/extra 保留池内最新值；合并后用池内对象挂续期
    // （用登录产出的裸对象挂，expiresAtMs 可能是 0 → 永不自动续期）。
    val store = com.ribbon.gateway.store.AccountStore.get(context)
    val merged = store.saveRelogin(account.provider, account.uid, account)
    runCatching { store.armAutoRenew(merged) }
        .onFailure { RLog.w("Login", "挂载自动续期失败：" + (it.message ?: "")) }
    RLog.i("Login", "${account.provider} 账号已保存：${account.uid}")
    return account
}

/** 登录成功提示：用 WbToastBridge 走应用内吐司，没有宿主时退回系统 Toast。 */
private fun loginSuccessToast(context: android.content.Context, channel: Channel) {
    val msg = ChannelRegistry.labelOf(channel.id) + " 已登录"
    if (!com.ribbon.gateway.ui.core.WbToastBridge.tryShow(msg)) {
        com.ribbon.gateway.ui.core.WbToastBridge.showSystemToast(
            context, msg, android.widget.Toast.LENGTH_SHORT,
        )
    }
}

/**
 * 取渠道的短信登录实现。
 *
 * 渠道实现了 [com.ribbon.gateway.channel.auth.SmsProtocol] 才支持短信登录。
 * 没实现的给出明确提示，不静默失败。
 */
private fun smsProtocolOf(channel: Channel): com.ribbon.gateway.channel.auth.SmsProtocol? =
    channel as? com.ribbon.gateway.channel.auth.SmsProtocol

/**
 * 发送短信验证码。
 *
 * suspend 而非 runBlocking —— 网络请求必须在协程里跑，
 * 否则会阻塞 UI 线程导致界面卡死。
 */
private suspend fun sendSmsCode(channel: Channel, phone: String) {
    val proto = smsProtocolOf(channel)
        ?: error("${ChannelRegistry.labelOf(channel.id)} 暂不支持短信登录，请改用浏览器登录")
    proto.sendCode(phone)
}

/** 提交短信验证码登录，返回凭据。 */
private suspend fun submitSmsLogin(
    channel: Channel,
    phone: String,
    code: String,
): com.ribbon.gateway.store.Account {
    val proto = smsProtocolOf(channel)
        ?: error("${ChannelRegistry.labelOf(channel.id)} 暂不支持短信登录")
    return proto.submit(phone, code)
}

