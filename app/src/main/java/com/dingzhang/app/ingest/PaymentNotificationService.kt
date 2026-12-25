package com.dingzhang.app.ingest

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.dingzhang.app.core.model.Source

/**
 * 通道 A：通知监听服务。
 *
 * 用户需要在「设置 - 通知使用权」里手动勾选本应用。Android 13+ 侧载安装的 App
 * 可能被系统限制为「受限设置」，需要在应用信息里解除限制后才能授权（README 有说明）。
 *
 * 除了微信/支付宝的支付通知，这里还兼收「银行提醒」：
 * - 手机银行 App 的动账推送
 * - 银行公众号的微信提醒
 * 判断不靠包名白名单 —— 银行 App 太多，包名也各不相同 —— 而是靠文本特征，
 * 认不出就不记。
 */
class PaymentNotificationService : NotificationListenerService() {

    private val recentKeys = ArrayDeque<String>()

    override fun onCreate() {
        super.onCreate()
        IngestPipeline.init(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "通知监听已连接")
        IngestLog.add("通知", "监听已连接", "开始接收支付通知")
        ChannelHealth.markAlive("nls")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.w(TAG, "通知监听已断开，可能是被系统回收了")
        // 断线可以自己拉回来，不用惊动用户
        try {
            requestRebind(android.content.ComponentName(this, PaymentNotificationService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "重绑失败：${t.message}")
        }
    }

    /**
     * 用户从最近任务里把 App 划掉。
     * 一个 Activity 都没有了，进程随时可能被收走；趁现在还在，先把自己重新绑上，
     * 免得划一下之后安静到用户以为「又不记了」。
     */
    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "任务被划掉，重新绑定通知监听")
        try {
            requestRebind(android.content.ComponentName(this, PaymentNotificationService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "划掉后重绑失败：${t.message}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbn = sbn ?: return
        val pkg = sbn.packageName ?: return

        // 短信通道早已下线：系统短信 App 的通知（106 开头的营销/动账短信）不再进来，
        // 否则「3.00 元券到账」「88 元消费红包」这类营销短信会被记成一笔账。
        if (isSmsPackage(pkg)) return

        if (!IngestPipeline.isReady) IngestPipeline.init(applicationContext)
        ChannelHealth.markAlive("nls")
        val settings = IngestPipeline.settings ?: return

        if (sbn.notification?.extras == null) return
        // 一次把所有可能带字的地方都读出来（含 InboxStyle 的行数组、聊天式消息列表），
        // 不再只看 TITLE / TEXT / BIG_TEXT 三个字段 —— 微信支付凭证的金额经常不在那三个里
        val snap = NotificationText.read(sbn.notification)
        val title = snap.title
        val text = snap.body
        val bigText = ""
        if (title.isBlank() && text.isBlank()) return

        val isPaymentApp = pkg == PaymentNotifierParser.PKG_WECHAT || pkg == PaymentNotifierParser.PKG_ALIPAY
        // 京东这类购物 App 自己的支付成功通知：只认严格成交句，见 parseShoppingApp
        val isShopping = PaymentNotifierParser.isShoppingApp(pkg)

        // 付款码付完到底有没有通知、通知里写了什么，以前只能猜。
        // 微信付款码那一笔既没有支付页、通知又说不到，结果就是「什么都没记、也看不出为什么」。
        // 这里把所有看起来和钱有关的通知留一行现场：有标题和字数就够判断了。
        // 只记标题前 12 个字，不记正文 —— 微信通知里可能夹着聊天内容。
        if (isPaymentApp || isShopping) {
            // 以前这里只看「标题+正文里有没有『支付』」。支付宝每一条推送的标题都叫
            // 「支付宝××」，于是「支付宝会员：你有 419 积分待领取」也被记成一条
            // 「收到了、不带金额」——用户看到的就是「通知老读不到金额」。
            // 现在按交易话术判，纯营销的直接不记。
            val looksMoney = PaymentNotifierParser.looksLikeTxnNotice(title + " " + text)
            if (looksMoney) {
                // 「带不带金额」直接写在这一行：用户看采集记录第一屏就能判断
                // 是通知没发、还是发了但里面压根没有金额，不用再展开诊断区。
                val body = title + " " + text + " " + bigText
                val hasAmount = Regex("[¥￥]\\s*[0-9]|[0-9]\\s*元|[0-9]+\\.[0-9]{2}")
                    .containsMatchIn(body)
                // 微信里冒出来的通知，如果标题上是家银行，单独标一句 ——
                // 公众号动账和微信支付走的是同一个包名，混在一起看不出是哪条来的。
                val bankTag = if (pkg == PaymentNotifierParser.PKG_WECHAT && looksLikeBankAccount(title)) {
                    "银行公众号 · "
                } else ""
                // 支付宝、购物 App 的通知里全是账单信息，把正文摘要也带上：
                // 「收到了、带金额、还是没记上」这种时候，没有正文就只能靠猜。
                // 微信那条不动 —— 同一个包里会混进聊天内容
                val snippet = if (pkg == PaymentNotifierParser.PKG_ALIPAY || isShopping) {
                    " · 「" + text.take(30) + "」"
                } else ""
                IngestLog.addProbe(
                    "通知", "收到一条",
                    bankTag + PaymentNotifierParser.appLabel(pkg) + " · 标题「" + title.take(12) + "」 · " +
                        text.length + " 字 · " + (if (hasAmount) "带金额" else "不带金额") + snippet
                )
            }
        }

        // 微信/支付宝/购物 App 之外的包：除了「银行提醒」通道，还加一条通用入口 ——
        // 任何 App 的通知里只要有一句明确成交话术加金额，就交给解析器。
        // 充电桩（先扣 3 块、充完原路退差额）、外卖、小众商户 App 都在这里进来。
        // 没有成交话术的营销推送照样丢掉。
        val genericPay = !isPaymentApp && !isShopping &&
            PaymentNotifierParser.looksLikeGenericPay(title + text)

        // 这条是不是银行那头来的。银行 App 靠应用名认，微信里的银行公众号靠标题认。
        // 这一步必须在下面几道粗筛之前 —— 宁波银行那种标题只写「动账提醒」的推送，
        // 以前在「正文里得有『元』或银行字样」那道筛子上就被整条丢掉了。
        val bankApp = BankChannel.appBankName(this, pkg)
        val bankSender = bankApp
            ?: if (pkg == PaymentNotifierParser.PKG_WECHAT) BankChannel.wechatBankName(title) else null
        val isBank = bankSender != null
        if (isBank) {
            val on = if (pkg == PaymentNotifierParser.PKG_WECHAT) settings.bankWechatChannel
            else settings.bankPushChannel
            if (!on) return
        }

        // 微信/支付宝/购物 App 之外的包，只在「银行提醒」开着时才看
        if (!isPaymentApp && !isShopping && !genericPay && !isBank &&
            !settings.bankPushChannel && !settings.bankWechatChannel
        ) return
        if ((isPaymentApp || isShopping) && !settings.notificationChannel && !settings.bankPushChannel) return

        // 绝大部分通知和钱无关，先用「元」粗筛，省下每条都跑正则的开销
        // （购物 App 的「使用【xx卡】支付16.90」不带「元」，所以它们跳过这道粗筛）
        // 银行提醒常写成「¥1.48」，压根没有那个「元」字 —— 只按「元」粗筛，整类都会被挡在这里。
        // 先判一下像不像银行提醒，像就放进去，由 BankAlertParser 自己决定记不记。
        val looksBank = BankAlertParser.looksLikeBank(title + " " + text)
        if (!isPaymentApp && !isShopping && !genericPay && !isBank && !looksBank &&
            !(text + bigText).contains("元")
        ) return

        // 同一条通知可能被重复回调，用 key + 内容摘要挡一下。
        // 注意要把 title 和 bigText 一起算进去：微信支付的通知会「更新」自己，
        // 标题变了、正文没变的情况只比 text 会把更新后的内容直接丢掉。
        val dedupKey = (sbn.key ?: "") + "|" + (title + "|" + text + "|" + bigText).hashCode()
        if (recentKeys.contains(dedupKey)) return
        recentKeys.addLast(dedupKey)
        if (recentKeys.size > 40) recentKeys.removeFirst()

        val postedAt = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()

        var captured: Captured? = null
        if (settings.notificationChannel) {
            // 购物类先走严格规则（京东那种「使用【xx卡】支付16.90」只有它认得出）；
            // 认不出再交给通用解析器 —— 抖音、淘宝、美团、拼多多、云闪付的成交句
            // 跟微信支付宝不一样，以前一律被当成「不是支付 App」扔掉。
            if (isShopping) {
                captured = PaymentNotifierParser.parseShoppingApp(pkg, title, text, bigText, postedAt)
            }
            if (captured == null) {
                captured = PaymentNotifierParser.parse(pkg, title, text, bigText, postedAt, settings)
            }
        }
        // 银行这两条拆开管：银行 App 自己的推送看 bankPushChannel，
        // 微信里的银行公众号看 bankWechatChannel（默认关）。
        // 想躲公众号的噪音，不该把 POS 刷卡那条路一起堵掉。
        val bankWanted = if (pkg == PaymentNotifierParser.PKG_WECHAT) {
            settings.bankWechatChannel
        } else {
            settings.bankPushChannel
        }
        if (captured == null && bankWanted && pkg != PaymentNotifierParser.PKG_ALIPAY &&
            !isShopping
        ) {
            captured = if (isBank) {
                val body = listOf(title, text, bigText).filter { it.isNotBlank() }.joinToString(" ")
                BankAlertParser.parse(body, postedAt, Source.NOTIFICATION)
            } else {
                parseBankAlert(pkg, title, text, bigText, postedAt)
            }
        }
        // 银行这条：不管认没认出来，原文都先存一条。
        // 认出来了是「这笔从哪句话读的」的证据；没认出来就进「未识别」收件箱，
        // 用户能看到原文，而不是像以前那样静默消失。
        if (isBank) {
            // isBank 就是按 bankSender 非空算的，这里的 ?: return 只是别让编译器
            // 逼出 !! —— 通知回调里抛异常，整个监听服务会跟着挂掉
            val sender = bankSender ?: return
            val bodyAll = listOf(title, text, bigText).filter { it.isNotBlank() }.joinToString(" ")
            val hint = captured?.kindHint?.db.orEmpty()
            if (captured == null) {
                if (BankChannel.looksLikeMoneyOrTxn(bodyAll)) {
                    saveAlert(sender, pkg, title, bodyAll, postedAt, 0, "", hint, "没认出")
                    IngestLog.add(
                        "通知", "银行通知没认出",
                        "$sender · 正文 ${bodyAll.length} 字 · 「" + bodyAll.take(40)
                            .replace(Regex("\\d{5,}"), "***") + "」"
                    )
                } else {
                    // 营销推送。留一行就够，不进收件箱，免得把真账埋了
                    IngestLog.addProbe("通知", "银行推送不是动账", sender + " · 「" + title.take(12) + "」")
                }
                return
            }
            saveAlert(
                sender, pkg, title, bodyAll, postedAt,
                captured.amountCents, captured.payee, hint, "已记"
            )
        }

        // 没认出来就一声不吭，用户那边只能看到「一条通知记录都没有」，
        // 分不清是通知压根没来、还是来了但没认出来。付款类 App 的通知留一行现场。
        // 只写判断结果，不写正文原文 —— 微信通知里可能夹着聊天内容。
        if (captured == null) {
            if (isPaymentApp || isShopping) {
                val body = title + " " + text + " " + bigText
                val looksPay = PaymentNotifierParser.looksLikeTxnNotice(body)
                if (looksPay) {
                    val hasMoney = Regex("[¥￥]\\s*[0-9]|[0-9]\\s*元|[0-9]+\\.[0-9]{2}").containsMatchIn(body)
                    // 标题是「微信支付」「支付宝」这类明确的支付来源时，把正文前 12 个字抄下来。
                    // 反复出现「正文 12 字，但不带金额」这种现场时，光看字数什么也判断不了 ——
                    // 到底写的是「账单已更新」还是「退款成功」，差的就是这一句。
                    // 聊天内容不会走到这里：这里只处理标题本身就是支付来源的通知。
                    val isPaySource = pkg == PaymentNotifierParser.PKG_WECHAT &&
                        (title.contains("微信支付") || title.contains("支付")) ||
                        pkg == PaymentNotifierParser.PKG_ALIPAY &&
                        (title.contains("支付宝") || title.contains("支付"))
                    // 微信支付的凭证卡片是一张自定义视图：金额、商户名都画在那张图里，
                    // 系统的通知接口只肯给标题和一句十几字的纯文本，图里的字一概读不到。
                    // 把这点写进诊断，用户就不用再怀疑是规则没写对。
                    // customContentView 是系统的隐藏字段，源码里能看见、公开 API 里没有，
                    // 只能反射读。读不到就算了 —— 这条只是让诊断更清楚，不影响记账。
                    val custom = runCatching {
                        val n = sbn.notification ?: return@runCatching false
                        val f = android.app.Notification::class.java.getField("customContentView")
                        f.get(n) != null || runCatching {
                            android.app.Notification::class.java.getField("customBigContentView").get(n)
                        }.getOrNull() != null
                    }.getOrDefault(false)
                    val preview =
                        (if (isPaySource && text.isNotBlank()) " · 正文「" + text.take(12) + "」" else "") +
                            (if (custom) " · 卡片是自定义视图，图里的金额读不到" else "")
                    IngestLog.add(
                        "通知", if (hasMoney) "有金额但没认出" else "付款通知没带金额",
                        "${if (pkg == PaymentNotifierParser.PKG_WECHAT) "微信" else if (pkg == PaymentNotifierParser.PKG_ALIPAY) "支付宝" else pkg.takeLast(14)}" +
                            " · 标题「${title.take(10)}」· 读到 ${snap.fields.ifBlank { "空" }}" +
                            " · 正文 ${text.length} 字" + preview
                    )
                }
            } else if (!looksBank &&
                (looksLikeBankAccount(title) || pkg.lowercase().contains("bank")) &&
                bankTxnWords.any { (title + " " + text).contains(it) } &&
                Regex("[¥￥]\\s*[0-9]|[0-9]\\s*元|[0-9]+\\.[0-9]{2}")
                    .containsMatchIn(title + " " + text)
            ) {
                // 正文里没写「银行 / 账户」，可金额和动账动词都在 —— 宁波银行这类
                // 推送有时标题只写「动账提醒」，我们连它到过都看不见。
                // 留一行现场，下一次就能判断是「没来」还是「来了没认出」。
                val masked = (title + " " + text).take(40).replace(Regex("\\d{5,}"), "***")
                IngestLog.add(
                    "通知", "疑似动账没认出",
                    "${pkg.takeLast(14)} · 正文 ${text.length} 字 · 「$masked」"
                )
            } else if (looksBank) {
                // 银行这条一直是个哑巴：认不出就什么都不留，用户只看到「一笔都没记」。
                // 这里写清楚它到过、有没有金额、正文多长，排查才有起点。
                // 「不带金额」只说明没金额，看不出它到底写了什么。
                // 抄前 40 个字，并把 5 位以上连续数字换成 ***（卡号后四位、余额、流水号都不外露）
                val masked = text.take(40).replace(Regex("\\d{5,}"), "***")
                IngestLog.add(
                    "通知", "银行通知没认出",
                    "标题「${title.take(10)}」· 读到 ${snap.fields.ifBlank { "空" }}" +
                        " · 正文 ${text.length} 字" +
                        (if (text.contains("¥") || text.contains("元")) " · 带金额" else " · 不带金额") +
                        (if (masked.isNotBlank()) " · 正文「$masked」" else "")
                )
            }
            return
        }

        // 静默入账：不弹「记上了」的提示，付完钱不该被打扰。
        // 入库走后台队列，通知回调在主线程，不能拿来跑 SQL。
        IngestPipeline.submitAsync(captured) { outcome ->
            Log.d(TAG, "通知记账: ${outcome.accepted} ${outcome.reason}")
            IngestLog.add(
                "通知",
                if (outcome.accepted) "记上了" else "没记上",
                "${captured.payee} ${captured.amountCents / 100.0} 元 · ${outcome.reason}"
            )
        }
    }

    /**
     * 银行原文落库。走 IngestPipeline 的后台队列 —— 通知回调在主线程，不能在这儿写 SQL。
     * 只留最近 150 条，收件箱不会无限长。
     */
    private fun saveAlert(
        sender: String,
        pkg: String,
        title: String,
        body: String,
        at: Long,
        amountCents: Long,
        payee: String,
        kindDb: String,
        reason: String
    ) {
        val alerts = IngestPipeline.alerts ?: return
        IngestPipeline.submitRaw {
            alerts.insert(
                com.dingzhang.app.data.AlertItem(
                    pkg = pkg,
                    sender = sender,
                    title = title.take(60),
                    body = body.take(800),
                    postedAt = at,
                    // 解析成功的必然带金额（BankAlertParser 金额为 0 会返回 null）
                    parsed = amountCents > 0,
                    amountCents = amountCents,
                    payee = payee,
                    kindDb = kindDb,
                    reason = reason
                )
            )
            alerts.prune(150)
        }
    }

    /**
     * 微信里聊天内容也可能出现「消费 xxx 元」，所以公众号提醒必须再过一道：
     * 通知标题里要有「银行」。银行 App 的推送没这个限制，但解析器本身就要求
     * 同时出现「银行/储蓄卡/账户」和金额、方向词，误判概率很低。
     */
    private fun parseBankAlert(
        pkg: String,
        title: String,
        text: String,
        bigText: String,
        at: Long
    ): Captured? {
        // 以前只认标题里的「银行」两个字。但微信里银行公众号的显示名很随意：
        // 「招商银行信用卡」有银行、「工行信用卡」「交行微银行」没有标准写法，
        // 一律要求「银行」会把它们全挡在外面。这里放宽成「银行 / 常见行名 / 卡种」，
        // 后面还有金额 + 动账动词两道校验兜着，误判率不会变高。
        if (pkg == PaymentNotifierParser.PKG_WECHAT && !looksLikeBankAccount(title)) return null
        val body = listOf(title, text, bigText).filter { it.isNotBlank() }.joinToString(" ")
        return BankAlertParser.parse(body, at, Source.NOTIFICATION)
    }

    /** 微信里这个公众号是不是银行自己的。名单统一在 BankChannel，别两处各写一份 */
    private fun looksLikeBankAccount(title: String): Boolean =
        BankChannel.wechatBankName(title) != null

    companion object {
        private const val TAG = "NLS"

        /** 系统短信/彩信 App 的包名。短信通道已下线，这些通知整条不进解析。 */
        private fun isSmsPackage(pkg: String): Boolean =
            pkg == "com.android.mms" || pkg.contains("mms") || pkg.contains("sms") ||
                pkg == "com.google.android.apps.messaging" || pkg == "com.samsung.android.messaging"
        /** 动账类动词。连着金额一起出现，才值得留一行现场 */
        private val bankTxnWords = listOf(
            "转入", "转出", "入账", "到账", "存入", "支取", "扣款", "消费", "转账", "汇入", "来账"
        )
    }
}
