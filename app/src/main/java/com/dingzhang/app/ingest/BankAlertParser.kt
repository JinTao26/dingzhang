package com.dingzhang.app.ingest

import com.dingzhang.app.core.model.Money
import com.dingzhang.app.core.model.Source
import com.dingzhang.app.core.model.TxnKind
import com.dingzhang.app.core.model.Wallet
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 银行动账提醒 → 一笔账。
 *
 * 两个来源共用这一套规则：手机银行 App 的动账推送、银行公众号的微信提醒
 * （短信通道早已下线）。它们说的是同一件事，没必要写两份解析器，
 * 措辞差异靠同一张动词表兜。
 *
 * 这条通道存在的唯一理由：工资到账、线下刷卡、银行间转账根本不经过微信支付宝，
 * 另外几条通道一条都看不见。
 *
 * 规则保守：认不出方向就丢掉，宁可漏一笔也不要把工资记成支出。
 * 余额、完整卡号一律不入库，只留尾号后四位。
 */
object BankAlertParser {

    private val bankSign = Regex("""【(.+?)】""")
    private val amountRe = Regex("""([0-9][0-9,]{0,12}(?:\.[0-9]{1,2})?)\s*[元圆]""")
    /** 有的银行不写「元」，直接「¥1.48」。没有这一条，整类都认不出 */
    private val amountYenRe = Regex("""(?:¥|￥)\s*([0-9][0-9,]{0,12}(?:\.[0-9]{1,2})?)""")
    /**
     * 宁波银行写「交易金额 人民币2.00」—— 既没有「元」也没有「¥」，
     * 上面两个正则一个都匹配不上，整条动账直接 return null。
     * 这是这条银行通道「从来没成功过」的最主要原因。
     */
    private val amountRmbRe = Regex("""人民币\s*([-+]?\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?)""")
    /**
     * 宁波银行公众号把币种写在数字后面：「收入(转账)8980.88人民币」。
     * 上面几条要么要「元」、要么币种在前，于是 8980 的入账被判成「没读到金额」。
     */
    private val amountRmbSuffixRe = Regex("""([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*人民币""")
    /**
     * 只写「+5,000.00」的写法：既没有「元」，也没有币种。
     * 必须带方向号才认，否则日期、尾号、流水号全会撞进来。
     */
    private val amountSignedRe =
        Regex("""([-+])\s*(?:¥|￥)?\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s*(?:元|圆)""")
    /** 「+5,000.00」连「元」都不写：带两位小数就够可信了 */
    private val amountSignedDecimalRe =
        Regex("""([-+])\s*(?:¥|￥)?\s*([0-9][0-9,]*\.[0-9]{2})""")
    /** 「交易金额 人民币2.00」这种标签紧跟金额的写法最准，优先用 */
    private val amountLabelRe = Regex("""(?:交易金额|发生金额|金额)\s*[:：]?\s*(?:人民币)?\s*([-+]?\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?)""")
    private val tailRe = Regex("""(?:尾号|卡号末四位|卡号后四位|账户末四位)[：:\s]*(\d{4})""")
    /**
     * 「交易对象 驴充充」「商户名称：XX」—— 冒号可有可无。
     * 宁波银行的卡片根本不写冒号，老正则要求 [：:] 必须存在，整段商户名全抓不到。
     */
    private val merchantRe = Regex("""(?:商户|商户名称|交易场所|收款方|交易对象)[：:]?\s*([^，,。；;、\s¥]+)""")
    private val balanceCut = Regex("""(?:余额|可用余额|账户余额)""")
    private val longDigits = Regex("""\d{9,}""")
    private val dateTimeRe = Regex("""(\d{1,2})月(\d{1,2})日\s*(\d{1,2})[:：](\d{2})""")
    private val dateOnlyRe = Regex("""(\d{1,2})月(\d{1,2})日""")

    /**
     * 这些提醒不是「钱真的动了」：账单、额度、验证码、活动。
     * 不排掉的话，「您9月账单应还2000元」会被记成一笔 2000 的消费。
     */
    private val notTxn = listOf(
        "应还", "待还", "还款日", "账单日", "账单已出", "额度", "验证码", "请于", "即将",
        "剩余可用", "可用额度不足", "累计积分", "优惠券", "推送通知已关闭", "退订",
        // 「活动」原来是单字一刀切，可银行动账提醒的尾巴上常常挂着「参与活动享立减」，
        // 真金白银的扣款也跟着被砍。收窄成三个明确的营销说法
        "限时活动", "活动规则", "活动详情", "活动期间",
        // 营销券/红包/有礼：真动账提醒不会写这些。漏掉的两条就是
        // 「3.00 元券到账」「88 元消费红包」被记成了入账/消费。
        "券", "红包", "有礼", "有奖", "先到先得", "特邀", "限时", "会员", "月卡",
        "低至", "福利", "抽奖", "领奖", "邀请", "详询", "拒收", "回复R", "回复T",
        "忽略", "链接", "http"
        // 「点击」不单列：真动账提醒的尾巴常写「点击查看详情/点击可查看详情」，
        // 按这个动词整条否决，2000.00 这类支出就被一起误杀。营销入口靠「链接/http」
        // 和上面那些实词（券、红包、领奖、邀请…）挡，不靠这个动词。
    )

    private val incomeWords = listOf(
        "工资", "入账", "收入", "存入", "转入", "到账", "汇入", "返现", "奖励",
        // 转账进来常写成「来账」「代发」「结息」，一个都不在上面那张表里，
        // 结果就是钱到了账、App 一声不吭
        "来账", "代发", "利息", "结息", "分红", "退税"
    )
    private val expenseWords = listOf("消费", "支出", "扣款", "转出", "取现", "付款", "还款", "代扣", "缴费", "转给")
    /** 还款类：关键词命中就当资金转移，别当消费 */
    private val repayWords = listOf("信用卡还款", "自动还款", "还款", "已还清", "结清")

    private val refundWords = listOf("退款", "退回", "冲正", "撤销")
    private val bankHints = listOf("银行", "储蓄卡", "储蓄账户", "信用卡", "借记卡", "账户")

    /**
     * 这段文字像不像一条银行动账提醒。
     *
     * 通知监听服务拿它做两件事：一是别让银行通知被「正文必须有『元』」那道粗筛挡在门外
     * （宁波银行写的是「¥1.48」，没有那个「元」字）；二是没认出时能留一行记录，
     * 让人知道这条通知确实到过。
     */
    fun looksLikeBank(body: String): Boolean {
        if (body.isBlank()) return false
        if (!bankHints.any { body.contains(it) }) return false
        // 截前 80 字只做一次：原先写在 any{} 里，四十来个否决词就要切四十来次子串
        val head = body.take(80)
        if (notTxn.any { head.contains(it) }) return false
        return true
    }

    /**
     * @param source App 推送 / 公众号提醒都传 [Source.NOTIFICATION]。
     */
    fun parse(body: String, at: Long, source: Source = Source.NOTIFICATION): Captured? {
        val flat = body.replace('\n', ' ').replace('\r', ' ').trim()
        if (flat.isBlank()) return null
        if (!bankHints.any { flat.contains(it) }) return null
        // 只看前 80 个字。银行通知末尾爱挂一句营销语（「详情见网点活动」「退订回T」），
        // 全文匹配的话，正文再准也会被这条尾巴整条毙掉。
        val head80 = flat.take(80)
        if (notTxn.any { head80.contains(it) }) return null

        // 「余额 12345.67 元」在后面，不切掉会把余额当成交易金额
        val cutAt = balanceCut.find(flat)?.range?.first ?: flat.length
        val head = flat.substring(0, cutAt)

        var amountText = amountLabelRe.find(head)?.groupValues?.get(1)
            ?: amountRe.find(head)?.groupValues?.get(1)
            ?: amountYenRe.find(head)?.groupValues?.get(1)
            ?: amountRmbRe.find(head)?.groupValues?.get(1)
            ?: amountRmbSuffixRe.find(head)?.groupValues?.get(1)

        var sign: Char? = null
        if (amountText == null) {
            // 只写「+5,000.00」的那种
            val m = amountSignedRe.find(head) ?: amountSignedDecimalRe.find(head)
            if (m != null) {
                sign = m.groupValues[1].firstOrNull()
                amountText = m.groupValues[2]
            }
        }
        val rawAmount = amountText ?: return null
        val trimmed = rawAmount.trim()
        if (sign == null) sign = trimmed.firstOrNull()?.takeIf { it == '+' || it == '-' }
        // 符号是方向，不是金额：以前把带号的整串直接丢给 Money.parseToCents，
        // 它碰到负号判非法返回 null，整条动账就没了 ——
        // 「人民币-1.48」的退款、写成「-500」的转出，全栽在这一步。
        val cents = Money.parseToCents(
            trimmed.replace(" ", "").removePrefix("+").removePrefix("-")
        ) ?: return null
        if (cents <= 0) return null

        val kind = when {
            // 退款要排在「到账 / 入账」前面，「退款到账」否则会被算成收入
            refundWords.any { head.contains(it) } -> TxnKind.REFUND
            // 还信用卡：钱从储蓄卡挪去还账，不是新花出去的一笔，
            // 记成支出的话，刷卡那天已经记过一次，这里又记一次
            repayWords.any { head.contains(it) } -> TxnKind.TRANSFER
            head.contains("工资") || head.contains("薪") -> TxnKind.INCOME
            incomeWords.any { head.contains(it) } -> TxnKind.INCOME
            expenseWords.any { head.contains(it) } -> TxnKind.EXPENSE
            // 「收到张三转账5000元」：只有「转账」两个字，方向写在「收到」里
            head.contains("收到") &&
                (head.contains("转账") || head.contains("转帐") || head.contains("汇款")) -> TxnKind.INCOME
            // 文字里看不出方向的，信银行自己给的符号
            sign == '+' -> TxnKind.INCOME
            sign == '-' -> TxnKind.EXPENSE
            else -> return null
        }

        val bank = bankSign.find(flat)?.groupValues?.get(1)?.trim().orEmpty()
        val tail = tailRe.find(flat)?.groupValues?.get(1).orEmpty()
        val merchant = merchantRe.find(flat)?.groupValues?.get(1)?.trim().orEmpty()

        val account = buildString {
            if (bank.isNotEmpty()) append(bank)
            if (tail.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append("尾号").append(tail)
            }
        }

        val payee = when {
            merchant.isNotEmpty() -> merchant
            head.contains("工资") || head.contains("薪") -> "工资"
            bank.isNotEmpty() && kind == TxnKind.INCOME -> "$bank 入账"
            bank.isNotEmpty() && kind == TxnKind.REFUND -> "$bank 退款"
            bank.isNotEmpty() -> "$bank 消费"
            kind == TxnKind.INCOME -> "银行入账"
            kind == TxnKind.REFUND -> "银行退款"
            else -> "银行卡消费"
        }

        return Captured(
            amountCents = cents,
            wallet = Wallet.BANK,
            payee = payee,
            source = source,
            occurredAt = timeOf(flat, at),
            note = bank.ifEmpty { "银行提醒" },
            raw = sanitize(flat),
            account = account,
            kindHint = kind
        )
    }

    /**
     * 提醒里写的交易时间比「收到的时间」准得多 —— 补发的、延迟的提醒尤其明显。
     * 只给月和日，年份按「不晚于现在」倒推（12月的提醒在次年1月补发也能对上）。
     */
    private fun timeOf(flat: String, fallback: Long): Long {
        val withTime = dateTimeRe.find(flat)
        val withDate = dateOnlyRe.find(flat)
        val month: Int
        val day: Int
        val hour: Int
        val minute: Int
        if (withTime != null) {
            month = withTime.groupValues[1].toIntOrNull() ?: return fallback
            day = withTime.groupValues[2].toIntOrNull() ?: return fallback
            hour = withTime.groupValues[3].toIntOrNull() ?: return fallback
            minute = withTime.groupValues[4].toIntOrNull() ?: return fallback
        } else if (withDate != null) {
            month = withDate.groupValues[1].toIntOrNull() ?: return fallback
            day = withDate.groupValues[2].toIntOrNull() ?: return fallback
            hour = 12
            minute = 0
        } else {
            return fallback
        }

        return try {
            val now = LocalDateTime.now()
            var dt = LocalDateTime.of(now.year, month, day, hour, minute)
            if (dt.isAfter(now.plusDays(1))) dt = LocalDateTime.of(now.year - 1, month, day, hour, minute)
            dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (e: Exception) {
            fallback
        }
    }

    /** 完整卡号、账号一律打码，原文只留前 80 字。 */
    private fun sanitize(text: String): String =
        longDigits.replace(text, "****").take(80)
}
