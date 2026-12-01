package com.ribbon.gateway.channel.auth

import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Qoder 的 cosy 协议编码与签名件。
 *
 * 上游对话、模型表走 cosy 加密信封（自定义 Base64 字母表 + RSA 包临时密钥 + AES 包身份），
 * 普通 SASH/openapi 接口走明文 JSON + 简单头。
 */
object QoderCosy {

    private const val STD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    const val CUSTOM_ALPHABET = "_doRTgHZBKcGVjlvpC,@aFSx#DPuNJme&i*MzLOEn)sUrthbf%Y^w.(kIQyXqWA!"

    const val PAD = '$'

    const val COSY_VERSION = "1.1.64"
    const val COSY_CLIENT_TYPE = "5"
    const val COSY_CLIENT_IP = "169.254.198.161"
    const val LOGIN_VERSION = "v2"
    const val DEFAULT_USER_TYPE = "personal_professional_trial"

    const val CLIENT_UA = "Go-http-client/2.0"
    const val SASH_UA = "Qoder"
    const val REFRESH_UA = "qoder/1.0.0"

    private const val SERVER_PUBLIC_KEY_PEM = """-----BEGIN PUBLIC KEY-----
MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDA8iMH5c02LilrsERw9t6Pv5Nc
4k6Pz1EaDicBMpdpxKduSZu5OANqUq8er4GM95omAGIOPOh+Nx0spthYA2BqGz+l
6HRkPJ7S236FZz73In/KVuLnwI8JJ2CbuJap8kvheCCZpmAWpb/cPx/3Vr/J6I17
XcW+ML9FoCI6AOvOzwIDAQAB
-----END PUBLIC KEY-----"""

    /** 自定义字母表编码：标准 Base64 换字母表后做三段重排。 */
    fun qoderEncode(plain: ByteArray): String {
        val std = android.util.Base64.encodeToString(plain, android.util.Base64.NO_WRAP)
        val n = std.length
        val h = n / 3
        val rearranged = std.substring(n - h) + std.substring(h, n - h) + std.substring(0, h)
        val sb = StringBuilder(n)
        for (c in rearranged) {
            val i = STD_ALPHABET.indexOf(c)
            sb.append(when {
                i >= 0 -> CUSTOM_ALPHABET[i]
                c == '=' -> PAD
                else -> c
            })
        }
        return sb.toString()
    }

    /** 自定义字母表解码。 */
    fun qoderDecode(encoded: String): ByteArray {
        val sb = StringBuilder(encoded.length)
        for (c in encoded) {
            val i = CUSTOM_ALPHABET.indexOf(c)
            sb.append(when {
                i >= 0 -> STD_ALPHABET[i]
                c == PAD -> '='
                else -> c
            })
        }
        val std = sb.toString()
        val n = std.length
        val h = n / 3
        val r1 = std.substring(0, h)
        val r2 = std.substring(h, n - h)
        val r3 = std.substring(n - h)
        return android.util.Base64.decode(r3 + r2 + r1, android.util.Base64.DEFAULT)
    }

    /** 键升序紧凑 JSON（cosy 签名需要固定字节序）。 */
    fun jsonSortedCompact(map: Map<String, Any?>): String {
        val sb = StringBuilder()
        sb.append('{')
        var first = true
        for (key in map.keys.sorted()) {
            if (!first) sb.append(',')
            first = false
            sb.append(jsonString(key)).append(':').append(jsonValue(map[key]))
        }
        sb.append('}')
        return sb.toString()
    }

    private fun jsonString(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun jsonValue(v: Any?): String = when (v) {
        null -> "\"\""
        is String -> jsonString(v)
        is Boolean -> if (v) "true" else "false"
        is Number -> v.toString()
        else -> jsonString(v.toString())
    }

    /** 每次会话的临时 AES 密钥（16 字符）。 */
    fun tempKey(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    /** 用服务器 RSA 公钥包临时密钥。 */
    fun cosyKey(tempKey: String): String {
        val der = SERVER_PUBLIC_KEY_PEM
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s"), "")
        val pub = KeyFactory.getInstance("RSA")
            .generatePublic(X509EncodedKeySpec(android.util.Base64.decode(der, android.util.Base64.DEFAULT)))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, pub)
        return android.util.Base64.encodeToString(
            cipher.doFinal(tempKey.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP)
    }

    /** 用临时密钥 AES-CBC 包身份 JSON。 */
    fun cosyInfo(identity: Map<String, Any?>, tempKey: String): String {
        val keyBytes = tempKey.toByteArray(Charsets.UTF_8)
        val plain = jsonSortedCompact(identity).toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(keyBytes))
        return android.util.Base64.encodeToString(cipher.doFinal(plain), android.util.Base64.NO_WRAP)
    }

    data class DeviceFingerprint(
        val cosyMachineId: String,
        val loginMachineId: String,
        val cosyMachineToken: String,
        val machineType: String,
    )

    private fun md5Hex(b: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(b)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** 由账号派生稳定机器指纹。 */
    fun deviceFingerprint(uid: String): DeviceFingerprint {
        val machineId = md5Hex("machine:$uid".toByteArray(Charsets.UTF_8)).take(36)
        val type = md5Hex("machinetype:$uid".toByteArray(Charsets.UTF_8)).replace("-", "").take(18)
        val sha512 = MessageDigest.getInstance("SHA-512")
            .digest("machinetoken:$uid".toByteArray(Charsets.UTF_8))
        val token = android.util.Base64.encodeToString(
            sha512, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP).take(43)
        val d = md5Hex("qoder-machine:$uid".toByteArray(Charsets.UTF_8))
        val login = "${d.substring(0, 8)}-${d.substring(8, 12)}-${d.substring(12, 16)}-" +
            "${d.substring(16, 20)}-${d.substring(20, 32)}"
        return DeviceFingerprint(machineId, login, token, type)
    }

    /** 登录机器 ID（Mac 地址派生，取不到用随机种子）。 */
    fun loginMachineId(): String {
        val mac = runCatching {
            java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .firstOrNull { it.isUp && it.hardwareAddress?.isNotEmpty() == true }
                ?.hardwareAddress
                ?.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
        }.getOrNull().orEmpty()
        val seed = if (mac.isNotEmpty()) "$mac:qoder-machine"
        else "${UUID.randomUUID()}:qoder-machine"
        val d = md5Hex(seed.toByteArray(Charsets.UTF_8))
        return "${d.substring(0, 8)}-${d.substring(8, 12)}-${d.substring(12, 16)}-" +
            "${d.substring(16, 20)}-${d.substring(20, 32)}"
    }

    /** openapi 请求追踪 ID。 */
    fun openApiRequestId(uid: String): String =
        md5Hex("req:$uid".toByteArray(Charsets.UTF_8)).take(36) + "-" +
            (System.nanoTime() % 1_000_000).toString().padStart(6, '0')

    fun newDate(): String = (System.currentTimeMillis() / 1000).toString()

    /** cosy 信封载荷。 */
    fun cosyPayload(info: String): String {
        val payload = mapOf<String, Any?>(
            "cosyVersion" to COSY_VERSION,
            "ideVersion" to "",
            "info" to info,
            "requestId" to UUID.randomUUID().toString(),
            "version" to "v1",
        )
        return android.util.Base64.encodeToString(
            jsonSortedCompact(payload).toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
    }

    /** 签名路径：取 URI path 并剥掉 /algo 前缀。 */
    fun signPath(rawUrl: String): String {
        var path = runCatching {
            java.net.URI(rawUrl).path ?: "/"
        }.getOrElse { rawUrl.substringBefore('?').ifEmpty { "/" } }
        if (path.isEmpty()) path = "/"
        if (path.startsWith("/algo")) path = path.substring("/algo".length)
        return path.ifEmpty { "/" }
    }

    /** cosy 请求签名。 */
    fun sign(body: String, rawUrl: String, date: String, payloadB64: String, cosyKeyValue: String): String {
        val raw = listOf(payloadB64, cosyKeyValue, date, body, signPath(rawUrl)).joinToString("\n")
        val digest = md5Hex(raw.toByteArray(Charsets.UTF_8))
        return "Bearer COSY.$payloadB64.$digest"
    }

    /** cosy 请求头集合。 */
    fun cosyHeaders(
        uid: String,
        fp: DeviceFingerprint,
        cosyKeyValue: String,
        date: String,
        bearer: String,
        modelKey: String = "",
        sse: Boolean = true,
        accept: String = "text/event-stream",
    ): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["cosy-data-policy"] = "AGREE"
        h["content-type"] = "application/json"
        h["cosy-machinetype"] = fp.machineType
        h["cosy-clienttype"] = COSY_CLIENT_TYPE
        h["cosy-date"] = date
        h["cosy-user"] = uid
        h["cosy-key"] = cosyKeyValue
        h["accept"] = accept
        h["cosy-clientip"] = COSY_CLIENT_IP
        h["authorization"] = bearer
        h["accept-encoding"] = "identity"
        h["cosy-version"] = COSY_VERSION
        h["cosy-machineid"] = fp.cosyMachineId
        h["cosy-machinetoken"] = fp.cosyMachineToken
        h["login-version"] = LOGIN_VERSION
        h["user-agent"] = CLIENT_UA
        if (sse) h["cache-control"] = "no-cache"
        if (modelKey.isNotEmpty()) {
            h["x-model-key"] = modelKey
            h["x-model-source"] = "system"
        }
        return h
    }
}
