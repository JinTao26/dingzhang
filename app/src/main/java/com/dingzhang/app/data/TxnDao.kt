package com.dingzhang.app.data

import android.content.ContentValues
import android.database.Cursor
import com.dingzhang.app.core.model.Categories
import com.dingzhang.app.core.model.CategoryTotal
import com.dingzhang.app.core.model.Dates
import com.dingzhang.app.core.model.LearnedRule
import com.dingzhang.app.core.model.Source
import com.dingzhang.app.core.model.Txn
import com.dingzhang.app.core.model.TxnKind
import com.dingzhang.app.core.model.TxnStatus
import com.dingzhang.app.core.model.Wallet
import kotlin.math.abs

class TxnDao(private val helper: DbHelper) {

    // ---------------- 写入 ----------------

    fun insert(txn: Txn): Long {
        val cv = ContentValues().apply {
            put("amount_cents", txn.amountCents)
            put("kind", txn.kind.db)
            put("category_id", txn.categoryId)
            put("wallet", txn.wallet.db)
            put("payee", txn.payee)
            put("note", txn.note)
            put("occurred_at", txn.occurredAt)
            put("source", txn.source.db)
            put("status", txn.status.db)
            put("raw_text", txn.rawText)
            put("external_id", txn.externalId)
            put("category_locked", if (txn.categoryLocked) 1 else 0)
            put("account", txn.account)
            put("fingerprint", txn.fingerprint)
            put("big_class", txn.bigClass)
        }
        return helper.writableDatabase.insert("txn", null, cv)
    }

    /**
     * 找一笔「大概率是同一笔」的已有记录。
     * 判据：同渠道 + 同金额 + 时间差在 windowMs 内。
     * 之所以不用唯一索引，是因为同一天同金额同商户连买两次是真实存在的，硬性唯一会吞单。
     */
    /**
     * 同一笔交易的交易单号（支付宝 trade_no、微信交易单号）是硬证据：
     * 号一样一定是同一笔，用来跨通道对账最稳，不用靠金额和时间的运气。
     */
    fun findByExternalId(wallet: Wallet, externalId: String): Txn? {
        val no = externalId.trim()
        if (no.length < 10) return null
        val cursor = helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE external_id = ? LIMIT 1",
            arrayOf(no)
        )
        cursor.use { return if (it.moveToFirst()) it.toTxn() else null }
    }

    /**
     * 邻近查重。带上 kind 是因为「同商户 50 元支付 + 50 元退款」在
     * 3 分钟内金额、钱包、时间全都一样，不带 kind 的话退款会被当成重复直接丢掉，
     * 那笔支出就永远冲不掉了。
     */
    fun findNearDuplicate(
        wallet: Wallet,
        amountCents: Long,
        at: Long,
        windowMs: Long,
        kindDb: String? = null
    ): Txn? {
        val cursor = helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE wallet = ? AND amount_cents = ? AND occurred_at BETWEEN ? AND ? " +
                (if (kindDb != null) "AND kind = ? " else "") +
                "ORDER BY ABS(occurred_at - ?) ASC LIMIT 1",
            if (kindDb != null) {
                arrayOf(wallet.db, amountCents.toString(), (at - windowMs).toString(),
                    (at + windowMs).toString(), kindDb, at.toString())
            } else {
                arrayOf(wallet.db, amountCents.toString(), (at - windowMs).toString(),
                    (at + windowMs).toString(), at.toString())
            }
        )
        cursor.use { return if (it.moveToFirst()) it.toTxn() else null }
    }

    /**
     * 不挑钱包的邻近查重。
     *
     * 淘宝闪购那笔就是这么重复的：支付宝 SDK 的结果页读一次（钱包 = 支付宝），
     * 淘宝内嵌收银台又读一次（页面上没写走哪个渠道，钱包 = 未知），
     * 同一个 159.22、相隔 2 秒，因为钱包名对不上，按钱包查重直接查不到，
     * 于是记成两笔 —— 用户翻流水看到的就是多扣了一倍的钱。
     * 只在「有一边说不清钱包」时才用这个，窗口也短，不会把两笔真消费并掉。
     */
    fun findNearDuplicateAnyWallet(
        amountCents: Long,
        at: Long,
        windowMs: Long,
        kindDb: String? = null
    ): Txn? {
        val cursor = helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE amount_cents = ? AND occurred_at BETWEEN ? AND ? " +
                (if (kindDb != null) "AND kind = ? " else "") +
                "ORDER BY ABS(occurred_at - ?) ASC LIMIT 1",
            if (kindDb != null) {
                arrayOf(amountCents.toString(), (at - windowMs).toString(),
                    (at + windowMs).toString(), kindDb, at.toString())
            } else {
                arrayOf(amountCents.toString(), (at - windowMs).toString(),
                    (at + windowMs).toString(), at.toString())
            }
        )
        cursor.use { return if (it.moveToFirst()) it.toTxn() else null }
    }

    /**
     * 某天里金额完全相同的一批记录。
     *
     * 用在一件很具体的事上：早上用微信付了 5.50，通知只写「微信支付」；
     * 几个小时后用户在微信里点开那笔账单详情，无障碍读到了真商户名。
     * 这时候 20 分钟的判重窗口早关了，要么补名，要么就多记一笔。
     */
    fun findSameAmountBetween(amountCents: Long, from: Long, to: Long, kindDb: String?): List<Txn> {
        val cursor = helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE amount_cents = ? AND occurred_at BETWEEN ? AND ? " +
                (if (kindDb != null) "AND kind = ? " else "") +
                "ORDER BY occurred_at ASC",
            if (kindDb != null) {
                arrayOf(amountCents.toString(), from.toString(), to.toString(), kindDb)
            } else {
                arrayOf(amountCents.toString(), from.toString(), to.toString())
            }
        )
        val out = ArrayList<Txn>()
        cursor.use { while (it.moveToNext()) out.add(it.toTxn()) }
        return out
    }

    /** 账单导入命中通知记录：升级成「已对账」，补上交易单号和更准确的商户名。 */
    fun promoteToMatched(id: Long, externalId: String?, payee: String?, account: String?) {
        val cv = ContentValues().apply {
            put("status", TxnStatus.MATCHED.db)
            if (!externalId.isNullOrBlank()) put("external_id", externalId)
            if (!payee.isNullOrBlank()) put("payee", payee)
            if (!account.isNullOrBlank()) put("account", account)
        }
        helper.writableDatabase.update("txn", cv, "id = ?", arrayOf(id.toString()))
    }

    /** 批量删除。多选删账走这里，一条事务，比逐条 delete 快很多。 */
    fun deleteMany(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            ids.forEach { db.delete("txn", "id = ?", arrayOf(it.toString())) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 只改商户名。银行短信只有「尾号1234消费45元」，事后能从账单/详情页补上真名。 */
    fun updatePayee(id: Long, payee: String, account: String? = null) {
        val cv = ContentValues().apply {
            put("payee", payee)
            if (!account.isNullOrBlank()) put("account", account)
        }
        helper.writableDatabase.update("txn", cv, "id = ?", arrayOf(id.toString()))
    }

    /**
     * 同一笔钱先被通知记下了，之后无障碍又读到完整页面 —— 把那条升级成无障碍的。
     *
     * 通知只有一行文字（微信那条常常只写「微信支付」），无障碍读的是页面本身，
     * 商户名、金额、交易单号都齐全。所以来源、商户、单号、原文一律换成无障碍读到的，
     * 金额不动（金额相同才会走到这里）。
     */
    fun upgradeFromAccessibility(
        id: Long, payee: String?, externalId: String?, raw: String?, account: String?
    ) {
        val cv = ContentValues().apply {
            put("source", Source.ACCESSIBILITY.db)
            if (!payee.isNullOrBlank()) put("payee", payee)
            if (!externalId.isNullOrBlank()) put("external_id", externalId)
            if (!raw.isNullOrBlank()) put("raw_text", raw)
            if (!account.isNullOrBlank()) put("account", account)
        }
        helper.writableDatabase.update("txn", cv, "id = ?", arrayOf(id.toString()))
    }

    /** 只补交易单号。判重时「一边有一边没有」要合并，合并后留的那条必须把单号记住 */
    fun updateExternalId(id: Long, externalId: String) {
        val cv = ContentValues().apply { put("external_id", externalId) }
        helper.writableDatabase.update("txn", cv, "id = ?", arrayOf(id.toString()))
    }

    fun updateCategory(id: Long, categoryId: String, locked: Boolean) {
        val cv = ContentValues().apply {
            put("category_id", categoryId)
            put("category_locked", if (locked) 1 else 0)
            if (Categories.isIncome(categoryId)) {
                put("kind", TxnKind.INCOME.db)
            } else {
                // 从收入改成支出分类时，方向也跟着改回来
                val cur = get(id)
                if (cur != null && cur.kind == TxnKind.INCOME) put("kind", TxnKind.EXPENSE.db)
            }
        }
        helper.writableDatabase.update("txn", cv, "id = ?", arrayOf(id.toString()))
    }

    fun setStatus(id: Long, status: TxnStatus) {
        helper.writableDatabase.update(
            "txn", ContentValues().apply { put("status", status.db) }, "id = ?", arrayOf(id.toString())
        )
    }

    /** 手动指定这笔算日常还是大额（0 恢复成按金额自动判）。 */
    fun setBigClass(id: Long, value: Int) {
        helper.writableDatabase.update(
            "txn", ContentValues().apply { put("big_class", value) }, "id = ?", arrayOf(id.toString())
        )
    }

    fun setKind(id: Long, kind: TxnKind) {
        helper.writableDatabase.update(
            "txn", ContentValues().apply { put("kind", kind.db) }, "id = ?", arrayOf(id.toString())
        )
    }

    /**
     * 改金额。自动记账偶尔会读错一个数字，以前只能删了重记 —— 删了就丢了原来的
     * 分类、商户名和发生时间。
     */
    fun updateAmount(id: Long, cents: Long) {
        helper.writableDatabase.update(
            "txn", ContentValues().apply { put("amount_cents", cents.coerceAtLeast(0)) },
            "id = ?", arrayOf(id.toString())
        )
    }

    /** 撤销删除用：把刚才删掉的那条原样塞回去。内容全保留，id 重新分配。 */
    fun restore(txn: Txn) {
        runCatching { insert(txn.copy(id = 0)) }
    }

    /**
     * 把「还款」类却记成支出的记录改成转账。返回改了几笔。
     * 直接走 SQL：这类记录通常就几条，没必要全表读到内存里再逐条写回去。
     */
    fun reclassifyRepaymentAsTransfer(): Int {
        val db = helper.writableDatabase
        return db.update(
            "txn",
            android.content.ContentValues().apply {
                put("kind", TxnKind.TRANSFER.db)
                put("category_id", "other")
            },
            "kind = ? AND raw_text LIKE ? AND raw_text NOT LIKE ? AND raw_text NOT LIKE ? " +
                "AND raw_text NOT LIKE ? AND raw_text NOT LIKE ?",
            arrayOf(
                TxnKind.EXPENSE.db, "%还款%", "%待还%", "%应还%", "%还款提醒%", "%立即还款%"
            )
        )
    }

    fun delete(id: Long) {
        helper.writableDatabase.delete("txn", "id = ?", arrayOf(id.toString()))
    }

    fun clearAll() {
        helper.writableDatabase.delete("txn", null, null)
    }

    // ---------------- 查询 ----------------

    fun get(id: Long): Txn? {
        helper.readableDatabase.rawQuery("SELECT * FROM txn WHERE id = ?", arrayOf(id.toString())).use {
            return if (it.moveToFirst()) it.toTxn() else null
        }
    }

    fun listAll(): List<Txn> {
        helper.readableDatabase.rawQuery("SELECT * FROM txn ORDER BY occurred_at DESC", null).use {
            return it.toList()
        }
    }

    fun recent(limit: Int = 60): List<Txn> {
        helper.readableDatabase.rawQuery(
            "SELECT * FROM txn ORDER BY occurred_at DESC LIMIT ?", arrayOf(limit.toString())
        ).use { return it.toList() }
    }

    fun listBetween(start: Long, end: Long, onlyAuto: Boolean = false): List<Txn> {
        // 注意：额外条件必须拼在第二个占位符之后，拼在中间会把 SQL 拆坏
        val extra = if (onlyAuto) " AND status = 'auto'" else ""
        helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE occurred_at >= ? AND occurred_at < ?$extra ORDER BY occurred_at DESC",
            arrayOf(start.toString(), end.toString())
        ).use { return it.toList() }
    }

    /**
     * 关键词搜索，跨全部时间。明细页那个搜索框用这个。
     * 商户、备注、原文都匹配；分类的中文名在 UI 层补（category_id 存的是英文 id）。
     */
    /** 按分类取记录，用来重算还挂在「其他」的旧账。 */
    fun listByCategory(categoryId: String, limit: Int = 2000): List<Txn> {
        val cursor = helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE category_id = ? ORDER BY occurred_at DESC LIMIT ?",
            arrayOf(categoryId, limit.toString())
        )
        cursor.use { return it.toList() }
    }

    /** 同一商户的历史记录，用来「改一次、全跟着改」。商户名做包含匹配，退款那笔也能带上。 */
    fun listByPayee(payee: String, excludeId: Long, limit: Int = 200): List<Txn> {
        val key = payee.trim()
        if (key.length < 2) return emptyList()
        val cursor = helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE id != ? AND payee LIKE ? ORDER BY occurred_at DESC LIMIT ?",
            arrayOf(excludeId.toString(), "%$key%", limit.toString())
        )
        cursor.use { return it.toList() }
    }

    fun search(q: String, categoryIds: List<String> = emptyList(), limit: Int = 500): List<Txn> {
        val needle = "%" + q.trim() + "%"
        // 分类名也参与搜索：搜「餐饮」「交通」不该一条都搜不到。
        // 分类是 UI 层显示的名字，库里只有 category_id，所以由调用方把命中的 id 传进来。
        val catClause = if (categoryIds.isEmpty()) {
            ""
        } else {
            " OR category_id IN (" + categoryIds.joinToString(",") { "?" } + ")"
        }
        val args = buildList<Any> {
            add(needle); add(needle); add(needle); add(needle)
            addAll(categoryIds)
        }.toTypedArray()
        helper.readableDatabase.rawQuery(
            """
            SELECT * FROM txn
            WHERE payee LIKE ? OR note LIKE ? OR raw_text LIKE ? OR external_id LIKE ?$catClause
            ORDER BY occurred_at DESC LIMIT $limit
            """.trimIndent(),
            args.map { it.toString() }.toTypedArray()
        ).use { return it.toList() }
    }

    /** 按分类聚合支出，用于统计页环形图和排行榜。退款从同一分类里扣掉，不另算收入。 */
    fun sumByCategory(start: Long, end: Long): List<CategoryTotal> {
        helper.readableDatabase.rawQuery(
            """
            SELECT category_id,
                   SUM(CASE WHEN kind = 'expense' THEN amount_cents ELSE -amount_cents END) AS s,
                   SUM(CASE WHEN kind = 'expense' THEN 1 ELSE 0 END) AS c
            FROM txn
            WHERE occurred_at >= ? AND occurred_at < ? AND kind IN ('expense', 'refund')
            GROUP BY category_id
            HAVING s > 0
            ORDER BY s DESC
            """.trimIndent(),
            arrayOf(start.toString(), end.toString())
        ).use {
            val out = ArrayList<CategoryTotal>()
            while (it.moveToNext()) {
                out.add(CategoryTotal(it.getString(0), it.getLong(1), it.getInt(2)))
            }
            return out
        }
    }

    /** 收入按分类汇总。收入来源可能很多（工资、报销、红包、利息），单独出一张表。 */
    fun sumIncomeByCategory(start: Long, end: Long): List<CategoryTotal> {
        helper.readableDatabase.rawQuery(
            """
            SELECT category_id, SUM(amount_cents) AS s, COUNT(*) AS c
            FROM txn
            WHERE occurred_at >= ? AND occurred_at < ? AND kind = 'income'
            GROUP BY category_id
            HAVING s > 0
            ORDER BY s DESC
            """.trimIndent(),
            arrayOf(start.toString(), end.toString())
        ).use {
            val out = ArrayList<CategoryTotal>()
            while (it.moveToNext()) {
                out.add(CategoryTotal(it.getString(0), it.getLong(1), it.getInt(2)))
            }
            return out
        }
    }

    /** 返回 (支出合计, 收入合计)，单位分。 */
    fun sumByKind(start: Long, end: Long): Pair<Long, Long> {
        helper.readableDatabase.rawQuery(
            """
            SELECT kind, SUM(amount_cents) FROM txn
            WHERE occurred_at >= ? AND occurred_at < ? AND kind != 'transfer'
            GROUP BY kind
            """.trimIndent(),
            arrayOf(start.toString(), end.toString())
        ).use {
            var exp = 0L
            var inc = 0L
            while (it.moveToNext()) {
                when (it.getString(0)) {
                    "expense" -> exp += it.getLong(1)
                    "refund" -> exp -= it.getLong(1)
                    "income" -> inc += it.getLong(1)
                }
            }
            return exp to inc
        }
    }

    /** 每日支出，返回「日 -> 分」。退款当天记成负数，曲线才对得上。 */
    fun dailyExpense(start: Long, end: Long): Map<Int, Long> {
        helper.readableDatabase.rawQuery(
            "SELECT occurred_at, amount_cents, kind FROM txn WHERE occurred_at >= ? AND occurred_at < ? AND kind IN ('expense', 'refund')",
            arrayOf(start.toString(), end.toString())
        ).use {
            val map = HashMap<Int, Long>()
            while (it.moveToNext()) {
                val d = Dates.dayIndex(it.getLong(0))
                val v = if (it.getString(2) == "refund") -it.getLong(1) else it.getLong(1)
                map[d] = (map[d] ?: 0L) + v
            }
            return map
        }
    }

    /**
     * 退款该算到哪个分类？找 90 天内同商户最近的一笔支出，沿用它的分类。
     * 找不到返回 null，调用方会挂到「其他」。
     */
    /**
     * 退款挂回哪笔支出。
     * 同商户反复消费时，只按「最近一笔」会挂错：1 月吃 100、2 月吃 200，
     * 2 月退的是 1 月那 100，却会被挂到 2 月那笔。
     * 所以金额能对上时优先按金额找。
     */
    fun findRefundTarget(payee: String, amountCents: Long?, at: Long): Txn? {
        if (payee.isBlank()) return null
        val from = at - 90L * 24 * 60 * 60 * 1000
        if (amountCents != null) {
            helper.readableDatabase.rawQuery(
                "SELECT * FROM txn WHERE kind = 'expense' AND occurred_at BETWEEN ? AND ? " +
                    "AND payee LIKE ? AND amount_cents = ? ORDER BY occurred_at DESC LIMIT 1",
                arrayOf(from.toString(), at.toString(), "%$payee%", amountCents.toString())
            ).use { if (it.moveToFirst()) return it.toTxn() }
        }
        helper.readableDatabase.rawQuery(
            "SELECT * FROM txn WHERE kind = 'expense' AND occurred_at BETWEEN ? AND ? AND payee LIKE ? " +
                "ORDER BY occurred_at DESC LIMIT 1",
            arrayOf(from.toString(), at.toString(), "%$payee%")
        ).use { if (it.moveToFirst()) return it.toTxn() }
        return null
    }

    /**
     * 按月聚合支出（退款同样记负），key 形如 "2026-01"。
     * 年视图那 12 根柱子用的就是它。
     */
    fun monthlyExpense(start: Long, end: Long): Map<String, Long> {
        helper.readableDatabase.rawQuery(
            "SELECT occurred_at, amount_cents, kind FROM txn " +
                "WHERE occurred_at >= ? AND occurred_at < ? AND kind IN ('expense', 'refund')",
            arrayOf(start.toString(), end.toString())
        ).use {
            val map = HashMap<String, Long>()
            while (it.moveToNext()) {
                val k = Dates.monthOf(it.getLong(0))
                val v = if (it.getString(2) == "refund") -it.getLong(1) else it.getLong(1)
                map[k] = (map[k] ?: 0L) + v
            }
            return map
        }
    }

    fun countBySource(start: Long, end: Long): Map<Source, Int> {
        helper.readableDatabase.rawQuery(
            "SELECT source, COUNT(*) FROM txn WHERE occurred_at >= ? AND occurred_at < ? GROUP BY source",
            arrayOf(start.toString(), end.toString())
        ).use {
            val m = HashMap<Source, Int>()
            while (it.moveToNext()) m[Source.from(it.getString(0))] = it.getInt(1)
            return m
        }
    }

    fun countAuto(): Int {
        helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM txn WHERE status = 'auto'", null).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    /** 备份恢复时用：同指纹的记录已经存在就跳过，避免把账翻倍。 */
    fun existsFingerprint(fp: String): Boolean {
        if (fp.isBlank()) return false
        helper.readableDatabase.rawQuery(
            "SELECT 1 FROM txn WHERE fingerprint = ? LIMIT 1", arrayOf(fp)
        ).use { return it.moveToFirst() }
    }

    // ---------------- 学习规则 ----------------

    fun rules(): List<LearnedRule> {
        helper.readableDatabase.rawQuery(
            "SELECT * FROM rule ORDER BY hit_count DESC, updated_at DESC", null
        ).use {
            val out = ArrayList<LearnedRule>()
            while (it.moveToNext()) {
                out.add(
                    LearnedRule(
                        id = it.getLong(it.getColumnIndexOrThrow("id")),
                        pattern = it.getString(it.getColumnIndexOrThrow("pattern")),
                        categoryId = it.getString(it.getColumnIndexOrThrow("category_id")),
                        kind = it.getString(it.getColumnIndexOrThrow("kind"))?.let { k -> TxnKind.from(k) },
                        hitCount = it.getInt(it.getColumnIndexOrThrow("hit_count")),
                        updatedAt = it.getLong(it.getColumnIndexOrThrow("updated_at"))
                    )
                )
            }
            return out
        }
    }

    /** 同样的说法再教一次就覆盖分类，并把命中次数 +1。 */
    fun upsertRule(pattern: String, categoryId: String, kind: TxnKind? = null) {
        val p = pattern.trim()
        if (p.isEmpty() || p.length > 24) return
        val cv = ContentValues().apply {
            put("pattern", p)
            put("category_id", categoryId)
            put("kind", kind?.db)
            put("updated_at", System.currentTimeMillis())
        }
        val existing = helper.writableDatabase.rawQuery("SELECT id, hit_count FROM rule WHERE pattern = ?", arrayOf(p))
        existing.use {
            if (it.moveToFirst()) {
                cv.put("hit_count", it.getInt(1) + 1)
                helper.writableDatabase.update("rule", cv, "id = ?", arrayOf(it.getLong(0).toString()))
                return
            }
        }
        cv.put("hit_count", 1)
        helper.writableDatabase.insert("rule", null, cv)
    }

    fun deleteRule(id: Long) {
        helper.writableDatabase.delete("rule", "id = ?", arrayOf(id.toString()))
    }

    fun clearRules() {
        helper.writableDatabase.delete("rule", null, null)
    }

    // ---------------- 游标转换 ----------------

    private fun Cursor.toTxn(): Txn = Txn(
        id = getLong(getColumnIndexOrThrow("id")),
        amountCents = getLong(getColumnIndexOrThrow("amount_cents")),
        kind = TxnKind.from(getString(getColumnIndexOrThrow("kind"))),
        categoryId = getString(getColumnIndexOrThrow("category_id")),
        wallet = Wallet.from(getString(getColumnIndexOrThrow("wallet"))),
        payee = getString(getColumnIndexOrThrow("payee")),
        note = getString(getColumnIndexOrThrow("note")),
        occurredAt = getLong(getColumnIndexOrThrow("occurred_at")),
        source = Source.from(getString(getColumnIndexOrThrow("source"))),
        status = TxnStatus.from(getString(getColumnIndexOrThrow("status"))),
        rawText = getString(getColumnIndexOrThrow("raw_text")) ?: "",
        externalId = getString(getColumnIndexOrThrow("external_id")),
        categoryLocked = getInt(getColumnIndexOrThrow("category_locked")) == 1,
        account = getString(getColumnIndexOrThrow("account")) ?: "",
        fingerprint = getString(getColumnIndexOrThrow("fingerprint")) ?: "",
        bigClass = getInt(getColumnIndexOrThrow("big_class"))
    )

    private fun Cursor.toList(): List<Txn> {
        val out = ArrayList<Txn>(count)
        while (moveToNext()) out.add(toTxn())
        return out
    }
}
