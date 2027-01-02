package com.ribbon.gateway.ui

import kotlinx.coroutines.launch
import android.app.Activity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.ui.screen.channels.ChTextButton

/**
 * 从 URL 取 host。
 */
private fun hostOf(url: String): String = runCatching {
    java.net.URI(url).host.orEmpty()
}.getOrDefault("")

/**
 * 三种登录面板。
 *
 * 1. **浏览器登录** —— 弹内置浏览器（WebLoginActivity），用户扫码或点授权
 * 2. **手机号短信登录** —— 用户输手机号 → 收验证码 → 提交
 * 3. **设备码登录** —— 显示一个码，用户在别处输入，轮询拿凭据
 *
 * 不提供「粘贴凭证」—— 粘贴的凭据来源不明、无法验证有效性，
 * 而且格式各渠道不同，界面上做一堆粘贴框比直接登录更乱。
 */

/** 弹窗标题：产品名 + 区服，同产品两区服靠它区分。 */
private fun loginTitleOf(channel: Channel): String =
    com.ribbon.gateway.channel.ChannelRegistry.labelOf(channel.id)

/**
 * 浏览器登录面板。
 *
 * 调 [WebLoginActivity.start] 打开内置浏览器，用户完成授权后回调。
 */
@Composable
fun BrowserLoginPanel(
    channel: Channel,
    url: String,
    onResult: (String?) -> Unit,
    onDismiss: () -> Unit,
    /** true 从回调 URL 取 code，false 从 WebView 取 cookie。 */
    useOAuthCallback: Boolean = false,
    /** 回调前缀。OAuth loopback 用渠道自己的地址，其余用 ribbon://login。 */
    callbackPrefix: String = "ribbon://login",
    /** cookie 捕获的换票校验；返回 false 表示还没登录成功，页面保持打开。 */
    cookieValidator: ((String) -> Boolean)? = null,
    /** 换票进行中（complete 轮询期间为 true），期间「关闭」变为「取消」，点击放弃登录。 */
    busy: Boolean = false,
    /** 换票失败原因，显示在面板里供重试。 */
    errorText: String = "",
    /** 授权 URL 的 state，WebView 回调归属校验用。 */
    expectState: String = "",
    /** true = poll 型：只开网页，禁止 hook/自动点击/头捕获，关页由渠道自己轮询换票。 */
    pollOnly: Boolean = false,
) {
    var status by remember {
        mutableStateOf(
            when {
                pollOnly -> "点「打开浏览器」，在系统浏览器里登录并授权，再回来点「完成登录」"
                else -> "点下方按钮打开登录页"
            }
        )
    }
    // 清登录态会清空内置浏览器所有站点的 Cookie，第一次点只提示，第二次才执行
    var clearArmed by remember { mutableStateOf(false) }
    val context = LocalContext.current

    com.ribbon.gateway.ui.core.components.WbDialog(
        title = "登录 ${loginTitleOf(channel)}",
        onDismiss = onDismiss,
        cancelText = if (busy) "取消" else "关闭",
        confirmText = if (pollOnly) "完成登录" else null,
        onConfirm = if (pollOnly) ({ onResult(null) }) else null,
        confirmBusy = pollOnly && busy,
    ) {
        Text(status, style = MaterialTheme.typography.bodyMedium)
        if (errorText.isNotEmpty()) {
            Text(
                errorText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        com.ribbon.gateway.ui.core.components.WbButton(
            text = if (busy) "正在完成登录" else "打开浏览器",
            busy = busy,
            fillWidth = true,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val activity = context as? Activity
                if (activity == null) {
                    status = "无法获取 Activity 上下文"
                    return@WbButton
                }
                status = "正在跳转"
                if (useOAuthCallback && callbackPrefix.isNotEmpty()) {
                    WebLoginActivity.start(
                        host = activity,
                        url = url,
                        title = com.ribbon.gateway.channel.ChannelRegistry.labelOf(channel.id),
                        callbackPrefix = callbackPrefix,
                        expectState = expectState,
                        onResult = { result ->
                            if (result != null) {
                                status = "正在完成登录"
                                onResult(result)
                            } else {
                                status = "未拿到凭据，请重试"
                            }
                        },
                    )
                } else if (useOAuthCallback) {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(url),
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                        status = "已在系统浏览器打开授权页，完成后回到这里点「完成登录」"
                    }.onFailure {
                        status = "没有可用的浏览器：" + (it.message ?: "")
                    }
                } else {
                    WebLoginActivity.startCookieLogin(
                        host = activity,
                        url = url,
                        title = com.ribbon.gateway.channel.ChannelRegistry.labelOf(channel.id),
                        cookieDomain = com.ribbon.gateway.channel.auth.CookieCredential
                            .cookieDomainOf(channel.id).ifEmpty { hostOf(url) },
                        validator = cookieValidator,
                        onCaptured = { result ->
                            if (result != null && result.isNotEmpty()) {
                                status = "正在确认登录状态"
                                onResult(result)
                            } else {
                                status = "未拿到凭据，请确认已登录后重试"
                            }
                        },
                    )
                }
            },
        )
        if (!pollOnly) {
            ChTextButton(
                text = if (clearArmed) "确认清除登录态" else "清除登录态",
                onClick = {
                    if (!clearArmed) {
                        clearArmed = true
                        status = "会清空内置浏览器所有站点的登录态，再点一次确认"
                        return@ChTextButton
                    }
                    clearArmed = false
                    runCatching {
                        val cm = android.webkit.CookieManager.getInstance()
                        cm.removeAllCookies(null)
                        cm.flush()
                    }
                    runCatching { android.webkit.WebStorage.getInstance().deleteAllData() }
                    status = "已清除内置浏览器的登录态，可以重新登录"
                },
            )
        }
    }
}

/**
 * 手机号短信登录面板。
 *
 * 流程：输入手机号 → 点发送 → 输入验证码 → 点登录。
 *
 * 实际的短信发送和验证逻辑由各渠道的 `SmsLogin` 实现提供，
 * 这里只做 UI 编排。渠道没有短信登录能力时不显示这个面板。
 */
@Composable
fun SmsLoginPanel(
    channel: Channel,
    onSendCode: suspend (phone: String) -> Result<Unit>,
    onSubmit: suspend (phone: String, code: String) -> Result<com.ribbon.gateway.store.Account>,
    /** 返回 false = 账号没保存成功，面板留在原地提示重试，不当成功关窗。 */
    onResult: (com.ribbon.gateway.store.Account) -> Boolean,
    onDismiss: () -> Unit,
    /** 渠道是否需要图形验证码。 */
    requiresCaptcha: Boolean = false,
    /** 滑块验证结果写回渠道。 */
    onCaptcha: (String) -> Unit = {},
) {
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var captcha by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("请输入手机号") }
    var statusBad by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var sending by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }

    com.ribbon.gateway.ui.core.components.WbDialog(
        title = "手机号登录 ${loginTitleOf(channel)}",
        onDismiss = onDismiss,
        confirmText = "登录",
        confirmBusy = submitting,
        confirmEnabled = code.isNotEmpty() && !sending,
        onConfirm = {
            if (submitting) return@WbDialog
            submitting = true
            status = "正在登录"
            statusBad = false
            scope.launch {
                onSubmit(phone, code)
                    .onSuccess {
                        status = if (onResult(it)) "登录成功" else "登录信息保存失败，请重试"
                        statusBad = status != "登录成功"
                    }
                    .onFailure { status = it.message ?: "登录失败"; statusBad = true }
                submitting = false
            }
        },
    ) {
        com.ribbon.gateway.ui.screen.settings.StTextField(
            value = phone,
            onValueChange = { phone = it },
            hint = "手机号(11 位)",
            numeric = true,
            autoFocus = true,
        )
        if (requiresCaptcha) {
            com.ribbon.gateway.ui.screen.settings.StTextField(
                value = captcha,
                onValueChange = { captcha = it; onCaptcha(it) },
                hint = "滑块验证结果",
            )
        }
        com.ribbon.gateway.ui.screen.settings.StTextField(
            value = code,
            onValueChange = { code = it },
            hint = "验证码",
            numeric = true,
        )
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = if (statusBad) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
        )
        com.ribbon.gateway.ui.core.components.WbButton(
            text = if (sending) "发送中" else "发送验证码",
            busy = sending,
            enabled = phone.length >= 11 && !submitting &&
                (!requiresCaptcha || captcha.isNotBlank()),
            style = com.ribbon.gateway.ui.core.components.WbButtonStyle.Secondary,
            fillWidth = true,
            onClick = {
                if (sending) return@WbButton
                sending = true
                status = "正在发送"
                statusBad = false
                scope.launch {
                    onSendCode(phone)
                        .onSuccess { status = "验证码已发送"; statusBad = false }
                        .onFailure { status = it.message ?: "发送失败"; statusBad = true }
                    sending = false
                }
            },
        )
    }
}

/** 设备码轮询总时长上限。 */
private const val DEVICE_POLL_TIMEOUT_MS = 10 * 60_000L

/** 设备码轮询连续返回 null 的轮数上限。 */
private const val DEVICE_POLL_MAX_NULL_ROUNDS = 120

/**
 * 设备码登录面板。
 *
 * 显示一个用户码，用户在别处（网页或客户端）输入这个码，
 * App 轮询拿凭据。
 *
 * 轮询逻辑由渠道的 `DeviceCodeLogin` 实现提供，这里只做 UI。
 */
@Composable
fun DeviceCodeLoginPanel(
    channel: Channel,
    onStart: suspend () -> Result<com.ribbon.gateway.channel.auth.DeviceCodeSession>,
    /** 返回 false = 账号没保存成功，面板留在原地提示重试，不当成功关窗。 */
    onResult: (com.ribbon.gateway.store.Account) -> Boolean,
    onDismiss: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("正在生成设备码") }
    var statusBad by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var session by remember {
        mutableStateOf<com.ribbon.gateway.channel.auth.DeviceCodeSession?>(null)
    }
    // 会话代次：每次 start() 递增；轮询与手动换票按代次判旧，旧会话不写状态/不存账号
    var sessionGeneration by remember { mutableStateOf(0) }
    // onStart 是 suspend 函数，onClick 是普通 lambda，必须在协程里调
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 同一 session 同时只有一个 poll 在跑：轮询循环与「完成登录」按钮共用它互斥
    val pollMutex = remember { kotlinx.coroutines.sync.Mutex() }

    // 进面板自动生成设备码，不用用户再点一次
    LaunchedEffect(Unit) {
        starting = true
        sessionGeneration++
        val gen = sessionGeneration
        onStart()
            .onSuccess { s ->
                // 已有更新的生成请求时，本次结果按旧会话丢弃
                if (gen == sessionGeneration) {
                    code = s.userCode
                    session = s
                    status = "等待授权"
                    statusBad = false
                }
            }
            .onFailure {
                if (gen == sessionGeneration) {
                    status = it.message ?: "启动失败"; statusBad = true
                }
            }
        starting = false
    }

    // 轮询必须在 @Composable 上下文里启动，不能塞进按钮回调
    // （onStart 的 onSuccess 闭包不是 Composable 作用域）。
    // 轮询终止条件：连续 N 轮返回 null 或总时长超限即停，提示重新生成。
    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        val gen = sessionGeneration
        val deadline = System.currentTimeMillis() + DEVICE_POLL_TIMEOUT_MS
        var nullRounds = 0
        while (true) {
            if (gen != sessionGeneration) return@LaunchedEffect
            if (System.currentTimeMillis() >= deadline ||
                nullRounds >= DEVICE_POLL_MAX_NULL_ROUNDS
            ) {
                status = "等待超时，请重新生成设备码"
                statusBad = true
                return@LaunchedEffect
            }
            val result = if (pollMutex.tryLock()) {
                try {
                    Result.success<com.ribbon.gateway.store.Account?>(s.poll())
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Result.failure<com.ribbon.gateway.store.Account?>(t)
                } finally {
                    pollMutex.unlock()
                }
            } else {
                // 「完成登录」按钮正在查：本轮跳过，不并发打同一 session
                kotlinx.coroutines.delay(500)
                continue
            }
            // 换票返回后会话已换代：结果丢弃，不写状态不存账号
            if (gen != sessionGeneration) return@LaunchedEffect
            val account = result.getOrNull()
            if (account != null) {
                if (onResult(account)) {
                    status = "登录成功"
                    return@LaunchedEffect
                }
                status = "登录信息保存失败，请重试"
                statusBad = true
                return@LaunchedEffect
            }
            // 终止型错误必须显示出来，否则界面一直停在等待
            val err = result.exceptionOrNull()
            if (err != null) {
                status = err.message ?: "轮询失败"
                statusBad = true
                return@LaunchedEffect
            }
            nullRounds++
            kotlinx.coroutines.delay((s.intervalSec.coerceAtLeast(1)) * 1000L)
        }
    }

    com.ribbon.gateway.ui.core.components.WbDialog(
        title = "设备码登录 ${loginTitleOf(channel)}",
        onDismiss = onDismiss,
        confirmText = if (session != null) "完成登录" else null,
        confirmBusy = checking,
        onConfirm = session?.let { s ->
            {
                if (!checking) {
                    checking = true
                    // 代次在点击时取：之后发生重生成，本次换票结果按旧会话丢弃
                    val gen = sessionGeneration
                    scope.launch {
                        if (!pollMutex.tryLock()) {
                            status = "正在查询授权结果"
                            statusBad = false
                            checking = false
                            return@launch
                        }
                        val r = try {
                            Result.success<com.ribbon.gateway.store.Account?>(s.poll())
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Result.failure<com.ribbon.gateway.store.Account?>(t)
                        } finally {
                            pollMutex.unlock()
                        }
                        if (gen != sessionGeneration) {
                            // 换票返回后会话已换代：结果丢弃，不写状态不存账号
                            checking = false
                            return@launch
                        }
                        val a = r.getOrNull()
                        if (a != null) {
                            if (onResult(a)) {
                                status = "登录成功"
                                statusBad = false
                            } else {
                                status = "登录信息保存失败，请重试"
                                statusBad = true
                            }
                        } else {
                            val err = r.exceptionOrNull()
                            status = err?.message?.takeIf { it.isNotBlank() }
                                ?: "还没拿到授权结果，请在授权页完成登录后再点"
                            statusBad = true
                        }
                        checking = false
                    }
                }
            }
        },
    ) {
        com.ribbon.gateway.ui.core.components.WbCard {
            Text(
                text = code.ifEmpty { "—" },
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Text(
                "请在其它设备上输入此码",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = if (statusBad) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
        )
        session?.let { s ->
            if (s.verifyUrl.isNotEmpty()) {
                ChTextButton(
                    text = "打开授权页",
                    onClick = {
                        val activity = context as? Activity
                        if (activity == null) {
                            status = "无法获取 Activity 上下文"
                            statusBad = true
                            return@ChTextButton
                        }
                        WebLoginActivity.start(
                            host = activity,
                            url = s.verifyUrl,
                            title = com.ribbon.gateway.channel.ChannelRegistry.labelOf(channel.id),
                            callbackPrefix = "",
                            pollOnly = true,
                            onResult = { },
                        )
                    },
                )
            }
        }
        com.ribbon.gateway.ui.core.components.WbButton(
            text = if (starting) "生成中" else "重新生成设备码",
            busy = starting,
            style = com.ribbon.gateway.ui.core.components.WbButtonStyle.Secondary,
            fillWidth = true,
            onClick = {
                starting = true
                scope.launch {
                    sessionGeneration++
                    val gen = sessionGeneration
                    onStart()
                        .onSuccess { s ->
                            // 已有更新的生成请求时，本次结果按旧会话丢弃
                            if (gen == sessionGeneration) {
                                code = s.userCode
                                session = s
                                status = "等待用户输入"
                                statusBad = false
                            }
                        }
                        .onFailure {
                            if (gen == sessionGeneration) {
                                status = it.message ?: "启动失败"; statusBad = true
                            }
                        }
                    starting = false
                }
            },
        )
    }
}

/**
 * 等待提示面板。授权地址还没拿到时显示，可关闭。
 */
@Composable
fun BusyLoginPanel(title: String, status: String, onDismiss: () -> Unit = {}) {
    com.ribbon.gateway.ui.core.components.WbDialog(
        title = title,
        onDismiss = onDismiss,
        confirmText = null,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text(status, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
