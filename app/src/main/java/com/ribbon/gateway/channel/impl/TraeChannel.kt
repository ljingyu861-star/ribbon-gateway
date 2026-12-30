package com.ribbon.gateway.channel.impl

import com.ribbon.gateway.channel.Channel
import com.ribbon.gateway.channel.ChatChannel
import com.ribbon.gateway.channel.ChatResult
import com.ribbon.gateway.channel.CredentialChannel
import com.ribbon.gateway.channel.CreditPackage
import com.ribbon.gateway.channel.Credits
import com.ribbon.gateway.channel.CheckinResult
import com.ribbon.gateway.channel.ErrorClassifier
import com.ribbon.gateway.channel.ErrorKind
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
 * TRAE（字节跳动）。对话走 trae-api-cn.mchost.guru 的 llm_raw_chat。
 * 鉴权用 Authorization: Cloud-IDE-JWT + 一整套 SOLO 头（对话身份按 uid 派生：
 * X-Device-Id 15 位数字、X-Machine-Id 64 位 hex）；function 分组走 X-App-Function 头；
 * 请求体用 model_name（取该分组下的真名）+ conversation_id/session_id；
 * 响应是私有 SSE（output / token_usage / done / error），渠道内转 OpenAI chunk。
 */
object TraeChannel : Channel, ChatChannel, CredentialChannel, ChannelWithCapabilities, OAuthProtocol,
    com.ribbon.gateway.channel.auth.CookieLoginChannel {

    override val capabilities = ChannelCapabilities(
        checkin = CheckinCapability(daily = true),
        // token 寿命 14 天（TokenExpireDuration=1209600 秒）；refresh_token 可复用
        refresh = com.ribbon.gateway.channel.RefreshCapability(
            supported = true,
            oneShot = false,
            lifespanMs = 14L * 24 * 60 * 60 * 1000,
            renewAtPercent = 50,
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

    /** 对话端点。旧 llm_utils_chat 在新协议下恒回 4011，已停用。 */
    private const val EP_CHAT = "/api/ide/v2/llm_raw_chat"

    /**
     * 远程会话的版本标识（抓包 3.4.38 口径）。
     *
     * 与下面 SOLO 路径的 0.1.52 / 20260811 是两套：远程会话的头必须按抓包值写，
     * 混用会过不了上游校验。
     */
    private const val REMOTE_APP_VERSION = "3.4.38"
    private const val REMOTE_VERSION_CODE = "20261124"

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
     * SOLO 头：Cloud-IDE-JWT 而非 Bearer，加一整套设备指纹。
     *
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

    /**
     * 对话设备号：15 位纯数字。
     *
     * 凭据里已是合法形态就原样透传（不二次派生，避免换号时设备身份漂移）；
     * 否则按 uid 确定性派生，同一账号每次同值。
     */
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

    /**
     * 请求体变换：raw_chat 契约。
     *
     * 与旧 llm_utils_chat 的差异：字段是 `model_name`（不是 `model`），且必须取
     * 该 function 分组下 `model_detail_list` 里的真名（常带 `__dev` 等后缀），
     * 直接用 config_name 会回 `4023 the model is unknown`；`function` 改由请求头传。
     */
    /** 一次对话请求的模型绑定：config_name + 实际使用的分组 + 该分组下的真模型名。 */
    private typealias Binding = TraeModelBinding.Binding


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
        if (cached.modelName != "${configName}__dev") return cached
        refreshing[id + "/" + account.uid]?.let { latch ->
            runCatching { latch.await(6, java.util.concurrent.TimeUnit.SECONDS) }
            return binding.resolve(account.uid, configName, requested)
        }
        return cached
    }

    /** OpenAI messages → SOLO messages（system/user/assistant/tool 四角色）。 */
    private fun buildTraeMessages(src: JSONArray?): JSONArray {
        val out = JSONArray()
        if (src == null) return out
        for (i in 0 until src.length()) {
            val m = src.optJSONObject(i) ?: continue
            val role = m.optString("role", "user").lowercase()
            if (role != "system" && role != "user" && role != "assistant" && role != "tool") continue
            val nm = JSONObject().put("role", role)
            when (role) {
                "assistant" -> {
                    val calls = buildAssistantToolCalls(m.optJSONArray("tool_calls"))
                    val text = contentToText(m.opt("content"))
                    if (text.isEmpty() && calls == null) continue
                    nm.put("content", if (text.isEmpty()) JSONObject.NULL else textParts(text))
                    if (calls != null) nm.put("tool_calls", calls)
                }
                "system" -> nm.put("content",
                    textParts(contentToText(m.opt("content"))) ?: JSONArray())
                "tool" -> {
                    val id = m.optString("tool_call_id", "")
                    if (id.isEmpty()) continue
                    nm.put("tool_call_id", id)
                    nm.put("content", textParts(contentToText(m.opt("content")).ifEmpty { "(no output)" }))
                }
                else -> {
                    // user content：文本合并 + image_url 块保留（数组形式）。
                    //
                    // 这里曾经改成字符串形式，依据是「数组回 4011、字符串正常」——
                    // 那是**读错了脚本输出列**：400 空体里没有 code 字段，
                    // 脚本就显示 ok，被我误当成了成功。实测字符串形式一律 HTTP 400 空体，
                    // 反而比数组形式（HTTP 200 + 4011）更糟，所以撤回。
                    val c = buildUserContent(m.opt("content")) ?: continue
                    nm.put("content", c)
                }
            }
            out.put(nm)
        }
        return out
    }

    /** assistant.tool_calls → SOLO function_call 形状。 */
    private fun buildAssistantToolCalls(raw: JSONArray?): JSONArray? {
        if (raw == null) return null
        val out = JSONArray()
        for (i in 0 until raw.length()) {
            val c = raw.optJSONObject(i) ?: continue
            val fn = c.optJSONObject("function_call") ?: c.optJSONObject("function") ?: continue
            val name = fn.optString("name", "")
            if (name.isBlank()) continue
            val args = fn.opt("arguments")
            out.put(JSONObject()
                .put("id", c.optString("id", ""))
                .put("type", "function")
                .put("function_call", JSONObject()
                    .put("name", name)
                    .put("arguments", when (args) {
                        is String -> args
                        null, JSONObject.NULL -> "{}"
                        else -> args.toString()
                    })))
        }
        return if (out.length() > 0) out else null
    }

    /** OpenAI tools → SOLO tools（parameters 是字符串形态）。 */
    private fun buildTraeTools(raw: JSONArray?): JSONArray? {
        if (raw == null || raw.length() == 0) return null
        val out = JSONArray()
        for (i in 0 until raw.length()) {
            val t = raw.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: continue
            val name = fn.optString("name", "")
            if (name.isBlank()) continue
            val nf = JSONObject().put("name", name)
            fn.optString("description", "").takeIf { it.isNotEmpty() }?.let { nf.put("description", it) }
            val p = fn.opt("parameters")
            nf.put("parameters", when (p) {
                is JSONObject -> p.toString()
                is String -> p
                null, JSONObject.NULL -> "{}"
                else -> p.toString()
            })
            out.put(JSONObject().put("type", t.optString("type", "function")).put("function", nf))
        }
        return if (out.length() > 0) out else null
    }

    /** tool_choice：none 删 tools；auto/required 传字符串；function 传名字。 */
    private fun applyTraeToolChoice(o: JSONObject, src: JSONObject) {
        if (!src.has("tool_choice")) return
        when (val tc = src.opt("tool_choice")) {
            is String -> if (tc.trim().lowercase() == "none") o.remove("tools")
            else o.put("tool_choice", tc)
            is JSONObject -> when (tc.optString("type").lowercase()) {
                "none" -> o.remove("tools")
                "auto", "required" -> o.put("tool_choice", tc.optString("type").lowercase())
                "function" -> {
                    val n = tc.optJSONObject("function")?.optString("name").orEmpty()
                        .ifBlank { tc.optString("name") }
                    o.put("tool_choice", n.ifBlank { "auto" })
                }
                else -> {}
            }
            else -> {}
        }
    }

    /** user content：文本合并 + image_url 块保留。 */
    private fun buildUserContent(raw: Any?): JSONArray? {
        if (raw is String) return textParts(raw)
        if (raw !is JSONArray) return null
        val text = StringBuilder()
        val images = JSONArray()
        for (i in 0 until raw.length()) {
            val b = raw.optJSONObject(i) ?: continue
            when (b.optString("type")) {
                "text" -> text.append(b.optString("text", ""))
                "image_url" -> images.put(JSONObject()
                    .put("type", "image_url").put("image_url", b.opt("image_url")))
            }
        }
        val base = textParts(text.toString())
        if (images.length() == 0) return base
        val out = base ?: JSONArray()
        for (i in 0 until images.length()) out.put(images.get(i))
        return out
    }

    /**
     * 文本块。
     * Trae 的 content 数组只接受 {"text": "..."}，带 type 字段会被拒
     * （上游报 code=1210 messages.content.type 参数非法，取值范围 ['text']）。
     */
    private fun textParts(text: String): JSONArray? =
        if (text.isEmpty()) null
        else JSONArray().put(JSONObject().put("text", text))

    /** 取 content 的纯文本（字符串或 text 块数组）。 */
    private fun contentToText(raw: Any?): String {
        if (raw is String) return raw
        if (raw !is JSONArray) return ""
        val sb = StringBuilder()
        for (i in 0 until raw.length()) {
            val b = raw.optJSONObject(i) ?: continue
            if (b.optString("type") == "text") sb.append(b.optString("text", ""))
        }
        return sb.toString()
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
        // 上游已把对话从 llm_raw_chat 换成「远程会话」（POST /chat_sessions → GET /events）。
        // 旧端点对**所有账号**一律回 code=4011（已实测 10 个维度），所以不走回退——
        // 回退过去只是换个错误码，掩盖真实失败。
        return chatViaRemoteSession(account, body, model0)
            ?: ChatResult.Failed(
                code = -1, kind = ErrorKind.Unknown,
                message = "远程会话建立失败（上游协议已变更）")
    }

    /**
     * 远程会话对话：建会话 → 读事件流 → 转成 SOLO 帧交由既有 OpenAI 转换层。
     *
     * 任何一步失败都返回 null，由调用方回退旧路径。
     */
    private suspend fun chatViaRemoteSession(
        account: Account, body: JSONObject, model0: String,
    ): ChatResult? = withContext(Dispatchers.IO) {
        // config_name / model_name 必须用绑定表的规范写法：上游大小写敏感
        // （客户端写 MiniMax-M4，上游是 minimax-m4，直接发请求名会被拒）。
        val resolved = resolveBinding(account, body)
        val configName = resolved.configName
        val modelName = resolved.modelName
        // agent_type 固定 solo_agent_remote：这是实测能出字的组合。
        // 之前用 resolved.function，MiniMax-M4 这类模型会解析到别的分组，与验证过的不符。
        val agentType = "solo_agent_remote"
        val createBody = TraeRemoteSession.createBody(
            uid = account.uid.ifEmpty { account.extra.optString("uid") },
            configName = configName, modelName = modelName, agentType = agentType,
            messages = body.optJSONArray("messages") ?: org.json.JSONArray(),
            appVersion = REMOTE_APP_VERSION,
        )
        // 上游按账号限制并发会话（实测第 4 个就 429），拿不到名额直接失败让网关换号，
        // 不排队——排队会拖住 worker，而换个账号立刻就能发。
        val slot = TraeRemoteSession.tryAcquire(account.uid)
            ?: return@withContext ChatResult.Failed(
                code = -1, kind = ErrorKind.RateLimited,
                message = "该账号并发会话已满（上游限制 ${TraeRemoteSession.MAX_SESSIONS_PER_ACCOUNT} 个）")

        val createReq = Request.Builder()
            .url(TraeRemoteSession.BASE + "/chat_sessions")
            .headers(remoteHeaders(account).toHeaders())
            .post(createBody.toString().toRequestBody("application/json".toMediaType()))
            .build()
        // 失败一律报出真实原因：原来全部 return null，调用方只能显示
        // 「远程会话建立失败」这种笼统错误，定位不到是哪一步。
        // 失败一律释放会话名额：协议没有关闭端点，名额只能靠这里还，
        // 漏一处就会永久少一个名额。
        fun fail(why: String, kind: ErrorKind = ErrorKind.Unknown, retryAfter: String? = null): ChatResult {
            TraeRemoteSession.release(slot)
            return ChatResult.Failed(code = -1, kind = kind, message = why, retryAfter = retryAfter)
        }

        // 建会话最多试 3 次：上游在同一个账号上一条请求还没收尾时会回
        // 409 operation_in_progress + retry_after_seconds，等它说的时间再试就能过。
        // 不重试的话这个错会被当成账号故障，11 个账号挨个撞一遍。
        var createText = ""
        var createJson: JSONObject? = null
        for (attempt in 1..3) {
            val resp = Http.chatClient.newCall(createReq).executeCancellable()
            createText = resp.readTextCancellable()
            val httpCode = resp.code
            resp.close()
            val body = runCatching { JSONObject(createText) }.getOrNull()
            if (resp.isSuccessful && body != null && body.optInt("code", -1) == 0) {
                createJson = body
                break
            }
            if (httpCode == 401) {
                // 凭据失效：标 AuthInvalid，网关会当场续期后再试
                return@withContext fail(
                    "建会话 HTTP 401: ${createText.take(200)}", ErrorKind.AuthInvalid)
            }
            // 409 operation_in_progress / 429 solo_agent_parallel_limit = 该账号的并发会话占满。
            // 名额是被**历史残留会话**占着的（网关重启后内存清空，上游侧的会话还在），
            // 只删自己新建的会话不够——实测账号上曾有 20 个残留。
            // 所以列出该账号全部会话并删除，再重试。
            if ((httpCode == 409 || httpCode == 429) && attempt < 3) {
                val err = body?.optJSONObject("error")
                val retryAfterSec = err?.optInt("retry_after_seconds", 0) ?: 0
                purgeSessions(account)
                if (retryAfterSec in 1..5) runCatching { Thread.sleep(retryAfterSec * 1000L) }
                continue
            }
            if (!resp.isSuccessful) {
                return@withContext fail("建会话 HTTP $httpCode: ${createText.take(200)}")
            }
            val biz = body?.optInt("code", -1) ?: -1
            return@withContext fail(
                "建会话业务码 $biz: ${(body?.optString("message") ?: createText).take(200)}")
        }
        val json = createJson
            ?: return@withContext fail("建会话连续失败: ${createText.take(200)}")
        createJson = null
        val data = json.optJSONObject("data")
            ?: return@withContext fail("建会话响应缺少 data: ${createText.take(200)}")
        val sessionId = data.optString("chat_session_id")
        val messageId = data.optString("message_id")
        if (sessionId.isEmpty() || messageId.isEmpty()) {
            return@withContext fail("建会话未返回 session/message id: ${createText.take(200)}")
        }

        val eventsReq = Request.Builder()
            .url(TraeRemoteSession.BASE + "/chat_sessions/" + sessionId +
                "/events?reply_to_message_id=" + messageId)
            .headers(remoteHeaders(account).toHeaders())
            .get()
            .build()
        val eventsResp = Http.chatClient.newCall(eventsReq).executeCancellable()
        if (!eventsResp.isSuccessful) {
            val errText = eventsResp.readTextCancellable()
            val code = eventsResp.code
            eventsResp.close()
            // 401 标 AuthInvalid，让网关当场续期后再试
            return@withContext fail(
                "事件流 HTTP $code: ${errText.take(200)}",
                if (code == 401) ErrorKind.AuthInvalid else ErrorKind.Unknown)
        }
        val respBody = eventsResp.body
            ?: run { eventsResp.close(); return@withContext fail("事件流响应体为空") }
        val stream = respBody.byteStream()
        // 流关闭时：结束上游会话 + 还本地名额。
        // 上游按账号限制并发会话（实测 2 个），会话不结束就一直占着名额，
        // 占满后该账号后续请求全部 409/429——所以关流时必须 DELETE 掉上游会话。
        val held = slot
        val sid = sessionId
        val tok = account.accessToken
        val uid = account.uid
        ChatResult.Streaming(
            stream = SoloSseToOpenAi(
                remoteEventsToSolo(stream, configName), configName, stream,
                onClose = {
                    TraeRemoteSession.release(held)
                    endRemoteSession(uid, sid, tok)
                },
            ),
            contentType = "text/event-stream",
            headers = emptyMap(),
        )
    }

    /**
     * 清掉该账号在上游的全部残留会话。
     *
     * 实测：账号上曾累积 20 个残留会话（网关重启后内存清空，上游侧的会话还在），
     * 全部删除后立刻能建新会话。建会话遇 409/429 时调用。
     */
    private fun purgeSessions(account: Account) {
        runCatching {
            val listReq = Request.Builder()
                .url(TraeRemoteSession.BASE + "/chat_sessions")
                .headers(TraeRemoteSession.endHeaders(account.uid, account.accessToken).toHeaders())
                .get()
                .build()
            val listResp = Http.client.newCall(listReq).execute()
            val listJson = runCatching { JSONObject(listResp.body?.string().orEmpty()) }.getOrNull()
            listResp.close()
            val items = listJson?.optJSONObject("data")?.optJSONArray("items") ?: return@runCatching
            for (i in 0 until items.length()) {
                val sid = items.optJSONObject(i)?.optString("chat_session_id").orEmpty()
                if (sid.isEmpty()) continue
                val delReq = Request.Builder()
                    .url(TraeRemoteSession.BASE + "/chat_sessions/" + sid)
                    .headers(TraeRemoteSession.endHeaders(account.uid, account.accessToken).toHeaders())
                    .delete()
                    .build()
                runCatching { Http.client.newCall(delReq).execute().use { } }
            }
            RLog.w("TRAE", "已清理该账号 ${items.length()} 个残留会话")
        }
    }

    /**
     * 结束上游会话：DELETE /chat_sessions/{sid}。
     *
     * close() 是同步的，不能在里面跑网络调用，用独立守护线程，不阻塞调用方
     * （与 refreshModelsInBackground 同一做法）。失败不影响主流程——
     * 残留会话会自然超时。
     */
    private fun endRemoteSession(uid: String, sessionId: String, token: String) {
        if (sessionId.isEmpty()) return
        Thread({
            runCatching {
                val req = Request.Builder()
                    .url(TraeRemoteSession.BASE + "/chat_sessions/" + sessionId)
                    .headers(TraeRemoteSession.endHeaders(uid, token).toHeaders())
                    .delete()
                    .build()
                Http.client.newCall(req).execute().use { }
            }
        }, "trae-end-session").apply { isDaemon = true; start() }
    }

    /**
     * 远程事件流 → SOLO 事件迭代器。
     *
     * 逐帧转换、不整段缓存；转换结果直接喂给既有的 [SoloSseToOpenAi]，
     * OpenAI 转换层不用动（两套转换逻辑不分叉）。
     */
    private fun remoteEventsToSolo(
        stream: InputStream, model: String,
    ): Iterator<SseParser.Event> {
        val translator = TraeRemoteSession.Translator(model)
        val upstream = SseParser().parse(stream).iterator()
        return object : Iterator<SseParser.Event> {
            private var pending: SseParser.Event? = null
            private fun advance() {
                while (pending == null && upstream.hasNext()) {
                    val ev = upstream.next()
                    val frame = translator.transform(ev.type, ev.data) ?: continue
                    // 把 SOLO 帧解析回事件，保持与既有转换层的接口一致
                    val parsed = SseParser().parse(frame.byteInputStream(Charsets.UTF_8)).iterator()
                    if (parsed.hasNext()) pending = parsed.next()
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

    /** 远程会话的身份头（抓包 3.4.38 口径，与旧 llm_raw_chat 的头不同）。 */
    private fun remoteHeaders(account: Account): Map<String, String> = buildMap {
        put("Authorization", "Cloud-IDE-JWT ${account.accessToken}")
        put("X-Ide-Token", account.accessToken)
        put("Content-Type", "application/json")
        put("Accept", "text/event-stream")
        put("X-User-Region", "CN")
        put("X-Device-Id", chatDeviceId(account))
        put("X-Machine-Id", chatMachineId(account))
        put("X-App-Version", REMOTE_APP_VERSION)
        put("X-Ide-Version", REMOTE_APP_VERSION)
        put("X-Ide-Version-Code", REMOTE_VERSION_CODE)
        put("Package-Type", "stable_cn")
        put("X-Request-Id", "req_" + uuidV4())
        put("User-Agent", "TraeClient/TTNet")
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
     * 把 TRAE 的私有 SSE 转成 OpenAI chunk 格式。
     *
     * SOLO 事件：
     * - event:output data:{"response":"增量","reasoning_content":"思考增量"}
     * - event:token_usage data:{"prompt_tokens":N,"completion_tokens":M}
     * - event:done data:{"finish_reason":"stop"}
     * - event:error data:{"code":4008,"message":"..."}
     */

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
                throw com.ribbon.gateway.channel.RefreshFailure.TokenExpired("续期被拒 HTTP $code: " + text.take(120))
            }
            throw com.ribbon.gateway.channel.RefreshFailure.Other("续期失败 HTTP $code: " + text.take(120))
        }
        val o = runCatching { JSONObject(text) }.getOrNull()
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应非 JSON")
        val r = o.optJSONObject("Result") ?: o.optJSONObject("result")
            ?: throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 Result")
        val newToken = r.optString("Token")
        if (newToken.isEmpty()) {
            throw com.ribbon.gateway.channel.RefreshFailure.Other("响应缺少 Token")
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
