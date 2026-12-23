package com.ribbon.gateway.store

/**
 * 发请求时用的凭据快照是否仍然是账号池里的当前凭据。
 *
 * 用途：401 写回前校验。请求用旧 token 发出，期间若已被续期换新，这个 401
 * 反映的是旧 token 的失效，已经被处理过了——不能再把账号标死。
 */
object CredentialSnapshot {

    /**
     * @param snapshotTok 发请求时的 accessToken
     * @param snapshotExp 发请求时的 expiresAtMs
     * @param currentTok 池内当前 accessToken；null = 账号已移除
     * @param currentExp 池内当前 expiresAtMs
     */
    fun isStillCurrent(
        snapshotTok: String,
        snapshotExp: Long,
        currentTok: String?,
        currentExp: Long?,
    ): Boolean {
        if (currentTok == null || currentExp == null) return false
        return snapshotTok == currentTok && snapshotExp == currentExp
    }
}
