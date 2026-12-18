package com.dingzhang.app.data

import android.content.ContentValues

/**
 * 一条没认出来的银行提醒原文。
 *
 * 存在的理由：解析失败以前是「静默丢弃」，用户只知道钱花了、账没记上，
 * 连它到底写了什么都不知道。现在原文先落库，「未识别」页能看见原文，
 * 没用的删掉、真花了的照着自己记一笔。
 */
data class AlertItem(
    val id: Long = 0,
    /** 发通知的包名。同一个「宁波银行」公众号和 App 推送靠它区分 */
    val pkg: String = "",
    /** 银行名 / 公众号名，给用户看的 */
    val sender: String = "",
    val title: String = "",
    val body: String = "",
    val postedAt: Long = 0,
    /** 解析成功过没有。成功的那条不进「未识别」，只留作依据 */
    val parsed: Boolean = false,
    /** 解析出来的金额（分），没读出来是 0 */
    val amountCents: Long = 0,
    val payee: String = "",
    /** TxnKind.db，没判出方向就是空 */
    val kindDb: String = "",
    val reason: String = ""
)

class AlertDao(private val helper: DbHelper) {

    fun insert(a: AlertItem): Long {
        val cv = ContentValues().apply {
            put("pkg", a.pkg)
            put("sender", a.sender)
            put("title", a.title)
            put("body", a.body)
            put("posted_at", a.postedAt)
            put("parsed", if (a.parsed) 1 else 0)
            put("amount_cents", a.amountCents)
            put("payee", a.payee)
            put("kind", a.kindDb)
            put("reason", a.reason)
        }
        return runCatching { helper.writableDatabase.insert("alert", null, cv) }.getOrDefault(-1L)
    }

    fun countUnhandled(): Int = runCatching {
        helper.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM alert WHERE parsed = 0", null
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }.getOrDefault(0)

    fun listUnhandled(limit: Int = 60): List<AlertItem> = runCatching {
        helper.readableDatabase.rawQuery(
            "SELECT id,pkg,sender,title,body,posted_at,parsed,amount_cents,payee,kind,reason " +
                "FROM alert WHERE parsed = 0 ORDER BY posted_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            val out = ArrayList<AlertItem>(c.count)
            while (c.moveToNext()) {
                out.add(
                    AlertItem(
                        id = c.getLong(0),
                        pkg = c.getString(1),
                        sender = c.getString(2),
                        title = c.getString(3),
                        body = c.getString(4),
                        postedAt = c.getLong(5),
                        parsed = c.getInt(6) == 1,
                        amountCents = c.getLong(7),
                        payee = c.getString(8),
                        kindDb = c.getString(9),
                        reason = c.getString(10)
                    )
                )
            }
            out
        }
    }.getOrDefault(emptyList())

    fun delete(id: Long) {
        runCatching { helper.writableDatabase.delete("alert", "id = ?", arrayOf(id.toString())) }
    }

    fun deleteMany(ids: List<Long>) {
        if (ids.isEmpty()) return
        val marks = ids.joinToString(",") { "?" }
        runCatching {
            helper.writableDatabase.delete("alert", "id IN ($marks)", ids.map { it.toString() }.toTypedArray())
        }
    }

    /** 只留最近这些条，别让收件箱变成无底洞 */
    fun prune(keep: Int = 150) {
        runCatching {
            helper.writableDatabase.execSQL(
                "DELETE FROM alert WHERE id NOT IN (SELECT id FROM alert ORDER BY posted_at DESC LIMIT $keep)"
            )
        }
    }
}
