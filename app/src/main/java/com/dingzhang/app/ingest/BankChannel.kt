package com.dingzhang.app.ingest

import android.content.Context

/**
 * 「这条通知是不是银行那头来的」。
 *
 * 以前靠正文里有没有「银行 / 储蓄卡 / 账户」来判断，宁波银行那种标题只写
 * 「动账提醒」的推送在第一步就被整条丢掉，连日志都不留。
 * 银行 App 是谁，系统自己知道：读它的应用名就够了，不用猜包名。
 * 微信里的银行公众号没有应用名可用，只能看标题（「宁波银行」「招商银行信用卡」）。
 *
 * 参考的同类实现是包名白名单（Folio / PennyWise 的 allowedPackages）：
 * 白名单内不看正文特征，直接进解析。我们这边用户只装几个银行 App，
 * 用应用名代替硬编码包名，少一份会过期的名单。
 */
object BankChannel {

    private const val WECHAT = "com.tencent.mm"

    /** 应用名里出现这些，就当成银行 App。例：宁波银行、中国工商银行、浙江农商联合银行 */
    private val labelHints = listOf("银行", "农商", "农信", "信用社", "信用合作", "信用卡", "储蓄")

    /** 公众号标题常常不带「银行」两个字：工行信用卡、交行微银行、鄞州银行 */
    private val shortNames = listOf(
        "工行", "建行", "农行", "中行", "交行", "招行", "浦发", "民生", "兴业",
        "光大", "中信", "华夏", "广发", "邮储", "邮政储蓄", "浙商", "恒丰", "渤海",
        "宁波银行", "鄞州", "北京银行", "上海银行", "江苏银行", "南京银行", "杭州银行",
        "长沙银行", "成都银行", "徽商", "中原银行", "台州银行", "温州银行", "泰隆"
    )

    /**
     * 银行 App 自己的推送。读不到应用名（包被卸载、权限异常）就当不是，
     * 不硬猜 —— 宁可漏一条，也别把购物 App 的通知当动账。
     */
    fun appBankName(ctx: Context, pkg: String): String? {
        if (pkg.isBlank() || pkg == WECHAT) return null
        val pm = ctx.packageManager
        val label = runCatching {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull().orEmpty().trim()
        if (label.isEmpty()) return null
        return if (labelHints.any { label.contains(it) }) label else null
    }

    /** 微信里的银行公众号。标题本身就是要给用户看的银行名 */
    fun wechatBankName(title: String): String? {
        val t = title.trim()
        if (t.isEmpty()) return null
        if (t.contains("银行") || t.contains("信用卡") || t.contains("储蓄卡") || t.contains("借记卡")) return t
        return if (shortNames.any { t.contains(it) }) t else null
    }

    private val money = Regex("""[¥￥]\s*[0-9]|[0-9]\s*元|[0-9]+\.[0-9]{2}|人民币""")
    private val txnWords = listOf(
        "转入", "转出", "入账", "到账", "存入", "支取", "扣款", "消费", "转账",
        "汇入", "来账", "退款", "退回", "代发"
    )

    /**
     * 这条推送像不像「钱真的动了」。
     * 不满足就不进收件箱：银行 App 一天推好几条营销，全收进来反而把真账埋了。
     */
    fun looksLikeMoneyOrTxn(text: String): Boolean =
        money.containsMatchIn(text) || txnWords.any { text.contains(it) }
}
