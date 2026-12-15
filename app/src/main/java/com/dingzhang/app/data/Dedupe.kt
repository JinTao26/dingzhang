package com.dingzhang.app.data

import com.dingzhang.app.core.model.Source
import com.dingzhang.app.core.model.Txn
import com.dingzhang.app.core.model.TxnKind
import com.dingzhang.app.ingest.IngestPipeline
import kotlin.math.abs

/**
 * 事后去重。
 *
 * 入库那一道判重只能按「当时手里有什么」来判，总有漏网：
 * 支付宝的结果页没印金额、详情页印了；无障碍读一次、通知又记一次；
 * 两次中间隔了几分钟，任何在线窗口都盖不住。用户翻流水看到的就是「又多了一笔」。
 *
 * 所以再加一道兜底：入库之后回头扫一遍，把「同金额、同方向、时间挨着、
 * 商户名对得上」的成对记录找出来，合并成一条。
 *
 * 不静默删：扫出来先在界面上列清楚（哪两笔、多少钱、隔多久），
 * 用户点一下才合并 —— 账目的事，"帮你猜"比"让你看"更容易出事。
 */
object Dedupe {

    /** 两条记录隔多久还算同一笔。太短会漏，太长会把「一上午买两次咖啡」并掉 */
    private const val PAIR_WINDOW_MS = 10 * 60 * 1000L

    /** 一对疑似重复。keep 是留下的那条，drop 是被并掉的那条 */
    data class Duo(val keep: Txn, val drop: Txn, val gapMin: Long)

    /**
     * 扫最近 [days] 天。
     * @return 候选对，按时间倒序
     */
    fun scan(days: Int = 30): List<Duo> {
        val dao = IngestPipeline.dao ?: return emptyList()
        val now = System.currentTimeMillis()
        val from = now - days * 86_400_000L
        val all = runCatching { dao.listBetween(from, now + 86_400_000L) }.getOrDefault(emptyList())
        if (all.isEmpty()) return emptyList()

        // 金额 + 方向完全一样才可能是同一笔。分桶之后只在桶内比较，几十条流水基本不费时间
        val buckets = all.groupBy { it.kind.db + "|" + it.amountCents }
        val out = ArrayList<Duo>()
        val used = HashSet<Long>()

        for ((_, list) in buckets) {
            if (list.size < 2) continue
            val sorted = list.sortedBy { it.occurredAt }
            for (i in sorted.indices) {
                val a = sorted[i]
                if (a.id in used) continue
                for (j in i + 1 until sorted.size) {
                    val b = sorted[j]
                    val gap = abs(b.occurredAt - a.occurredAt)
                    if (gap > PAIR_WINDOW_MS) break
                    if (b.id in used) continue
                    if (!sameThing(a, b)) continue
                    val keep = pickKeep(a, b)
                    val drop = if (keep.id == a.id) b else a
                    out.add(Duo(keep, drop, gap / 60_000L))
                    used.add(a.id)
                    used.add(b.id)
                    break
                }
            }
        }
        return out.sortedByDescending { it.keep.occurredAt }
    }

    /** 这两条说的是不是同一件事。名字对不上就不碰，宁可留着让人自己看 */
    private fun sameThing(a: Txn, b: Txn): Boolean {
        // 两份官方账单里各有一笔同价，那是真的两笔，别动
        if (a.source == Source.BILL_IMPORT && b.source == Source.BILL_IMPORT) return false
        // 用户手动记的那笔不动：手记的东西不能说删就删
        if (a.source == Source.MANUAL || b.source == Source.MANUAL) return false
        // 同一个单号一定是同一笔；不同单号说明是两笔，不能被金额骗了
        val ea = a.externalId
        val eb = b.externalId
        if (ea != null && eb != null) return ea == eb

        val pa = a.payee.trim()
        val pb = b.payee.trim()
        if (pa == pb && pa.isNotEmpty()) return true
        if (IngestPipeline.looksGenericPayee(pa) || IngestPipeline.looksGenericPayee(pb)) return true
        // 「淘宝」与「淘宝平台商户」这类包含关系，也算同一家
        if (pa.isNotEmpty() && pb.isNotEmpty() && (pa.contains(pb) || pb.contains(pa))) return true
        return false
    }

    /** 留信息更全的那条：有单号 > 不是泛称 > 时间更早 */
    private fun pickKeep(a: Txn, b: Txn): Txn = when {
        (a.externalId != null) != (b.externalId != null) ->
            if (a.externalId != null) a else b
        IngestPipeline.looksGenericPayee(a.payee) != IngestPipeline.looksGenericPayee(b.payee) ->
            if (IngestPipeline.looksGenericPayee(a.payee)) b else a
        else -> if (a.occurredAt <= b.occurredAt) a else b
    }

    /**
     * 执行合并。[duos] 传 scan 的结果（用户确认过的那一批）。
     * @return 实际合并掉几条
     */
    fun merge(duos: List<Duo>): Int {
        val dao = IngestPipeline.dao ?: return 0
        var n = 0
        for (d in duos) {
            // 先把被删那条上有用的东西搬到留下的这条上，再删
            val keep = d.keep
            val drop = d.drop
            if (keep.externalId == null && drop.externalId != null) {
                dao.updateExternalId(keep.id, drop.externalId)
            }
            if (IngestPipeline.looksGenericPayee(keep.payee) && !IngestPipeline.looksGenericPayee(drop.payee)) {
                dao.updatePayee(keep.id, drop.payee, drop.account.ifBlank { null })
            } else if (keep.account.isBlank() && drop.account.isNotBlank()) {
                dao.updatePayee(keep.id, keep.payee, drop.account)
            }
            dao.delete(drop.id)
            n++
        }
        return n
    }

    /** 给界面看的一句话摘要 */
    fun describe(d: Duo): String {
        val money = com.dingzhang.app.core.model.Money.yuan(d.keep.amountCents)
        val kindText = if (d.keep.kind == TxnKind.INCOME) "收入" else "支出"
        val who = if (d.keep.payee == d.drop.payee) d.keep.payee
        else d.keep.payee + " / " + d.drop.payee
        return "$kindText $money · $who · 隔 ${d.gapMin} 分钟"
    }
}
