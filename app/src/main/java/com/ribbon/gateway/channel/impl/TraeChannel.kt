package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChannelErrors
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
import com.ribbon.gateway.channel.redactForDisplay
import com.ribbon.gateway.channel.toDisplayText
import com.ribbon.gateway.channel.CreditsResult
import com.ribbon.gateway.channel.ChannelCapabilities
import com.ribbon.gateway.channel.ChannelWithCapabilities
import com.ribbon.gateway.channel.CheckinCapability
import com.ribbon.gateway.channel.auth.OAuthProtocol
import com.ribbon.gateway.channel.auth.OAuthStart
import com.ribbon.gateway.channel.auth.TraeLogin
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.core.TimeSource
import com.ribbon.gateway.net.Http
import com.ribbon.gateway.net.executeCancellable
import com.ribbon.gateway.net.readTextCancellable
import com.ribbon.gateway.net.SseParser
import com.ribbon.gateway.store.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream

/**
 * TRAE（字节跳动）。对话走 trae-api-cn.mchost.guru 的 v5 主通道
 * （`/api/agent/v5/generate`，见 [TraeV5]）。
 * 鉴权用 Authorization: Cloud-IDE-JWT + 一整套 SOLO 头（对话身份按 uid 派生：
 * X-Device-Id 15 位数字、X-Machine-Id 64 位 hex）；function 分组走 X-App-Function 头；
 * 请求体用 model_name（取该分组下的真名）+ conversation_id/session_id；
 * 响应是私有 SSE（output / token_usage / done / error），渠道内转 OpenAI chunk。
 */
object TraeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol,
    com.ribbon.gateway.channel.auth.CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true),
        // token 寿命 14 天（TokenExpireDuration=1209600 秒）；refresh_token 可复用。
        // renewAtPercent=96：只在到期前约 24 小时才续期。
        //
        // TRAE 是**轮换式令牌**，每次续期都返回新的 refresh_token，频繁打
        // ExchangeToken 会触发上游风控（4011 / 空流）。原先 50 表示寿命过半就续，
        // 等于每 7 天把全部账号刷一遍。参考 trae2api-hub 的纪律：
        // 「只有进入 24h 窗口才刷；冷却中的号不再触发刷新」。
        refresh = com.ribbon.gateway.channel.RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = 14L * 24 * 60 * 60 * 1000,
            renewAtPercent = 96,
        ),
        supportsCredits = true,
        creditUnit = "积分",
        supportsStreaming = true,
        stickySession = false,
    )

    override val id = "trae"
    override val displayName = "TRAE"
    override val vendor = "字节 · trae.cn"
    override val brandColor = 0xFF00BFA6
    /** 登录走 OAuth loopback：浏览器授权后回调 127.0.0.1 换票。 */
    override val loginKind = Channel.LoginKind.OAUTH
    /** 默认模型。必须在默认分组 [FUNCTION] 下真实存在，否则上游回 4001。 */
    override val defaultModel = "Doubao-Seed-Code"

    /** 对话网关。 */
    private const val BASE = "https://trae-api-cn.mchost.guru"



    /** 用户成长接口域名（签到/额度在 api.trae.cn，与对话网关不同域）。 */
    private const val UG_HOST = "https://api.trae.cn"

    /** OAuth 域名。续期在 api.trae.com.cn，与 UG_HOST 也不同。 */
    private const val OAUTH_HOST = "https://api.trae.com.cn"

    /** 续期用的固定 client_id。 */
    private const val CLIENT_ID = "en1oxy7wnw8j9n"

    /** X-App-Id 用的上游应用 id（UUID 形态，不是渠道 id）。 */
    private const val APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"

    /** 续期请求的 UA，与对话不同。 */
    private const val OAUTH_UA = "Trae/0.1.52"

    /** 对话请求的 UA：与续期同一套 IDE 客户端标识。 */
    private const val SOLO_UA = "Trae/0.1.52"

    /** 市场端 UA（签到/额度那套头用它）。 */
    private const val MARKET_UA = "VSCode 1.107.1 (TRAE SOLO CN)"

    /** IDE 版本号。X-Ide-Version / X-Market-Client-Id / App-Version 三处共用同一值。 */
    private const val IDE_VERSION = "0.1.52"

    /** IDE 版本构建号。与 [IDE_VERSION] 配套，上游按它判新旧。 */
    private const val IDE_VERSION_CODE = "20260811"

    /** 客户端平台版本，进 X-OS-Version。 */
    private const val OS_VERSION = "macOS 15.7.4"

    /** 模型列表未拉取时的 function 兜底（上游当前主力分组）。 */
    private const val FUNCTION = "solo_coder"

    // ── 各端点路径 ──────────────────────────────────────────────────

    private const val EP_OAUTH = "/cloudide/api/v3/trae/oauth/ExchangeToken"

    private const val EP_CREDITS = "/trae/api/v2/pay/ide_user_ent_usage"

    private const val EP_CHECKIN_INFO = "/trae/api/v2/ug/checkin_credits/status"

    private const val EP_CHECKIN_CLAIM = "/trae/api/v2/ug/checkin_credits/claim"

    /** 模型列表路径（对话网关上，与额度/签到不同域）。 */
    private const val EP_MODELS = "/api/ide/v1/batch_get_detail_param"

    /** 拉模型列表时上报的 function 分组名。 */
    private val TRAE_FUNCTIONS = arrayOf(
        "ui_builder_v2", "solo_coder", "chat_v3", "solo_builder", "builder_v3",
        "builder", "chat", "inline_chat", "git_ai", "custom_agent_generation",
        "utils", "code_reviewer", "code_review_summary", "solo_agent",
        "solo_agent_remote", "solo_work_remote", "solo_agent_lite",
        "solo_work_lite", "solo_design_lite", "solo_design_remote",
        "multimodal", "system_diagnosis",
    )

    /**
     * 模型 → (分组, 真模型名) 的解析与缓存。
     *
     * 抽成独立对象是为了能脱离 Android 单独编译做检查（见 TraeModelBindingTest）。
     */
    private val binding = TraeModelBinding

    /** 正在后台补拉模型列表的账号，值为完成信号；同号并发只拉一次 3.4MB。 */
    private val refreshing =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()

    /** 拉上游模型 id 列表：按 config_name 去重，跳过隐藏/关闭/非对话配置。 */
    override suspend fun fetchModels(account: Account): List<String> = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("functions", JSONArray(TRAE_FUNCTIONS))
            .put("agent_type", "")
            .put("current_config_info", JSONObject()
                .put("config_name", "").put("is_custom_model", false))
            .put("mode_type", 0)
            .put("access_type", 0)
            .put("ab_force_vids", "")
            .put("ab_autotest_advanced_mode", 0)
            .put("show_custom_model", true)
        try {
            val req = Request.Builder()
                .url(BASE + EP_MODELS)
                .headers(soloHeaders(account, "application/json").toHeaders())
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) return@withContext emptyList()
            val root = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext emptyList()
            val groups = root.optJSONArray("function_configs")
                ?: root.optJSONArray("FunctionConfigs")
                ?: return@withContext emptyList()
            val seen = LinkedHashSet<String>()
            val out = mutableListOf<String>()
            val meta = mutableListOf<JSONObject>()
            for (i in 0 until groups.length()) {
                val g = groups.optJSONObject(i) ?: continue
                val fn = g.optString("function")
                val list = g.optJSONArray("config_info_list")
                    ?: g.optJSONArray("ConfigInfoList") ?: continue
                for (j in 0 until list.length()) {
                    val c = list.optJSONObject(j) ?: continue
                    val usage = c.optString("usage")
                    if (usage.isNotEmpty() && usage != "chat_completion") continue
                    if (!c.optBoolean("config_switch", true)) continue
                    if (c.optBoolean("is_invisible_to_user", false)) continue
                    val name = c.optString("config_name")
                    if (name.isEmpty()) continue
                    // 真模型名按 (function, config_name) 记录：跨分组的同名 config 后缀不同，
                    // 所以放在去重判断之前，别让先到的分组把后到的真名挤掉。
                    if (fn.isNotBlank()) {
                        binding.record(
                            account.uid, fn, name,
                            c.optJSONArray("model_detail_list")
                                ?.optJSONObject(0)?.optString("model_name")
                                ?.takeIf { it.isNotBlank() },
                        )
                    }
                    if (!seen.add(name)) continue
                    out.add(name)
                    val disp = c.optJSONObject("display_config")
                    val o = JSONObject().put("id", name)
                        .put("name", disp?.optString("display_name")?.ifEmpty { name } ?: name)
                    val rateCfg = c.optString("display_contact_config").takeIf { it.isNotEmpty() }
                        ?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val rateObj = rateCfg?.optJSONObject("consumption_rate")
                        ?: rateCfg?.optJSONObject("ConsumptionRate")
                    if (rateObj != null && rateObj.optBoolean("enable", true)) {
                        val data = rateObj.optJSONObject("data") ?: rateObj.optJSONObject("Data")
                        val rate = data?.optDouble("rate", Double.NaN) ?: Double.NaN
                        if (!rate.isNaN() && rate >= 0) o.put("credits", "x$rate")
                    }
                    // 上下文窗口按环境分组，取 dev
                    c.optJSONObject("context_window_tokens")?.optInt("dev", 0)
                        ?.takeIf { it > 0 }?.let { o.put("max_input_tokens", it) }
                    // 图片输入：display_config.multimodal 或费率配置里的 multimodal.enable
                    if (disp?.optBoolean("multimodal", false) == true ||
                        rateCfg?.optJSONObject("multimodal")?.optBoolean("enable", false) == true
                    ) {
                        o.put("supports_images", true)
                    }
                    if (rateCfg?.optJSONObject("reasoning")?.optBoolean("enable", false) == true) {
                        o.put("supports_reasoning", true)
                    }
                    meta.add(o)
                }
            }
            if (meta.isNotEmpty()) {
                com.ribbon.gateway.data.ModelCatalog.put(
                    com.ribbon.gateway.data.ModelCatalog.beginFetch(id), meta)
            }
            out
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("TRAE", "拉取模型列表失败", e)
            emptyList()
        }
    }

    /**
     * 解析这次请求该用哪个分组、哪个真模型名。
     *
     * 判定逻辑在 [TraeModelBinding]（纯逻辑，可单独检查）。冷启动时模型列表还在
     * 后台补拉，这里最多等它 3 秒，避免首帧就因为分组不对回 4001/4023。
     */
    private fun resolveBinding(account: Account, body: JSONObject): Binding {
        val configName = body.optString("model").substringBefore("__").ifBlank { defaultModel }
        val requested = body.optString("function").ifBlank { null }
        val cached = binding.resolve(account.uid, configName, requested)
        // 原判据 `modelName != "${configName}__dev"` 在 canonical 与 configName 大小写不同时
        // 会误判「已命中」直接用兜底名发出（冷启动首帧必 4001/4023）。
        // 改看 Binding.isFallback。
        if (!cached.isFallback) return cached
        refreshing[id + "/" + account.uid]?.let { latch ->
            runCatching { latch.await(6, java.util.concurrent.TimeUnit.SECONDS) }
            return binding.resolve(account.uid, configName, requested)
        }
        return cached
    }

    /**
     * 后台补拉模型列表，同账号并发只跑一次。
     *
     * 失败不抛：冷启动期间靠默认分组 + `__dev` 兜底，对话照常发出。
     * 完成后 countDown，正在等缓存的请求可以接着用真名。
     */
    private fun refreshModelsInBackground(account: Account) {
        val key = id + "/" + account.uid
        val latch = java.util.concurrent.CountDownLatch(1)
        if (refreshing.putIfAbsent(key, latch) != null) return
        Thread({
            try {
                kotlinx.coroutines.runBlocking { fetchModels(account) }
            } catch (_: Exception) {
                // 忽略：下一次请求还会再触发
            } finally {
                // 先 countDown 再 remove：反过来的话，等在 latch 上的请求醒来后重查能拿到
                // 真名，但此间隙新来的请求读不到 latch、又只拿到 __dev 兜底名
                latch.countDown()
                refreshing.remove(key)
            }
        }, "trae-models-refresh").apply { isDaemon = true }.start()
    }

    override suspend fun chat(account: Account, body: JSONObject): ChatResult {
        val model0 = body.optString("model").substringBefore("__").ifBlank { defaultModel }
        // 上游在 12 月底把对话通道换成了 v5（POST /api/agent/v5/generate）。
        // 旧通道 llm_raw_chat（v2）/ llm_utils_chat（v3）已被封严，对所有账号
        // 一律回 4011 access_rejected [U002]（官方维护者在 Agent2API issue #1178 确认）。
        // v5 是单请求、无会话、没有并发名额限制。
        return chatViaV5(account, body, model0)
    }

    /**
     * 对话身份必须按 uid 派生（15 位数字 / 64 位 hex），不能原样发凭据里的
     * 32 位 hex —— 上游把这套身份判为非法设备，一律回流内 `code=4011`
     * （文案写的是限流，实为校验不通过；换号换模型换 function 均无效）。
     * 签到头 [checkinHeaders] 仍用 32 位 hex，那边没变。
     */
    private fun soloHeaders(
        account: Account,
        accept: String = "text/event-stream",
        function: String = "",
    ): Map<String, String> {
        val uid = account.uid.ifEmpty { account.extra.optString("uid") }
        return buildMap {
            put("Content-Type", "application/json")
            put("Accept", accept)
            put("User-Agent", SOLO_UA)
            put("Authorization", "Cloud-IDE-JWT ${account.accessToken}")
            put("X-Cloudide-Token", account.accessToken)
            put("X-Ide-Token", account.accessToken)
            if (uid.isNotEmpty()) put("X-Uid", uid)
            put("X-App-Id", APP_ID)
            put("X-App-Version", "default")
            put("X-Ide-Version", IDE_VERSION)
            put("X-Ide-Version-Code", IDE_VERSION_CODE)
            put("X-App-Version-Code", IDE_VERSION_CODE)
            put("X-Ide-Version-Type", "stable")
            put("X-Device-Type", "macos")
            put("X-OS-Version", OS_VERSION)
            put("X-Device-Brand", "Apple")
            put("X-Request-Id", uuidV4())
            put("Request-Traffic-Type", "prod")
            put("X-Machine-Id", chatMachineId(account))
            put("X-Device-Id", chatDeviceId(account))
            // raw_chat 用头传 function 分组，body 里不再有 function 字段
            if (function.isNotEmpty()) {
                put("X-App-Function", function)
                put("X-Ide-Function", function)
            }
            if (account.enterpriseId.isNotEmpty()) put("X-Tenant-Id", account.enterpriseId)
        }
    }

    private fun chatDeviceId(account: Account): String {
        val raw = account.extra.optString("device_id").trim()
        if (Regex("^\\d{15}$").matches(raw)) return raw
        val seed = identitySeed(account)
        val bytes = seededBytes(seed, "devid", 15)
        return bytes.joinToString("") { (it.toInt() and 0xFF).rem(10).toString() }
    }

    /** 对话机器指纹：64 位小写 hex。已是合法形态则透传。 */
    private fun chatMachineId(account: Account): String {
        val raw = account.extra.optString("machine_id").trim().lowercase()
        if (Regex("^[0-9a-f]{64}$").matches(raw)) return raw
        val seed = identitySeed(account)
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest("trae-chat-machine:$seed".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** 对话身份种子：优先 uid（跨设备稳定），否则退回凭据里的两个指纹。 */
    private fun identitySeed(account: Account): String {
        val uid = account.uid.ifEmpty { account.extra.optString("uid") }.trim()
        if (uid.isNotEmpty()) return uid
        return account.extra.optString("machine_id") + "|" + account.extra.optString("device_id")
    }

    /**
     * 确定性伪随机字节流：`SHA256(salt:seed ++ counterBE32)` 串联至 n 字节。
     */
    private fun seededBytes(seed: String, salt: String, n: Int): ByteArray {
        val prefix = "$salt:$seed".toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream(n)
        var counter = 0
        while (out.size() < n) {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(prefix)
            md.update(byteArrayOf(
                ((counter shr 24) and 0xFF).toByte(),
                ((counter shr 16) and 0xFF).toByte(),
                ((counter shr 8) and 0xFF).toByte(),
                (counter and 0xFF).toByte(),
            ))
            out.write(md.digest())
            counter++
        }
        return out.toByteArray().copyOf(n)
    }

    /** 一次对话请求的模型绑定：config_name + 实际使用的分组 + 该分组下的真模型名。 */
    private typealias Binding = TraeModelBinding.Binding

    /**
     * v5 单请求对话。
     *
     * 一次 POST 直接拿到完整 SSE 流：output_text_delta（正文）/ reasoning_delta（思考）/
     * token_usage / request_completion。事件转成 SOLO 帧后交给既有的 OpenAI 转换层。
     */
    private suspend fun chatViaV5(
        account: Account, body: JSONObject, model0: String,
    ): ChatResult = withContext(Dispatchers.IO) {
        val resolved = resolveBinding(account, body)
        val uid = account.uid.ifEmpty { account.extra.optString("uid") }
        val messages = body.optJSONArray("messages") ?: org.json.JSONArray()
        // tools → run_context.capabilities.mcp_tools（与 trae2api-hub 实测口径一致）。
        // 只建一次：请求体与 tool_call 反查共用同一份映射，避免两次构建产生不同命名。
        val mcp = TraeV5.mcpTools(body.optJSONArray("tools"))
        // 当前这轮 user 消息里的 image_url（data:base64）→ 先上传换 image_id
        val imageIds = mutableListOf<String>()
        val lastUser = lastUserIndex(messages)
        if (lastUser >= 0) {
            val parts = messages.optJSONObject(lastUser)?.opt("content") as? org.json.JSONArray
            if (parts != null) {
                for (j in 0 until parts.length()) {
                    val part = parts.optJSONObject(j) ?: continue
                    // 宽松识别 data URL：客户端可能写成 DATA: 或带前导空格
                    val url = part.optJSONObject("image_url")?.optString("url").orEmpty().trim()
                    if (!url.startsWith("data:", ignoreCase = true)) continue
                    val id = try {
                        uploadImage(account, uid, url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    if (id != null) imageIds.add(id)
                }
            }
        }
        // v5 端点对 config_name 大小写敏感：上游模型表里是 `MiniMax-M4`（大写），
        // 直接发会回 4023 / 4011；小写 `minimax-m4` 才通过（实测）。
        // 所以这里取小写，model_name 也去掉 `__dev` 后缀（v5 不认后缀）。
        val reqBody = TraeV5.body(
            messages,
            resolved.configName.lowercase(),
            resolved.configName.lowercase(),
            mcp,
            if (imageIds.isEmpty()) emptyMap() else mapOf(lastUserIndex(messages) to imageIds),
            // 客户端的 reasoning_effort 透传到 run_context.agent（auto/none/off 的处理见 TraeV5.normalizeEffort）
            body.optString("reasoning_effort"),
        )
        // 续接要复用首请求的 turn id（见 TraeV5.continuationBody）
        val turnIds = TraeV5.turnIdsOf(reqBody)
        val req = Request.Builder()
            .url(TraeV5.URL)
            .headers(TraeV5.headers(uid, account.accessToken).toHeaders())
            .post(reqBody.toString().toRequestBody("application/json".toMediaType()))
            .build()
        // 诊断用：只记模型名、上下文长度与身份头键名，不含任何凭据值
        RLog.i("TRAE", "v5 请求 uid=${account.uid.take(8)} " +
            "config=${resolved.configName} 发送=${resolved.configName.lowercase()} " +
            "ctxBytes=${reqBody.toString().toByteArray().size} " +
            "tokenLen=${account.accessToken.length} " +
            "headerKeys=${TraeV5.headers(uid, account.accessToken).keys.joinToString(",")}")
        try {
            val resp = Http.chatClient.newCall(req).executeCancellable()
            if (!resp.isSuccessful) {
                val text = resp.readTextCancellable()
                resp.close()
                val kind = classifyTrae(resp.code, text)
                return@withContext ChatResult.Failed(
                    code = resp.code,
                    // 不再对裸 401 短路判 AuthInvalid：ErrorClassifier 对「401 + 非结构化响应
                    // （HTML/空体）」判 Unknown，是防止 CDN/接入层的 401 把好账号标死。
                    // 短路会绕过这条保护。统一走 classifyTrae。
                    kind = kind,
                    // 4011 access_rejected 是上游拒请求内容（同账号不带某段 system 就通），
                    // 「未知错误」会让用户以为是网络问题；直接给上游原话
                    message = if (text.contains("4011")) "上游拒绝了本次请求内容（4011 access_rejected）"
                        else kind.toDisplayText() + "（HTTP ${resp.code}）",
                    raw = text,
                )
            }
            val respBody = resp.body
                ?: run { resp.close(); return@withContext ChatResult.Failed(
                    code = -1, kind = ErrorKind.Unknown, message = "上游返回空响应体") }
            val stream = respBody.byteStream()
            // 内部工具（ToolSearch 等）自动续接：迭代器在源流耗尽时按需再发请求，
            // 进行中的续接请求登记在 holder 里，流被关闭时一并取消并关响应体。
            val holder = V5Continuation()
            ChatResult.Streaming(
                stream = SoloSseToOpenAi(
                    v5EventsToSolo(stream, mcp?.toOrig ?: emptyMap()) { tr, _ ->
                        openV5Continuation(uid, account.accessToken, tr, holder, turnIds)
                    },
                    resolved.configName, stream,
                    onClose = { holder.close() },
                ),
                contentType = "text/event-stream",
                headers = resp.headers.toMap(),
            )
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("TRAE", "v5 请求失败", e)
            ChatResult.Failed(code = -1, kind = ErrorKind.Unknown, message = e.message ?: "网络错误")
        }
    }

    /** 续接最多 2 轮，防止模型反复调内部工具。 */
    private const val V5_MAX_CONTINUATIONS = 2

    /**
     * 发一轮内部工具续接：同一端点、同一套身份头，body 由 [TraeV5.continuationBody] 构造。
     * 同步执行（在流的读取线程里跑，与阻塞 read 同一语义）；失败直接抛给流的读方，
     * 不伪造 done。响应体由 SseParser 读完后关闭，流被提前关闭时由 [V5Continuation.close] 关。
     */
    private fun openV5Continuation(
        uid: String, token: String, tr: TraeV5.Translator, holder: V5Continuation,
        turnIds: TraeV5.TurnIds,
    ): InputStream {
        val contextId = tr.contextId ?: throw java.io.IOException("v5 续接缺少 context_id")
        val reqBody = TraeV5.continuationBody(
            contextId, tr.historyIdList, tr.internalResults(),
            turnIds.conv, turnIds.umid, turnIds.arid,
        )
        RLog.i("TRAE", "v5 内部工具续接 internal=${reqBody.toString().length}B context=${contextId.take(8)}")
        // 500/502/503/504 最多 3 次（间隔 1s/2s），与参考实现 `_V5_TRANSIENT_CODES` 一致；其它码直接抛
        val maxAttempts = 3
        var lastError: java.io.IOException? = null
        for (attempt in 1..maxAttempts) {
            val req = Request.Builder()
                .url(TraeV5.URL)
                .headers(TraeV5.headers(uid, token).toHeaders())
                .post(reqBody.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val call = Http.chatClient.newCall(req)
            holder.begin(call)
            val resp = try {
                call.execute()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                holder.end()
                throw e
            }
            if (resp.isSuccessful) {
                val body = resp.body ?: run { resp.close(); holder.end(); throw java.io.IOException("v5 续接返回空响应体") }
                holder.attached(resp)
                return body.byteStream()
            }
            val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
            resp.close()
            holder.end()
            lastError = java.io.IOException("v5 续接 HTTP ${resp.code}: ${text.take(200)}")
            if (resp.code !in TraeV5.CONTINUATION_RETRY_CODES || attempt == maxAttempts) throw lastError
            RLog.w("TRAE", "v5 续接 HTTP ${resp.code}，第 $attempt 次失败，${attempt}s 后重试")
            try {
                Thread.sleep(attempt * 1000L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.IOException("v5 续接重试被中断", e)
            }
        }
        throw lastError ?: java.io.IOException("v5 续接失败")
    }

    /**
     * 进行中的续接请求登记处：流被关闭（客户端断开、协程取消、空闲超时）时
     * 取消还在执行的 call 并关闭已拿到的响应体，避免连接泄漏。
     */
    private class V5Continuation {
        private var call: okhttp3.Call? = null
        private var resp: okhttp3.Response? = null
        private var closed = false

        @Synchronized fun begin(c: okhttp3.Call) {
            if (closed) { c.cancel(); throw java.io.IOException("v5 流已关闭，不再续接") }
            call = c
        }

        @Synchronized fun attached(r: okhttp3.Response) {
            resp = r
            if (closed) r.close()
        }

        /** 续接请求失败时清掉 call 引用。 */
        @Synchronized fun end() { call = null }

        @Synchronized fun close() {
            if (closed) return
            closed = true
            call?.cancel()
            resp?.close()
            call = null
            resp = null
        }
    }

    /** 最后一条 user 消息的下标；没有返回 -1。 */
    private fun lastUserIndex(messages: org.json.JSONArray): Int {
        for (i in messages.length() - 1 downTo 0) {
            if (messages.optJSONObject(i)?.optString("role") == "user") return i
        }
        return -1
    }

    /**
     * 上传 data:image 内联图，返回 v5 用的 image_id。三步（官方 IDE 资源接口）：
     *  1. POST {UPLOAD_ORIGIN}/api/ide/v1/get_resource_upload_url {targets:[uuid.ext], biz_type:image}
     *  2. PUT  <upload_host>/<store_uri> 原始字节，带 Authorization / Content-CRC32 / Content-Type
     *  3. POST {UPLOAD_ORIGIN}/api/ide/v1/commit_resource_upload_result（失败不影响）
     * image_id = commit 返回的 override_resource_id，否则就是 store_uri。
     *
     * 接口域名是 [TraeV5.UPLOAD_ORIGIN]（api5-normal），不是对话域名；请求头用完整的
     * IDE 头 [TraeV5.uploadHeaders]（含 X-Device-Brand/Cpu、X-Plugin-Channel、Traceparent）。
     */
    private fun uploadImage(account: Account, uid: String, dataUrl: String): String? {
        val comma = dataUrl.indexOf(',')
        if (comma < 0) {
            RLog.w("TRAE", "v5 图片上传跳过：data URL 没有 base64 载荷（长度 ${dataUrl.length}）")
            return null
        }
        val dataMeta = dataUrl.substringAfter("data:").substringBefore(",")
        val mime = dataMeta.substringBefore(";").lowercase()
        // 必须是 `;base64` 标记：其它编码（如 ;utf-8 / 百分号编码）解码出来不是图片字节
        if (!dataMeta.substringAfter(';', "").equals("base64", ignoreCase = true)) {
            RLog.w("TRAE", "v5 图片上传跳过：data URL 不是 base64（meta=${dataMeta.take(40)}）")
            return null
        }
        val ext = when (mime) {
            "image/png" -> "png"; "image/jpeg" -> "jpg"; "image/webp" -> "webp"; "image/gif" -> "gif"
            else -> {
                // 图片被丢弃必须留痕，不然用户只看到模型「看不见图」
                RLog.w("TRAE", "v5 图片上传跳过：不支持的 mime=$mime")
                return null
            }
        }
        val bytes = runCatching { android.util.Base64.decode(dataUrl.substring(comma + 1), android.util.Base64.DEFAULT) }
            .onFailure { RLog.w("TRAE", "v5 图片上传跳过：base64 解码失败 mime=$mime") }
            .getOrNull() ?: return null
        val hdrs = TraeV5.uploadHeaders(uid, account.accessToken)
        val filename = java.util.UUID.randomUUID().toString() + "." + ext
        val meta = httpJson(Request.Builder().url(TraeV5.UPLOAD_ORIGIN + "/api/ide/v1/get_resource_upload_url")
            .headers(hdrs.toHeaders())
            .post(JSONObject().put("targets", org.json.JSONArray().put(filename)).put("biz_type", "image")
                .toString().toRequestBody("application/json".toMediaType())).build())
            ?: run { RLog.w("TRAE", "v5 图片上传跳过：get_resource_upload_url 失败 mime=$mime"); return null }
        val data = meta.optJSONObject("data") ?: meta
        val store = data.optJSONArray("store_infos")?.optJSONObject(0)
            ?: run { RLog.w("TRAE", "v5 图片上传跳过：响应无 store_infos keys=${data.keys().asSequence().take(8).joinToString(",")}"); return null }
        val storeUri = store.optString("store_uri").ifEmpty { store.optString("storeUri") }
        val auth = store.optString("auth").ifEmpty { store.optString("Authorization") }
        if (storeUri.isEmpty()) {
            RLog.w("TRAE", "v5 图片上传跳过：store_uri 为空 keys=${store.keys().asSequence().take(8).joinToString(",")}")
            return null
        }
        val putUrl = if (storeUri.startsWith("http://") || storeUri.startsWith("https://")) {
            storeUri
        } else {
            // upload_hosts 可能是字符串、字符串列表或 [{host|url|upload_host|domain}]（参考实现 _first_upload_host）
            var host = firstUploadHost(data.opt("upload_hosts") ?: data.opt("uploadHosts"))
            if (host.isEmpty()) {
                RLog.w("TRAE", "v5 图片上传跳过：响应无 upload_hosts keys=${data.keys().asSequence().take(8).joinToString(",")}")
                return null
            }
            if ("://" !in host) host = "https://$host"
            host.trimEnd('/') + "/" + storeUri.trimStart('/')
        }
        val crc = java.util.zip.CRC32().apply { update(bytes) }.value
        val putReq = Request.Builder().url(putUrl)
            .header("Authorization", auth)
            .header("Content-CRC32", String.format("%08x", crc))
            .header("Content-Type", mime)
            .put(bytes.toRequestBody(mime.toMediaType())).build()
        Http.client.newCall(putReq).execute().use { r ->
            if (!r.isSuccessful) {
                // 用户发的图被丢弃必须留痕：记 HTTP 码 + 响应体前 200 字，便于排查
                val errText = runCatching { r.body?.string().orEmpty() }.getOrDefault("")
                RLog.w("TRAE", "v5 图片上传 PUT 失败 HTTP ${r.code} mime=$mime bytes=${bytes.size}: ${errText.take(200)}")
                return null
            }
        }
        val commit = httpJson(Request.Builder().url(TraeV5.UPLOAD_ORIGIN + "/api/ide/v1/commit_resource_upload_result")
            .headers(hdrs.toHeaders())
            .post(JSONObject().put("oids", org.json.JSONArray().put(storeUri))
                .put("success_oids", org.json.JSONArray().put(storeUri))
                .put("session_key", data.optString("session_key"))
                .put("biz_type", "image").toString().toRequestBody("application/json".toMediaType())).build())
        val override = commit?.let { c ->
            generateSequence(c) { it.optJSONObject("data") }.mapNotNull { it.optString("override_resource_id").ifEmpty { null } }.firstOrNull()
        }
        return override ?: storeUri
    }

    /**
     * 取第一个可用的上传 host（参考实现 `_first_upload_host`）：
     * 字符串直用；列表元素为字符串时取首个非空；为对象时依次找 `host` / `url` / `upload_host` / `domain`。
     */
    private fun firstUploadHost(raw: Any?): String {
        when (raw) {
            is String -> return raw.trim()
            is org.json.JSONArray -> for (i in 0 until raw.length()) {
                val e = raw.opt(i) ?: continue
                if (e is String) { val s = e.trim(); if (s.isNotEmpty()) return s; continue }
                val o = e as? org.json.JSONObject ?: continue
                for (k in listOf("host", "url", "upload_host", "domain")) {
                    val s = o.optString(k).trim()
                    if (s.isNotEmpty()) return s
                }
            }
        }
        return ""
    }

    private fun httpJson(req: Request): JSONObject? = runCatching {
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty())
        }
    }.getOrNull()

    /**
     * v5 事件流 → SOLO 事件迭代器，逐帧转换、不整段缓存。
     *
     * 内部工具自动续接：源流耗尽（或收到 request_completion）时，若本轮只调了
     * Trae 内部工具（ToolSearch 等）且拿到了 context_id，就吞掉这一轮的 done 帧，
     * 通过 [continuation] 再发一轮，把新流接在同一个迭代器后面；最多 2 轮。
     * 续接失败直接抛给读方；混合了客户端工具调用的轮次不续接，照常吐 tool_calls。
     */
    private fun v5EventsToSolo(
        stream: InputStream,
        toOrig: Map<String, String> = emptyMap(),
        continuation: ((TraeV5.Translator, Int) -> InputStream)? = null,
    ): Iterator<SseParser.Event> {
        var current: Iterator<SseParser.Event> = SseParser().parse(stream).iterator()
        var translator = TraeV5.Translator(toOrig)
        var hops = 0
        // done/error 帧到来前，把已累积但还没吐的 tool_call 先吐出去
        val backlog = ArrayDeque<SseParser.Event>()
        fun parse(frame: String): SseParser.Event? {
            val parsed = SseParser().parse(frame.byteInputStream(Charsets.UTF_8)).iterator()
            return if (parsed.hasNext()) parsed.next() else null
        }
        /** 本轮只调了内部工具且有 context_id → 再发一轮，成功返回 true。 */
        fun continueIfInternal(): Boolean {
            if (continuation == null || hops >= V5_MAX_CONTINUATIONS) return false
            val tr = translator
            if (!tr.hasInternalCalls() || tr.hasClientToolCalls() || tr.contextId == null) return false
            val next = continuation.invoke(tr, hops) ?: return false
            hops++
            current = SseParser().parse(next).iterator()
            translator = TraeV5.Translator(toOrig)
            return true
        }
        return object : Iterator<SseParser.Event> {
            private var pending: SseParser.Event? = null
            private fun advance() {
                while (pending == null) {
                    if (backlog.isNotEmpty()) { pending = backlog.removeFirst(); return }
                    if (!current.hasNext()) {
                        // 流结束仍没收到 done：把残余 tool_call 吐出
                        translator.flushPending().forEach { f -> parse(f)?.let { backlog.addLast(it) } }
                        if (backlog.isNotEmpty()) { pending = backlog.removeFirst(); return }
                        if (continueIfInternal()) continue
                        return
                    }
                    val ev = current.next()
                    if (ev.type == "request_completion" || ev.type == "error") {
                        translator.flushPending().forEach { f -> parse(f)?.let { backlog.addLast(it) } }
                    }
                    val frame = translator.transform(ev.type, ev.data) ?: continue
                    val parsed = parse(frame) ?: continue
                    // 本轮只调内部工具：done 不出网关，续接后由新流的 done 收尾
                    if (parsed.type == "done" && continueIfInternal()) continue
                    pending = parsed
                }
            }
            override fun hasNext(): Boolean { advance(); return pending != null }
            override fun next(): SseParser.Event {
                advance()
                val e = pending ?: throw NoSuchElementException()
                pending = null
                return e
            }
        }
    }

    /**
     * 错误分类：TRAE 业务码优先，其余走通用。
     *
     * 4011 不再归限流：上游对「对话身份格式不对」也回这个码（文案仍写
     * exceeded the rate limit）。归成 ModelRateLimited 会让界面提示换号换模型，
     * 而实测这两条路都无效，误导排查。归 Unknown 让真实原因露出来。
     */
    private fun classifyTrae(httpCode: Int, text: String): ErrorKind =
        TraeErrorKind.classify(httpCode, text)

    /**
     * 续期：POST api.trae.com.cn/cloudide/api/v3/trae/oauth/ExchangeToken
     * （与额度/签到的 api.trae.cn、对话域名各自独立）。
     * 请求 {ClientID, RefreshToken, ClientSecret:"-", UserID:""}；
     * 响应 Result.{Token, RefreshToken, TokenExpireAt, TokenExpireDuration, UserJwt}。
     * 时间字段三形态：TokenExpireAt>1e12 为毫秒、>0 为秒、TokenExpireDuration 为剩余秒数。
     * refresh_token 随响应轮换，未返回新值时沿用旧值。
     */
    override suspend fun refresh(account: Account): Account? = withContext(Dispatchers.IO) {
        val rt = account.refreshToken
        if (rt.isEmpty()) {
            RLog.w("TRAE", "无 refresh_token，跳过续期")
            ChannelErrors.reportFor(id, account.uid, ChannelErrors.REFRESH, "本机没有续期凭据，请重新登录")
            return@withContext null
        }
        val body = JSONObject()
            .put("ClientID", CLIENT_ID)
            .put("RefreshToken", rt)
            .put("ClientSecret", "-")
            .put("UserID", "")
            .toString()

        val req = Request.Builder()
            .url(OAUTH_HOST + EP_OAUTH)
            .headers(
                mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                    "User-Agent" to OAUTH_UA,
                ).toHeaders()
            )
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        val resp = try {
            Http.client.newCall(req).execute()
        } catch (e: java.io.IOException) {
            throw com.ribbon.gateway.channel.RefreshFailure.Network(e.message ?: "网络错误")
        }
        val text = resp.body?.string().orEmpty()
        val code = resp.code
        resp.close()

        // 实测：无效 refresh_token 回 401（业务码 20101 refresh token is invalid），
        // 所以 401 判作废是对的；裸 403 是接入层限流/拦截，判作废会把好账号标死。
        if (code !in 200..299) {
            val verdict = com.ribbon.gateway.channel.RefreshVerdict.of(code, text)
            if (verdict == com.ribbon.gateway.channel.RefreshVerdict.Verdict.EXPIRED) {
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("登录已失效，请重新登录（上游返回 $code）")
            }
            RLog.w("TRAE", "续期失败 HTTP $code: ${text.take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: run {
                RLog.w("TRAE", "续期响应非 JSON: ${text.take(120).redactForDisplay()}")
                throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
        val r = o.optJSONObject("Result") ?: o.optJSONObject("result")
            ?: run {
                RLog.w("TRAE", "续期响应缺少 Result: ${text.take(120).redactForDisplay()}")
                throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
            }
        val newToken = r.optString("Token")
        if (newToken.isEmpty()) {
            RLog.w("TRAE", "续期响应缺少 Token: ${text.take(120).redactForDisplay()}")
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败：上游返回格式异常，稍后自动重试；若持续出现请重新登录")
        }
        val now = TimeSource.millis()
        val expireAt = r.optLong("TokenExpireAt", 0L)
        val expireDur = r.optLong("TokenExpireDuration", 0L)
        val expMs = when {
            expireAt > 1_000_000_000_000L -> expireAt
            expireAt > 0 -> expireAt * 1000
            expireDur > 0 -> now + expireDur * 1000
            else -> account.expiresAtMs
        }
        val newRefresh = r.optString("RefreshToken").ifEmpty { rt }
        // RefreshExpireAt 与登录端点同名；秒与毫秒两种形态都认
        val rtExpireAt = r.optLong("RefreshExpireAt", 0L)
        val rtExpireDur = r.optLong("RefreshExpireDuration", 0L)
        val rtExpMs = when {
            rtExpireAt > 1_000_000_000_000L -> rtExpireAt
            rtExpireAt > 0 -> rtExpireAt * 1000
            rtExpireDur > 0 -> now + rtExpireDur * 1000
            else -> 0L
        }
        account.copy(
            accessToken = newToken,
            refreshToken = newRefresh,
            expiresAtMs = expMs,
            refreshExpiresAtMs = rtExpMs.takeIf { it > 0L } ?: account.refreshExpiresAtMs,
            issuedAtMs = now,
            authInvalid = false,
        )
    }

    /**
     * OAuth 登录协议。
     *
     * [TraeLogin] 内部持有本次登录的 state / traceId / 回调端口，
     * 所以整个渠道共用一个实例，不能每次调用新建。
     */
    private val oauth: OAuthProtocol by lazy { TraeLogin.oauthProtocol() }

    /** 打开授权页，返回授权地址与本机回调前缀。 */
    override suspend fun start(): OAuthStart = oauth.start()

    /** 用回调 URL（或网页登录态）换账号。 */
    override suspend fun complete(payload: String?): Account? = oauth.complete(payload)

    /** cookie 兜底入口：网页登录态 → GetRefreshToken → ExchangeToken。 */
    override suspend fun loginFromCookie(raw: String, nickname: String): Account? =
        withContext(Dispatchers.IO) { TraeLogin.loginFromWebPayload(raw) }

    /**
     * 积分余额。
     *
     * 端点：POST /trae/api/v2/pay/ide_user_ent_usage（市场端头）。
     * 判据是 user_entitlement_pack_list：缺数组或空数组 = 查不到；
     * total_balance 缺失不判失败，按各包剩余量求和。
     */
    override suspend fun credits(account: Account): CreditsResult = withContext<CreditsResult>(Dispatchers.IO) {
        val url = UG_HOST + EP_CREDITS
        val uid = account.uid.ifEmpty { account.extra.optString("uid") }
        if (uid.isEmpty()) return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
        val headers = checkinHeaders(uid, account.accessToken)
        // POST 且必须带 body，GET 回 404
        val body = JSONObject()
            .put("require_usage", true)
            .put("req_source", 2)
            .toString()
        try {
            val req = Request.Builder()
                .url(url)
                .headers(headers.toHeaders())
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            val resp = Http.client.newCall(req).execute()
            val text = resp.body?.string().orEmpty()
            val code = resp.code
            resp.close()
            if (code !in 200..299) {
                RLog.w("TRAE", "额度查询 HTTP $code ${text.take(120)}")
                return@withContext if (code == 401) {
                    CreditsResult.Failed(ErrorKind.AuthInvalid, "HTTP $code")
                } else {
                    CreditsResult.Failed(ErrorKind.Unknown, "HTTP $code")
                }
            }
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            // 业务码在顶层 code，0 = 成功；数字与字符串形态都认
            val bizRaw = o.opt("code")
            val biz = when (bizRaw) {
                is Number -> bizRaw.toInt()
                is String -> bizRaw.trim().toIntOrNull() ?: -1
                null -> 0
                else -> -1
            }
            if (biz != 0) {
                RLog.w("TRAE", "额度查询业务码 $biz ${o.optString("message").take(80)}")
                return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            }

            val arr = o.optJSONArray("user_entitlement_pack_list")
            if (arr == null || arr.length() == 0) {
                RLog.w("TRAE", "额度响应缺少 user_entitlement_pack_list")
                return@withContext CreditsResult.Failed(ErrorKind.Unknown, "额度查询未返回数据")
            }
            val now = TimeSource.millis()
            val packages = mutableListOf<CreditPackage>()
            var remainSum = 0.0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val base = item.optJSONObject("entitlement_base_info") ?: continue
                val limit = base.optJSONObject("quota")?.optDouble("credits_limit", 0.0) ?: 0.0
                if (limit <= 0) continue
                // expire_time 秒级；已过期包不计
                val expireSec = item.optLong("expire_time", 0L)
                if (expireSec > 0 && expireSec * 1000 <= now) continue
                val pkgUsed = item.optJSONObject("usage")?.optDouble("credits_amount", 0.0) ?: 0.0
                val remain = (limit - pkgUsed).coerceAtLeast(0.0)
                val name = base.optString("display_desc")
                    .ifEmpty { item.optString("display_desc") }
                    .ifEmpty { "资源包" }
                packages.add(
                    CreditPackage(
                        name = name,
                        remaining = remain,
                        total = limit,
                        used = pkgUsed,
                        unit = "积分",
                    )
                )
                remainSum += remain
            }
            // 走到这里说明响应结构合法（HTTP 2xx、业务码 0、pack_list 非空），
            // 包为空只可能是「全部过期」或「免费号 credits_limit 都是 0」——那是**额度为 0**，
            // 不是「查不到」。返回 Failed 会让 AccountStore 保留 6 小时前的旧额度，
            // 0 额度的号按旧额度继续被选中、白撞上游。
            if (packages.isEmpty()) {
                RLog.w("TRAE", "额度响应里没有可用的额度包，按额度 0 处理")
                return@withContext CreditsResult.Ok(Credits(
                    total = 0.0, unit = "积分",
                    packages = listOf(CreditPackage("可用积分", 0.0, 0.0, 0.0, "积分")),
                ))
            }
            // total_balance 有就用，没有按各包剩余求和
            val total = o.optDouble("total_balance", -1.0)
                .takeIf { it >= 0 } ?: remainSum
            CreditsResult.Ok(Credits(total = total, unit = "积分", packages = packages))
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("TRAE", "查询积分失败", e)
            CreditsResult.Failed(ErrorKind.Unknown, "额度查询异常")
        }
    }

    /**
     * 每日签到（api.trae.cn，全部 POST）：checkin_credits/status 查状态、
     * checkin_credits/claim 领取。响应字段在顶层（checked_in / code / credits /
     * did_checked_in / enable / extra_credits）。市场端头从 userId 派生设备标识。
     */
    override suspend fun checkin(account: Account): CheckinResult? = withContext(Dispatchers.IO) {
        try {
            val uid = account.uid.ifEmpty { account.extra.optString("uid") }
            if (uid.isEmpty()) return@withContext CheckinResult.NotEligible("缺少 uid，无法派生设备标识")

            val headers = checkinHeaders(uid, account.accessToken)

            // ① 查签到状态（POST，GET 回 404）；字段在顶层
            val statusUrl = UG_HOST + EP_CHECKIN_INFO
            val statusReq = Request.Builder()
                .url(statusUrl)
                .headers(headers.toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val statusResp = Http.client.newCall(statusReq).execute()
            val statusText = statusResp.body?.string().orEmpty()
            val statusCode = statusResp.code
            statusResp.close()
            if (statusCode !in 200..299) {
                return@withContext CheckinResult.Failed("查状态失败 HTTP " + statusCode)
            }
            val statusO = runCatching { JSONObject(statusText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            if (statusO.optInt("code", -1) != 0) {
                return@withContext CheckinResult.Failed("业务码 " + statusO.optInt("code"))
            }

            // 字段是**顶层**的，不在 data 里
            val enable = statusO.optBoolean("enable", false)
            val checkedIn = statusO.optBoolean("checked_in", false)
            val streak = statusO.optInt("streak_days", 0)

            if (!enable) {
                return@withContext CheckinResult.NotEligible("该账号未开通签到")
            }
            if (checkedIn) {
                return@withContext CheckinResult.AlreadyClaimed
            }

            // ② 领取
            val claimUrl = UG_HOST + EP_CHECKIN_CLAIM
            val claimReq = Request.Builder()
                .url(claimUrl)
                .headers(headers.toHeaders())
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            val claimResp = Http.client.newCall(claimReq).execute()
            val claimText = claimResp.body?.string().orEmpty()
            val claimCode = claimResp.code
            claimResp.close()
            if (claimCode !in 200..299) {
                return@withContext CheckinResult.Failed(
                    "领取失败 HTTP " + claimCode + ": " + claimText.take(150)
                )
            }
            val claimO = runCatching { JSONObject(claimText) }.getOrNull()
                ?: return@withContext CheckinResult.Failed("响应非 JSON")
            val bizCode = claimO.optInt("code", -1)
            // 9074 是「人数过多，稍后再试」的临时状态，按失败处理，不能记成未开通
            if (bizCode == 9074) {
                return@withContext CheckinResult.Failed(
                    claimO.optString("message").ifEmpty { "签到人数过多，请稍后再试" }
                )
            }
            if (bizCode != 0) {
                return@withContext CheckinResult.Failed(
                    "业务码 " + bizCode + ": " + claimO.optString("message")
                )
            }
            // did_checked_in = 本次是否真的签上了（false 表示今日已签过）
            if (!claimO.optBoolean("did_checked_in", false)) {
                return@withContext CheckinResult.AlreadyClaimed
            }
            // credits 是本次获得的基础额度，extra_credits 是额外奖励
            val gained = claimO.optDouble("credits", 0.0) +
                claimO.optDouble("extra_credits", 0.0)
            CheckinResult.Claimed(credit = gained, unit = "积分")
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            RLog.e("TRAE", "签到失败", e)
            CheckinResult.Failed(e.message ?: "未知错误")
        }
    }

    /** 只读查询签到状态：POST 查状态端点，不发领取请求。 */
    override suspend fun checkinStatus(account: Account): com.ribbon.gateway.store.CheckinStatus? =
        withContext(Dispatchers.IO) {
            try {
                val uid = account.uid.ifEmpty { account.extra.optString("uid") }
                if (uid.isEmpty()) return@withContext null
                val headers = checkinHeaders(uid, account.accessToken)
                val req = Request.Builder()
                    .url(UG_HOST + EP_CHECKIN_INFO)
                    .headers(headers.toHeaders())
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                val resp = Http.client.newCall(req).execute()
                val text = resp.body?.string().orEmpty()
                resp.close()
                if (resp.code !in 200..299) return@withContext null
                val o = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
                if (o.optInt("code", -1) != 0) return@withContext null
                com.ribbon.gateway.store.CheckinStatus(
                    active = o.optBoolean("enable", false),
                    todayCheckedIn = o.optBoolean("checked_in", false),
                    streakDays = o.optInt("streak_days", 0),
                    atMs = TimeSource.millis(),
                )
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                RLog.e("TRAE", "查询签到状态失败", e)
                null
            }
        }

    /**
     * TRAE 市场端签到头。从 userId 派生
     * deviceId / marketUserId / sessionId，生成 traceId 和 requestId。
     */
    private fun checkinHeaders(uid: String, token: String): Map<String, String> {
        return buildMap {
            put("Content-Type", "application/json")
            put("Accept", "*/*")
            put("Accept-Language", "zh-CN")
            put("User-Agent", MARKET_UA)
            put("Authorization", "Cloud-IDE-JWT $token")
            put("X-Market-Client-Id", "VSCode $MARKET_CLIENT_VERSION")
            put("X-Market-User-Id", deriveMarketUserId(uid))
            put("X-User-Region", "CN")
            put("X-Device-Id", deriveDeviceId15(uid))
            put("X-Lgw-Req-Sdk-Type", "3")
            put("Package-Type", "stable_cn")
            put("X-Lscbd-Aid", "787976")
            put("X-Lscbd-Platform", "windows")
            put("App-Version", IDE_VERSION)
            put("X-Tt-Trace-Id", "00-${randomHex(32)}-01")
            put("Vscode-Sessionid", deriveSessionId(uid))
            put("X-Request-Id", uuidV4())
            put("Sec-Fetch-Dest", "empty")
            put("Sec-Fetch-Mode", "no-cors")
            put("Sec-Fetch-Site", "none")
        }
    }

    /** 市场端客户端标识版本，与 IDE 版本号独立。 */
    private const val MARKET_CLIENT_VERSION = "1.107.1"

    /**
     * 确定性字节流：SHA-256("${salt}:${seed} + counter")，每 32 字节一轮。
     * 用于从 uid 派生设备标识，同 uid 每次派生出的值一致。
     */
    private fun seededStream(seed: String, salt: String, nbytes: Int): ByteArray {
        val prefix = "$salt:$seed"
        val result = ByteArray(nbytes)
        var filled = 0
        var counter = 0
        while (filled < nbytes) {
            val counterBuf = intArrayOf(
                (counter shr 24) and 0xFF,
                (counter shr 16) and 0xFF,
                (counter shr 8) and 0xFF,
                counter and 0xFF,
            )
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(prefix.toByteArray(Charsets.UTF_8) + ByteArray(counterBuf.size) { counterBuf[it].toByte() })
            for (b in digest) {
                if (filled >= nbytes) break
                result[filled++] = b
            }
            counter++
        }
        return result
    }

    /** 派生 15 位数字设备 ID。 */
    private fun deriveDeviceId15(uid: String): String {
        val bs = seededStream(uid, "devid", 15)
        return bs.joinToString("") { ((it.toInt() and 0xFF) % 10).toString() }
    }

    /** 派生市场用户 ID（UUID 格式）。 */
    private fun deriveMarketUserId(uid: String): String {
        val bs = seededStream(uid, "market", 16).copyOf(16)
        bs[6] = (bs[6].toInt() and 15 or 64).toByte()
        bs[8] = (bs[8].toInt() and 63 or 128).toByte()
        val hex = bs.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    /** 派生会话 ID（64 位 hex）。 */
    private fun deriveSessionId(uid: String): String {
        val bs = seededStream(uid, "sess", 32)
        return bs.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** 随机 hex 字符串。 */
    private fun randomHex(n: Int): String {
        val buf = ByteArray((n + 1) / 2)
        java.security.SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(n)
    }

    /** UUID v4。 */
    private fun uuidV4(): String {
        val buf = ByteArray(16)
        java.security.SecureRandom().nextBytes(buf)
        buf[6] = (buf[6].toInt() and 0x0F or 0x40).toByte()
        buf[8] = (buf[8].toInt() and 0x3F or 0x80).toByte()
        return "${hex(buf, 0, 4)}-${hex(buf, 4, 2)}-${hex(buf, 6, 2)}-${hex(buf, 8, 2)}-${hex(buf, 10, 6)}"
    }

    private fun hex(buf: ByteArray, start: Int, len: Int): String {
        return (0 until len).joinToString("") { "%02x".format(buf[start + it].toInt() and 0xFF) }
    }

    /** SOLO SSE → OpenAI chunk 流，逐帧转换，不整段缓存。 */
    private class SoloSseToOpenAi(
        private val events: Iterator<SseParser.Event>,
        private val model: String,
        private val source: InputStream,
        private val onClose: () -> Unit = {},
    ) : InputStream() {

        private val id = "chatcmpl-trae-" + TimeSource.millis()
        private val created = TimeSource.millis() / 1000
        private var buf = ByteArray(0)
        private var pos = 0
        private var terminated = false
        private var completedNormally = false
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) {
                val next = nextFrame() ?: return -1
                buf = next
                pos = 0
            }
            val n = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            runCatching { source.close() }
            onClose()
        }

        private fun nextFrame(): ByteArray? {
            while (!terminated && events.hasNext()) {
                val event = events.next()
                if (event.isDone) {
                    terminated = true
                    completedNormally = true
                    finished = true
                    return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
                }
                val text = transform(event) ?: continue
                return text.toByteArray(Charsets.UTF_8)
            }
            if (completedNormally && !finished) {
                finished = true
                return "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
            }
            return null
        }

        private fun chunk(delta: JSONObject, finish: String?): String {
            val o = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", created)
                .put("model", model)
                .put("choices", JSONArray().put(JSONObject()
                    .put("index", 0)
                    .put("delta", delta)
                    .put("finish_reason", finish ?: JSONObject.NULL)))
            return "data: $o\n\n"
        }

        private fun transform(e: SseParser.Event): String? = when (e.type) {
            "output" -> {
                val data = runCatching { JSONObject(e.data) }.getOrNull() ?: return null
                val delta = JSONObject()
                if (!data.isNull("response")) {
                    data.optString("response").takeIf { it.isNotEmpty() && it != "null" }
                        ?.let { delta.put("content", it) }
                }
                if (!data.isNull("reasoning_content")) {
                    data.optString("reasoning_content").takeIf { it.isNotEmpty() && it != "null" }
                        ?.let { delta.put("reasoning_content", it) }
                }
                data.optJSONArray("tool_calls")?.let { arr ->
                    val outArr = JSONArray()
                    for (i in 0 until arr.length()) {
                        val c = arr.optJSONObject(i) ?: continue
                        val n = JSONObject(c.toString())
                        c.optJSONObject("function_call")?.let { fc ->
                            n.remove("function_call")
                            n.put("function", fc)
                        }
                        outArr.put(n)
                    }
                    if (outArr.length() > 0) delta.put("tool_calls", outArr)
                }
                if (delta.length() > 0) chunk(delta, null) else null
            }
            "token_usage" -> {
                val data = runCatching { JSONObject(e.data) }.getOrNull() ?: return null
                val usage = JSONObject(data.toString())
                if (!usage.has("total_tokens") &&
                    usage.has("prompt_tokens") && usage.has("completion_tokens")) {
                    usage.put("total_tokens",
                        usage.optInt("prompt_tokens") + usage.optInt("completion_tokens"))
                }
                val o = JSONObject()
                    .put("id", id).put("object", "chat.completion.chunk")
                    .put("created", created).put("model", model)
                    .put("choices", JSONArray())
                    .put("usage", usage)
                "data: $o\n\n"
            }
            "done" -> {
                terminated = true
                completedNormally = true
                val data = runCatching { JSONObject(e.data) }.getOrNull()
                val reason = data?.optString("finish_reason", "stop") ?: "stop"
                chunk(JSONObject(), reason.ifEmpty { "stop" })
            }
            "error" -> {
                terminated = true
                val data = runCatching { JSONObject(e.data) }.getOrNull()
                val bizCode = data?.optInt("code", -1) ?: -1
                val msg = data?.optString("message")?.ifEmpty { data.optString("msg") }
                    ?.ifEmpty { "trae error" } ?: "trae error"
                val errorType = when (bizCode) {
                    4008 -> "insufficient_quota"
                    4023 -> "model_not_found"
                    1001 -> "invalid_api_key"
                    // 4011 文案写限流，实为请求校验不通过（对话身份格式不对时也回它），
                    // 报 concurrency 会误导排查方向
                    4011 -> "request_validation_failed"
                    else -> "upstream_error"
                }
                val err = JSONObject().put("error", JSONObject()
                    .put("message", TraeErrorKind.errorText(bizCode, msg))
                    .put("type", if (bizCode == 1005) "model_not_found" else errorType)
                    .put("code", bizCode))
                "data: $err\n\n"
            }
            else -> null
        }
    }

}
