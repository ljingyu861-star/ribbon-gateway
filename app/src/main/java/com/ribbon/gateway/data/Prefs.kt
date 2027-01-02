package com.ribbon.gateway.data

import android.content.Context
import android.content.SharedPreferences

/** 网络与网关偏好（端口、局域网开关）。 */
object NetworkPrefs {
    /** 界面显示的访问地址：允许局域网给真实 IP，否则给 127.0.0.1。 */
    fun displayHost(ctx: android.content.Context): String =
        if (allowLan(ctx)) LanAddress.realIp().ifEmpty { "127.0.0.1" } else "127.0.0.1"

    private const val FILE = "network"
    private const val KEY_PORT = "port"
    private const val KEY_LAN = "allow_lan"
    private const val KEY_USER_STOPPED = "user_stopped"
    private const val KEY_DEBUG = "debug_api"
    const val DEFAULT_PORT = 8790
    const val PORT_MIN = 1024
    const val PORT_MAX = 65535 - 9

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun port(ctx: Context): Int = sp(ctx).getInt(KEY_PORT, DEFAULT_PORT)

    fun setPort(ctx: Context, port: Int) {
        sp(ctx).edit().putInt(KEY_PORT, port).apply()
    }

    /**
     * 调试接口（/v1/debug/ 下）是否开启。默认关。
     * 开启后也需要 API Key（「无 Key 调用」除外），且只接受本机回环地址——
     * 见 GatewayServer 的鉴权与来源校验。
     */
    fun debugApi(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_DEBUG, false)

    fun setDebugApi(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_DEBUG, on).apply()
    }

    fun allowLan(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_LAN, false)

    fun setAllowLan(ctx: Context, allow: Boolean) {
        sp(ctx).edit().putBoolean(KEY_LAN, allow).apply()
    }

    /** 用户是否手动停止过网关；首次安装默认 false。 */
    fun isUserStopped(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_USER_STOPPED, false)

    fun setUserStopped(ctx: Context, stopped: Boolean) {
        sp(ctx).edit().putBoolean(KEY_USER_STOPPED, stopped).apply()
    }
}

/** API Key 存储。空 key = 不校验，设置了 key 才校验。 */
object ApiKeyStore {
    /** 重新生成随机 key，旧 key 立即失效。 */
    fun regenerate(ctx: Context): String {
        val key = "rg-" + com.ribbon.gateway.net.Crypto.randomHex(24)
        set(ctx, key, noKey = false)
        return key
    }

    /** 设为「不校验 key」。 */
    fun setNoKey(ctx: Context) {
        set(ctx, key = "", noKey = true)
    }

    /** 开关「不校验 key」；关闭时若当前 key 为空则自动生成新 key。 */
    fun setNoKey(ctx: Context, enabled: Boolean) {
        if (enabled) {
            set(ctx, key = "", noKey = true)
        } else {
            val cur = get(ctx)
            if (cur.isEmpty()) regenerate(ctx) else set(ctx, key = cur, noKey = false)
        }
    }

    /**
     * 取一个可用于鉴权的 Key；非「无 Key 调用」模式下保证返回值非空。
     *
     * 旧实现里空 Key 会被 [com.ribbon.gateway.server.GatewayServer] 当成「不鉴权」，
     * 导致首次安装默认处于无保护状态。这里在首次需要时自动生成一个随机 Key；
     * 只有用户显式开启「无 Key 调用」才返回空串。
     */
    fun getOrCreate(ctx: Context): String {
        if (isNoKey(ctx)) return ""
        val cur = get(ctx)
        if (cur.isNotEmpty()) return cur
        synchronized(this) {
            if (isNoKey(ctx)) return ""
            val again = get(ctx)
            if (again.isNotEmpty()) return again
            return regenerate(ctx)
        }
    }

    private const val FILE = "api_key.txt"
    private const val PREF = "access_key"
    private const val K_KEY = "key"
    private const val K_NOKEY = "no_key"

    private fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun get(ctx: Context): String = sp(ctx).getString(K_KEY, "") ?: ""

    fun isNoKey(ctx: Context): Boolean = sp(ctx).getBoolean(K_NOKEY, false)

    fun set(ctx: Context, key: String, noKey: Boolean) {
        sp(ctx).edit().putString(K_KEY, key).putBoolean(K_NOKEY, noKey).apply()
    }
}

/** 获取本机局域网 IP，读不到返回空串。 */
object LanAddress {
    /** 取可被同网设备访问的 IPv4：优先 wlan/rmnet 等真实网卡，跳过 link-local/IPv6/虚拟接口。 */
    fun realIp(): String {
        try {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return ""
            val candidates = mutableListOf<Pair<Int, String>>()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val name = nif.name.lowercase()
                if (name.startsWith("dummy") || name.startsWith("tun") ||
                    name.startsWith("tap") || name.startsWith("veth")) continue
                // 真实网卡优先级：wlan > rmnet/eth > 其他
                val prio = when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("rmnet") || name.startsWith("eth") -> 1
                    else -> 2
                }
                for (addr in nif.interfaceAddresses) {
                    val a = addr.address
                    if (a !is java.net.Inet4Address) continue
                    if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress) continue
                    val ip = a.hostAddress.orEmpty()
                    if (ip.isEmpty()) continue
                    //  site-local（192.168/10/172.16-31）最可用，其他公网/CGNAT 次之
                    val score = if (a.isSiteLocalAddress) prio else prio + 10
                    candidates.add(score to ip)
                }
            }
            return candidates.minByOrNull { it.first }?.second.orEmpty()
        } catch (e: Exception) {
            return ""
        }
    }
}
