package com.ribbon.gateway.data

import android.content.Context
import android.net.Uri
import com.ribbon.gateway.core.RLog
import com.ribbon.gateway.store.Account
import com.ribbon.gateway.store.AccountPool
import com.ribbon.gateway.store.AccountStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * 账号导入导出。
 *
 * 导出格式：`{"version":1,"accounts":[...]}`，导入时接受这个格式或裸数组。
 */
object AccountTransfer {

    /** 导入文件压缩态上限。 */
    private const val MAX_IMPORT_BYTES = 20L * 1024 * 1024

    /** zip 解压后总量上限（防 zip bomb）。 */
    private const val MAX_INFLATED_BYTES = 100L * 1024 * 1024

    /** 同一 SAF URI 的导入/导出在进程内互斥，避免读写交叉。 */
    private val uriLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun uriLock(uri: Uri): Any =
        uriLocks.computeIfAbsent(uri.toString()) { Any() }

    /** 最近一次导出的真实失败原因（异常类型 + 消息）；成功或尚未导出为空串。 */
    @Volatile
    var lastExportError: String = ""
        private set

    /** 打开目标写入流：优先 rwt 截断，provider 不支持时回退标准 w。 */
    private fun openWriteStream(ctx: Context, uri: Uri): java.io.OutputStream {
        val first = runCatching { ctx.contentResolver.openOutputStream(uri, "rwt") }
        val stream = first.getOrNull()
            ?: runCatching { ctx.contentResolver.openOutputStream(uri, "w") }.getOrNull()
        return stream
            ?: throw first.exceptionOrNull()
                ?: java.io.IOException("无法打开导出输出流")
    }

    /** 导入结果。 */
    data class ImportResult(
        val total: Int,
        val added: Int,
        val updated: Int,
        val failed: Int,
        val channels: Map<String, Int> = emptyMap(),
        val error: String = "",
    )

    /** 限长读入整个流，超过上限抛 IOException。 */
    private fun readBounded(input: java.io.InputStream, limit: Long, what: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > limit) {
                throw java.io.IOException("$what 超过 ${limit / 1024 / 1024}MB，已拒绝导入")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 限长读一个 zip 条目，全部条目共享解压预算。 */
    private fun readEntryBounded(zis: java.util.zip.ZipInputStream, budget: LongArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = zis.read(buf)
            if (n < 0) break
            budget[0] += n
            if (budget[0] > MAX_INFLATED_BYTES) {
                throw java.io.IOException("账号包解压后超过 ${MAX_INFLATED_BYTES / 1024 / 1024}MB，已拒绝导入")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 导入 token 清洗：trim 后含控制字符判坏票。 */
    private fun cleanImportToken(raw: String): String? {
        val t = raw.trim()
        if (t.any { it.code < 0x20 || it.code == 0x7f }) return null
        return t
    }

    /** 从 SAF URI 导入。支持 JSON 文件、zip 账号包（manifest + accounts 目录每号一文件）与裸数组。 */
    fun import(ctx: Context, store: AccountStore, uri: Uri): ImportResult {
        return synchronized(uriLock(uri)) {
        val bytes = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use {
                readBounded(it, MAX_IMPORT_BYTES, "账号包")
            }
        }.getOrElse { e ->
            return ImportResult(0, 0, 0, 0, emptyMap(), "读取文件失败：${e.message}")
        } ?: return ImportResult(0, 0, 0, 0, emptyMap(), "文件为空")
        if (bytes.isEmpty()) return ImportResult(0, 0, 0, 0, emptyMap(), "文件为空")

        // zip 魔数 PK\x03\x04：收集全部 .json 账号条目（manifest.json 跳过）
        val arr = if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
            val collected = JSONArray()
            var plainWrapper: JSONObject? = null
            val budget = longArrayOf(0L)
            val zipResult = runCatching {
                java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.endsWith(".json", ignoreCase = true)) {
                            val text = readEntryBounded(zis, budget).toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
                            val o = runCatching { JSONObject(text) }.getOrNull()
                            if (o != null) {
                                when {
                                    entry.name.equals("manifest.json", ignoreCase = true) -> Unit
                                    o.has("accounts") -> plainWrapper = o
                                    o.optString("uid").isNotEmpty() -> collected.put(o)
                                }
                            } else {
                                val a = runCatching { JSONArray(text) }.getOrNull()
                                if (a != null) for (i in 0 until a.length()) {
                                    a.optJSONObject(i)?.let { collected.put(it) }
                                }
                            }
                        }
                        entry = zis.nextEntry
                    }
                }
            }.exceptionOrNull()
            if (zipResult != null) {
                return ImportResult(0, 0, 0, 0, emptyMap(), zipResult.message ?: "zip 解包失败")
            }
            plainWrapper?.optJSONArray("accounts")?.let { inner ->
                for (i in 0 until inner.length()) inner.optJSONObject(i)?.let { collected.put(it) }
            }
            if (collected.length() == 0) {
                return ImportResult(0, 0, 0, 0, emptyMap(),
                    "zip 包里没有账号条目；请选导出的账号文件")
            }
            collected
        } else {
            val text = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
            runCatching {
                val trimmed = text.trim()
                when {
                    trimmed.startsWith("[") -> JSONArray(trimmed)
                    else -> {
                        val o = JSONObject(trimmed)
                        o.optJSONArray("accounts")
                            ?: if (o.optString("uid").isNotEmpty()) JSONArray().put(o) else JSONArray()
                    }
                }
            }.getOrElse {
                return ImportResult(0, 0, 0, 0, emptyMap(),
                    "解析失败：不是账号 JSON（需要 {\"accounts\":[...]}、裸数组或单账号对象）")
            }
        }
        if (arr.length() == 0) {
            return ImportResult(0, 0, 0, 0, emptyMap(), "文件里没有账号条目")
        }

        var added = 0
        var updated = 0
        var failed = 0
        val channels = mutableMapOf<String, Int>()

        // 拿 pool 做实际写入。AccountStore 只是 UI 兼容层，真正落盘在 AccountPool。
        val app = ctx.applicationContext as? com.ribbon.gateway.RibbonApp
            ?: return ImportResult(0, 0, 0, 0, emptyMap(), "无法获取账号池")
        val pool = app.pool

        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: run { failed++; continue }
            val parsed = runCatching { Account.fromJson(o) }.getOrNull()
            if (parsed == null || parsed.uid.isEmpty() || parsed.provider.isEmpty()) {
                failed++
                continue
            }
            // 坏票（含控制字符）不入池
            val at = cleanImportToken(parsed.accessToken)
            val rt = cleanImportToken(parsed.refreshToken)
            if (at == null || rt == null) {
                failed++
                continue
            }
            val acc = parsed.copy(accessToken = at, refreshToken = rt)
            val existing = pool.get(acc.provider, acc.uid)
            if (existing != null) {
                // 只在池内最新记录上合并凭据字段；本机开关、优先级与运行态全部保留
                val merged = pool.update(acc.provider, acc.uid) { cur ->
                    cur.copy(
                        nickname = acc.nickname.ifEmpty { cur.nickname },
                        accessToken = acc.accessToken,
                        refreshToken = acc.refreshToken,
                        expiresAtMs = acc.expiresAtMs,
                        issuedAtMs = acc.issuedAtMs,
                        refreshExpiresAtMs = acc.refreshExpiresAtMs,
                        enterpriseId = acc.enterpriseId.ifEmpty { cur.enterpriseId },
                        extra = if (acc.extra.length() > 0) acc.extra else cur.extra,
                    )
                }
                if (merged != null) updated++ else failed++
            } else {
                pool.put(acc)
                added++
            }
            channels[acc.provider] = (channels[acc.provider] ?: 0) + 1
        }

        // 导入的号统一挂上自动续期调度，并把 knownModels 灌进模型目录供裸名路由。
        if (added + updated > 0) {
            store.armAll()
            for (acc in pool.all()) {
                if (acc.knownModels.isEmpty()) continue
                runCatching {
                    ModelCatalog.putIds(ModelCatalog.beginFetch(acc.provider), acc.knownModels)
                }
            }
        }

        return ImportResult(
            total = arr.length(),
            added = added,
            updated = updated,
            failed = failed,
            channels = channels,
        )
        }
    }

    /**
     * 导出用的账号 JSON：只写凭据，不写运行期状态。
     *
     * 不含：enabled、priority、label、credits、credit_detail、checkin_info、
     * known_models、model_cooldown、last_error_kind、last_error_msg、
     * risk_active、risk_clear_at、rate_limited_until、last_known_page_url。
     */
    private fun exportJson(acc: Account): JSONObject = JSONObject().apply {
        put("uid", acc.uid)
        put("provider", acc.provider)
        put("nickname", acc.nickname)
        put("access_token", acc.accessToken)
        put("refresh_token", acc.refreshToken)
        put("expires_at", acc.expiresAtMs)
        put("issued_at", acc.issuedAtMs)
        put("refresh_expires_at", acc.refreshExpiresAtMs)
        put("enterprise_id", acc.enterpriseId)
        if (acc.extra.length() > 0) put("extra", acc.extra)
    }

    /**
     * 导出为 zip 包到 SAF URI。
     *
     * 包内结构：`manifest.json`（包信息与各渠道计数）+ `<渠道id>/<uid>.json`（每号一文件）。
     * 先在私有缓存完整生成 zip，备份目标原件后再覆盖拷入；拷贝失败回滚原件。
     *
     * @return 写入的账号数。-1 表示失败。
     */
    fun export(
        ctx: Context,
        store: AccountStore,
        uri: Uri,
        provider: String? = null,
        includeDisabled: Boolean = false,
    ): Int {
        return synchronized(uriLock(uri)) {
        lastExportError = ""
        val accounts = store.snapshot().filter { acc ->
            (provider == null || acc.provider == provider) &&
                (includeDisabled || acc.enabled)
        }
        if (accounts.isEmpty()) return 0
        val byProvider = accounts.groupBy { it.provider }
        val workDir = java.io.File(ctx.cacheDir, "account-export").apply { mkdirs() }
        val staged = java.io.File(workDir, "export-${java.util.UUID.randomUUID()}.zip")
        val backup = java.io.File(workDir, "backup-${java.util.UUID.randomUUID()}.zip")
        var hadOriginal = false
        try {
            // 完整生成临时 zip，成功前不碰目标文件
            java.io.FileOutputStream(staged).use { raw ->
                java.util.zip.ZipOutputStream(raw).use { zos ->
                    val manifest = JSONObject()
                        .put("version", 1)
                        .put("exported_at", System.currentTimeMillis())
                        .put("total", accounts.size)
                    val counts = JSONObject()
                    for ((prov, list) in byProvider) {
                        counts.put(prov, list.size)
                        for (acc in list) {
                            // 文件名用 uid，去掉路径分隔符与非法字符
                            val safe = acc.uid.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                            zos.putNextEntry(java.util.zip.ZipEntry("$prov/$safe.json"))
                            zos.write(exportJson(acc).toString(2).toByteArray(Charsets.UTF_8))
                            zos.closeEntry()
                        }
                    }
                    manifest.put("channels", counts)
                    zos.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
                    zos.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                    zos.finish()
                }
                raw.fd.sync()
            }
            // 备份目标原件；备份不成则不覆盖
            try {
                val input = ctx.contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("无法读取原导出文件，已停止覆盖")
                input.use { source ->
                    java.io.FileOutputStream(backup).use { output ->
                        source.copyTo(output)
                        output.fd.sync()
                    }
                    hadOriginal = true
                }
            } catch (readError: java.io.FileNotFoundException) {
                // ACTION_CREATE_DOCUMENT 新建文档尚未有内容，部分 SAF provider 读不到原流
                hadOriginal = false
            } catch (readError: Exception) {
                throw java.io.IOException("无法备份原导出文件，已停止覆盖", readError)
            }
            // 拷入目标；失败时恢复原件，不留半截 zip
            try {
                openWriteStream(ctx, uri).use { output ->
                    staged.inputStream().use { it.copyTo(output) }
                    output.flush()
                }
            } catch (writeError: Exception) {
                if (hadOriginal) {
                    val restored = runCatching {
                        openWriteStream(ctx, uri).use { output ->
                            backup.inputStream().use { it.copyTo(output) }
                            output.flush()
                        }
                        true
                    }.getOrDefault(false)
                    if (!restored) {
                        throw java.io.IOException(
                            "导出写入失败且原件恢复失败，备份保留在 ${backup.absolutePath}", writeError)
                    }
                    backup.delete()
                    throw java.io.IOException("导出写入失败，原文件已恢复", writeError)
                }
                // 新建目标没有原件：删除半截文件，并如实报告清理结果
                val cleaned = runCatching {
                    ctx.contentResolver.delete(uri, null, null)
                    true
                }.getOrDefault(false)
                val cleanupText = if (cleaned) "，已清理未完成文件"
                else "，未完成文件清理失败，请手动删除"
                throw java.io.IOException("导出写入失败" + cleanupText, writeError)
            }
            backup.delete()
            lastExportError = ""
            return accounts.size
        } catch (e: Exception) {
            // 透出真实异常类型与消息，不写凭据内容
            lastExportError = e.javaClass.simpleName + ": " + (e.message ?: "未知错误")
            RLog.e("Transfer", "导出失败", e)
            return -1
        } finally {
            staged.delete()
            if (!hadOriginal) backup.delete()
        }
        }
    }
}
