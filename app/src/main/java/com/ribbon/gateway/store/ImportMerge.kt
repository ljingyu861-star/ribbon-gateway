package com.ribbon.gateway.store

/**
 * 导入账号与池内现有账号的合并规则（纯逻辑，可单独检查）。
 *
 * 从 AccountTransfer.import 的 merge lambda 里提出来：三个分支各记一笔，
 * 回报文案按「换了凭据 / 凭据相同只补昵称 / 不比现有的新跳过」分开报，
 * 原先把「凭据相同」也记进 skipped，用户看到「跳过旧凭据」却不知道其实是同一个号。
 */
object ImportMerge {

    /** 三个分支的计数；[merge] 每次命中一个分支就 +1。 */
    class Counts {
        /** 包里凭据不比现有的新：不覆盖。 */
        var skipped = 0

        /** 凭据与池内完全相同：只补了昵称等非凭据字段，不算更新也不算跳过。 */
        var same = 0

        /** 真正换了凭据。 */
        var updated = 0
    }

    /**
     * 把导入条目 [acc] 合并到池内现有 [cur] 上；返回值写回池子。
     * 覆盖与否由 [ImportReplace.shouldReplace] 决定，这里只管按分支产出对象并计数。
     */
    fun merge(cur: Account, acc: Account, counts: Counts): Account {
        if (!ImportReplace.shouldReplace(cur, acc)) {
            counts.skipped++
            return cur
        }
        if (cur.accessToken == acc.accessToken && cur.refreshToken == acc.refreshToken) {
            // 凭据相同：只补昵称等非凭据字段，不算「更新凭据」也不算「跳过旧凭据」
            counts.same++
            return cur.copy(
                nickname = cur.nickname.ifEmpty { acc.nickname },
                enterpriseId = cur.enterpriseId.ifEmpty { acc.enterpriseId },
            )
        }
        counts.updated++
        // 换了新票必须清 authInvalid（否则 token 已换却仍被 isUsable() 判失效、不进选号与批任务）。
        // lastError* 按成功清理的同口径：只清一次性错误，限流/风控类还有独立到期字段的保留原因。
        val clearOldErr = ErrorClearPolicy.shouldClearOnSuccess(cur.lastErrorKind) || cur.lastErrorKind.isEmpty()
        return cur.copy(
            nickname = acc.nickname.ifEmpty { cur.nickname },
            accessToken = acc.accessToken,
            refreshToken = acc.refreshToken,
            expiresAtMs = acc.expiresAtMs,
            issuedAtMs = acc.issuedAtMs,
            refreshExpiresAtMs = acc.refreshExpiresAtMs,
            enterpriseId = acc.enterpriseId.ifEmpty { cur.enterpriseId },
            extra = if (acc.extra.length() > 0) acc.extra else cur.extra,
            authInvalid = false,
            lastErrorKind = if (clearOldErr) "" else cur.lastErrorKind,
            lastErrorMsg = if (clearOldErr) "" else cur.lastErrorMsg,
        )
    }
}
