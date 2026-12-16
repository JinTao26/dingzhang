package com.dingzhang.app.core.model

import android.util.Log
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale

/**
 * 金额一律以「分」为单位的 Long 存储和计算，避免 0.1 + 0.2 这类浮点误差。
 * 只在渲染和用户输入时转成字符串。
 */
object Money {

    fun parseToCents(raw: String?): Long? {
        if (raw == null) return null
        var s = raw.trim()
            .replace("¥", "").replace("￥", "")
            .replace(",", "").replace("元", "")
            .replace(" ", "")
            .replace("RMB", "", ignoreCase = true)
        if (s.isEmpty()) return null
        // 处理「12.345.678」这类脏数据
        if (s.count { it == '.' } > 1) return null
        val bd = try {
            BigDecimal(s)
        } catch (e: NumberFormatException) {
            return null
        }
        if (bd.signum() < 0) return null
        return bd.setScale(2, RoundingMode.HALF_UP)
            .multiply(BigDecimal(100))
            .toLong()
    }

    /** 25 -> "25.00"，1234.5 -> "1,234.50" */
    fun yuan(cents: Long): String {
        val v = BigDecimal.valueOf(cents).divide(BigDecimal(100))
        val f = java.text.DecimalFormat("#,##0.00")
        return f.format(v)
    }

    /**
     * 界面上给人看的金额。规则：
     * - 没小数就不硬补 .00，有几分就写几分；
     * - 上万直接换成「万」，上亿换成「亿」，最多留一位小数 ——
     *   免得一长串数字把一行挤爆，也免得一行里几千和十万一样长。
     */
    fun short(cents: Long): String {
        val abs = kotlin.math.abs(cents)
        return when {
            abs >= 10_000_000_000L -> trim1(cents / 10_000_000_000.0) + "亿"
            abs >= 1_000_000L -> trim1(cents / 1_000_000.0) + "万"
            else -> wholeYuan(cents)
        }
    }

    /** 12.0 -> "12"；12.35 -> "12.4" */
    private fun trim1(v: Double): String {
        val b = BigDecimal.valueOf(v)
            .setScale(1, RoundingMode.HALF_UP)
            .stripTrailingZeros()
        return b.toPlainString()
    }

    /** 千分位整元；真有零头才带小数，且不吃掉 .5 这类常见值 */
    private fun wholeYuan(cents: Long): String {
        val neg = cents < 0
        val abs = kotlin.math.abs(cents)
        val yuanPart = java.text.DecimalFormat("#,##0").format(abs / 100)
        val fen = abs % 100
        val body = when {
            fen == 0L -> yuanPart
            fen % 10 == 0L -> "$yuanPart.${fen / 10}"
            else -> "$yuanPart.${fen.toString().padStart(2, '0')}"
        }
        return if (neg) "-$body" else body
    }

    /** 带正负号，用于列表右侧 */
    fun signed(cents: Long, kind: TxnKind): String = when (kind) {
        TxnKind.EXPENSE -> "-" + short(cents)
        TxnKind.INCOME -> "+" + short(cents)
        TxnKind.TRANSFER -> short(cents)
        // 退款用负号：它减的是支出，不是加的收入
        TxnKind.REFUND -> "-" + short(cents)
    }
}

object Dates {

    /**
     * 这几个日期格式是单例，会被 UI 和后台记账线程同时用。
     * SimpleDateFormat 不是线程安全的：两个线程同时 format 会互相污染 Calendar，
     * 偶发的「日期串成 xxxx-xx-xxTxx:xx」或空指针崩溃就是它。
     * DateTimeFormatter 不可变、线程安全，输出格式与原来完全一致。
     */
    private val zone: ZoneId = ZoneId.systemDefault()
    private val dayFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm")
    private val fullFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val monthFmt = DateTimeFormatter.ofPattern("yyyy-MM")

    private fun fmt(f: DateTimeFormatter, ts: Long): String =
        f.format(Instant.ofEpochMilli(ts).atZone(zone))

    val weekNames = arrayOf("日", "一", "二", "三", "四", "五", "六")

    fun dayOf(ts: Long): String = fmt(dayFmt, ts)
    fun monthOf(ts: Long): String = fmt(monthFmt, ts)
    fun timeOf(ts: Long): String = fmt(timeFmt, ts)
    fun fullOf(ts: Long): String = fmt(fullFmt, ts)

    fun weekdayOf(ts: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = ts }
        return "周" + weekNames[c.get(Calendar.DAY_OF_WEEK) - 1]
    }

    fun startOfDay(ts: Long): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = ts
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        return c.timeInMillis
    }

    fun startOfMonth(ts: Long): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = ts
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        return c.timeInMillis
    }

    fun daysInMonth(ts: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = ts }
        return c.getActualMaximum(Calendar.DAY_OF_MONTH)
    }

    fun dayIndex(ts: Long): Int {
        val c = Calendar.getInstance().apply { timeInMillis = ts }
        return c.get(Calendar.DAY_OF_MONTH)
    }

    /** 解析账单里的各种时间写法：2024-11-05 12:33:10 / 2024/11/5 12:33 / 2024-11-05 */
    fun parseBillTime(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        // 各家导出的时间写法太多，先归一化再按几个格式试。
        // 归一化做不好，整张账单会一行都解析不出来 —— 表面上就是「这个文件里没有可导入的交易」。
        var normalized = raw.trim()
            .replace("\u00a0", " ")
            .replace("T", " ")                    // ISO：2026-11-01T12:34:56
            .replace(Regex("(\\d{2}:\\d{2}:\\d{2})\\.\\d+"), "$1")  // 去毫秒
            .replace("年", "-").replace("月", "-").replace("日", " ")      // 2026年11月1日
            .replace("/", "-")                    // 2026/11/01
            .replace(".", "-")                    // 2026.11.01（vivo 账单的写法）
            .replace(Regex("-+"), "-")
            .replace(Regex("\\s+"), " ")
            .trim()
        val patterns = listOf(
            "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd",
            "yyyy-M-d HH:mm:ss", "yyyy-M-d HH:mm", "yyyy-M-d",
            "yyyy-MM-dd HH:mm:ss.SSS"
        )
        for (p in patterns) {
            try {
                val sdf = SimpleDateFormat(p, Locale.CHINA).apply { isLenient = true }
                // 必须把整串消费完才算匹配上。
                // 否则 "2026-1-5 12:00:00" 会被 "yyyy-MM-dd HH:mm:ss" 只吃掉前面的日期，
                // 时间被悄悄丢掉，后面的去重窗口就全判错了。
                val pos = java.text.ParsePosition(0)
                val d = sdf.parse(normalized, pos)
                if (d != null && pos.index >= normalized.length) return d.time
            } catch (e: Exception) {
                // 换下一个格式
            }
        }
        Log.w("Dates", "无法解析时间: $raw")
        return null
    }

    /** 给「今天/昨天/前天」这种人话用 */
    fun relativeLabel(ts: Long): String {
        val t = System.currentTimeMillis()
        val diff = (startOfDay(t) - startOfDay(ts)) / 86_400_000L
        return when (diff) {
            0L -> "今天"
            1L -> "昨天"
            2L -> "前天"
            in 3L..6L -> "${diff}天前"
            else -> dayOf(ts).substring(5).replace("-", ".")
        }
    }
}
