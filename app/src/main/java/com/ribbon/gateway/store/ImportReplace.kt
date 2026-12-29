package com.ribbon.gateway.store

/**
 * 导入凭据该不该顶掉池里现有的。纯逻辑，可单独检查。
 *
 * 背景：原实现先用 `pool.get` 的旧快照过滤，再在 `putAll` 的 merge 里无条件
 * 覆盖凭据。两者之间若有一次续期换票（`renewOne` 走 `pool.update`，不持导入锁），
 * 旧票会顶掉刚换的新票——一次性 refresh_token 的号直接作废。
 * 现在判定与写入在同一次池内读取里做（merge 内基于 cur），这里固定判定规则本身。
 */
object ImportReplace {

    /**
     * 不可续期的凭据不顶可续期的（把有 refresh_token 的号换成没 refresh_token 的，
     * 等于让它再也续不了期）；都能续期或都不能续期时按签发时间取新，
     * 签发时间相同则按到期时间取不早于现有的。
     */
    fun shouldReplace(cur: Account, acc: Account): Boolean {
        val curRenewable = cur.refreshToken.isNotEmpty()
        val accRenewable = acc.refreshToken.isNotEmpty()
        return when {
            curRenewable && !accRenewable -> false
            !curRenewable && accRenewable -> true
            acc.issuedAtMs != cur.issuedAtMs -> acc.issuedAtMs > cur.issuedAtMs
            else -> acc.expiresAtMs >= cur.expiresAtMs
        }
    }
}
