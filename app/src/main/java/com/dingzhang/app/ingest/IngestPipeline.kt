package com.dingzhang.app.ingest

import android.content.Context
import android.util.Log
import com.dingzhang.app.DingZhangApp
import com.dingzhang.app.classify.CategoryEngine
import com.dingzhang.app.classify.RuleLearning
import com.dingzhang.app.core.model.Categories
import com.dingzhang.app.core.model.Source
import com.dingzhang.app.core.model.Txn
import com.dingzhang.app.core.BudgetAlert
import com.dingzhang.app.core.model.TxnKind
import com.dingzhang.app.core.model.TxnStatus
import java.util.concurrent.Executors
import com.dingzhang.app.core.model.Wallet
import com.dingzhang.app.data.AlertDao
import com.dingzhang.app.data.DbHelper
import com.dingzhang.app.data.Settings
import com.dingzhang.app.data.TxnDao
import kotlin.math.abs

/**
 * 所有通道的收口。去重、分类、落库只在这里发生一次，
 * 通道本身只负责「把屏幕上/通知里/文件里的信息变成 Captured」。
 */
object IngestPipeline {

    private const val TAG = "Ingest"

    /** 超过这个时间窗就不认为是同一笔，避免把「一天买两次同一瓶水」吞掉。 */
    private const val DUP_WINDOW_MS = 20 * 60 * 1000L
    /** 窗口内时间又很接近的，直接判为重复。 */
    /**
     * 跨通道（通知记了一条、无障碍又记一条）认作同一笔的窗口。
     * 同一笔的推送和页面事件一般只差几秒到几十秒，六分钟足够宽松。
     */
    private const val DUP_STRICT_MS = 6 * 60 * 1000L

    /**
     * 同一通道里认作同一笔的窗口，比跨通道短得多。
     *
     * 以前两个场景共用一个六分钟窗口：同一台手机连买两杯同价咖啡（间隔一分钟），
     * 第二杯会被当成「刚才那条的重复」直接吞掉 —— 用户体感就是「又少记一笔」。
     * 同一个通道连续两条，本来就更像两笔真消费，窗口收到 90 秒。
     */
    private const val SAME_CHANNEL_STRICT_MS = 90 * 1000L

    @Volatile private var daoRef: TxnDao? = null
    @Volatile private var alertsRef: AlertDao? = null
    @Volatile private var settingsRef: Settings? = null
    @Volatile private var ready = false
    @Volatile private var ctxRef: android.content.Context? = null

    val dao: TxnDao? get() = daoRef
    /** 银行通道的原料收件箱，见 data/AlertDao */
    val alerts: AlertDao? get() = alertsRef
    val settings: Settings? get() = settingsRef
    val isReady: Boolean get() = ready
    val appContext: android.content.Context? get() = ctxRef

    fun init(context: Context) {
        if (ready) return
        synchronized(this) {
            if (ready) return
            val helper = DbHelper(context.applicationContext)
            daoRef = TxnDao(helper)
            alertsRef = AlertDao(helper)
            settingsRef = Settings(context.applicationContext)
            ctxRef = context.applicationContext
            IngestLog.init(context.applicationContext)
            ready = true
        }
    }

    /** 这些名字等于「不知道是谁」。后到的通道若带真商户名，应该覆盖掉它们。 */
    private val genericPayees = setOf(
        "", "未知", "未知商户", "未知用户", "未知商家", "未知对方", "未知收款方",
        "微信支付", "支付宝", "云闪付", "银行", "银行卡", "储蓄卡", "零钱"
    )

    private fun isGenericPayee(s: String): Boolean = s.trim() in genericPayees

    /**
     * 页面指纹：只留汉字和字母，数字和标点全去掉。
     *
     * 同一页被读两次，时间戳和订单号会变，但「支付成功」「回首页」「加贝购物超市」
     * 这些字一个不差 —— 去掉会变的那部分，剩下的就是这一页的身份证。
     */
    private fun pageFingerprint(raw: String?): String =
        raw.orEmpty().filter { it.isLetter() }.take(160)

    /**
     * 「弱商户名」= 泛称，或者压根不像店名（不含店铺词、又太短或太长）。
     *
     * 为什么要单独判这个：页面猜错时可能写出「订单支付」「查看详情」这种名字，
     * 它不是泛称，按老规则就永远不许被覆盖 —— 一笔错名锁死一辈子。
     * 只要新来的名字更像店名，就允许覆盖；反过来不允许，免得好名字被烂名字冲掉。
     */
    /**
     * 这个名字说明的是「钱从哪走」，不是「花在哪」：
     * 微信支付、支付宝、云闪付、银行卡消费 —— 全是通道名，不是商户名。
     * 只有通道名的记录谈不上「记对了」，后面来任何更具体的信息都该覆盖它。
     */
    private fun isChannelOnlyPayee(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty()) return false
        return listOf(
            "微信支付", "支付宝", "云闪付", "银行卡消费", "银行卡", "银行卡支出",
            "银行入账", "银行退款", "微信", "支付宝支付", "收款方", "商户"
        ).any { t == it || t.startsWith(it) }
    }

    /** 这个名字是不是「谁收的钱说不清」。去重工具要按同一套标准判断，别两处各写一份 */
    fun looksGenericPayee(s: String): Boolean = isWeakPayee(s) || isChannelOnlyPayee(s)

    private fun isWeakPayee(s: String): Boolean {
        val t = s.trim()
        if (t.isEmpty() || isGenericPayee(t)) return true
        // 页面上的状态词、按钮词混进来时（「订单支付」「查看交易详情」），
        // 这种名字不算真店名，必须允许被后面更准的名字覆盖掉
        val pageWords = listOf(
            "支付", "付款", "收款", "查看", "详情", "账单", "订单", "交易", "成功", "完成",
            "确认", "取消", "返回", "关闭", "更多", "帮助", "客服", "优惠", "立减", "积分",
            "余额", "零钱", "扫码", "碰一下", "首页", "我的", "服务"
        )
        if (pageWords.any { t.contains(it) }) return true

        val shopHints = listOf(
            "店", "超市", "公司", "餐厅", "饭", "面", "茶", "咖啡", "馆", "铺", "商行",
            "广场", "中心", "苑", "里", "坊", "社", "药", "医", "站", "场", "院", "厅", "吧", "屋", "城"
        )
        return shopHints.none { t.contains(it) } && (t.length <= 3 || t.length > 20)
    }

    // ------------------------------------------------------------------ 公共入口

    /**
     * 所有通道的统一入口。
     * @param cachedRules 批量导入时把规则一次性取出来传进来，避免每行都查一次库。
     */
    /**
     * 后台提交。
     *
     * 无障碍和通知的回调都在主线程：一次 submit 里有几次查询加一次写入，
     * 几十毫秒起步，事件密集时叠起来就把帧吃掉了，极端情况就是 ANR。
     * 这里丢进单线程队列，顺序执行也天然避开了几个通道同时写 SQLite 的锁冲突。
     */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dz-ingest")
    }

    /**
     * 把一段「只跟数据库有关、跟成一笔账无关」的活丢进同一条后台队列。
     * 通知回调在主线程，写收件箱不能在那儿做。
     */
    fun submitRaw(work: () -> Unit) {
        runCatching { worker.execute { runCatching(work) } }
    }

    fun submitAsync(c: Captured, onDone: ((Outcome) -> Unit)? = null) {
        try {
            worker.execute {
                val o = try {
                    submit(c)
                } catch (t: Throwable) {
                    Log.w(TAG, "后台入库异常", t)
                    Outcome(false, "入库异常")
                }
                if (o.accepted || o.merged) {
                    // 界面要跟着变；StateFlow 本身线程安全，通知到主线程的收集器即可
                    DingZhangApp.bumpDataVersion()
                }
                onDone?.let { cb -> runCatching { cb(o) } }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "投递失败，退回同步", t)
            submit(c)
        }
    }

    @Synchronized
    fun submit(c: Captured, cachedRules: List<com.dingzhang.app.core.model.LearnedRule>? = null): Outcome {
        val dao = daoRef ?: return Outcome(false, "管道未初始化")
        val settings = settingsRef ?: return Outcome(false, "管道未初始化")

        if (c.amountCents <= 0) return Outcome(false, "金额无效")
        if (c.amountCents < settings.ignoreBelowCents && c.source != Source.BILL_IMPORT) {
            return Outcome(false, "低于忽略门槛（${settings.ignoreBelowCents / 100.0} 元）")
        }

        val payee = cleanPayee(c.payee)
        if (payee.isNotEmpty() && settings.isIgnored(payee)) {
            return Outcome(false, "「$payee」在忽略名单里")
        }

        // ---- 跨通道去重 / 对账 ----
        // 有交易单号就先按单号找：号相同一定是同一笔，
        // 别让「同商户同金额的两笔」因为时间挨得近被错并成一笔。
        val byNo = c.externalId?.let { dao.findByExternalId(c.wallet, it) }
        // 单号找不到时按「钱包 + 金额 + 方向 + 时间」找；先按方向收窄，
        // 否则 50 元消费和 50 元退款会互相被当成重复
        val kindForDup = (c.kindHint ?: TxnKind.EXPENSE).db
        val nearDup = byNo ?: dao.findNearDuplicate(
            c.wallet, c.amountCents, c.occurredAt, DUP_WINDOW_MS,
            kindDb = kindForDup
        ) ?: run {
            // 无障碍读到的同一笔，两次可能落在不同的「钱包」上：
            // 支付宝 SDK 的结果页上写着支付宝，淘宝内嵌收银台那页压根没写走了哪个渠道，
            // 钱包就成了「未知」。钱包对不上，按钱包判重永远判不到，于是记成两笔。
            // 只在「这条根本没读出钱包」时放开：两边都写了钱包却不一样，说明是两笔真消费，
            // 不能因为金额一样就并掉（宁可多留一笔，也不能吞掉一笔真的钱）。
            if (c.source == Source.ACCESSIBILITY && c.wallet == Wallet.UNKNOWN) {
                dao.findNearDuplicateAnyWallet(c.amountCents, c.occurredAt, SAME_CHANNEL_STRICT_MS, kindForDup)
                    ?.also { Log.d(TAG, "同额同刻但钱包不同，按同一笔处理：${c.payee} -> #${it.id} ${it.payee}") }
            } else null
        }
        // 两边都带了交易单号却不一样，那就是同店同金额的两笔真消费，不能并成一笔。
        // 只有单号缺失时，才靠金额 + 时间 + 商户去猜重复。
        val dup = nearDup?.takeIf { d ->
            val a = c.externalId
            val b = d.externalId
            !(a != null && b != null && a != b)
        }
        // 支付宝/微信绑卡付款时，同一笔钱会走两遍：支付 App 记一条，银行再推一条。
        // 两条都留着，用户翻流水看到的就是一倍的数字 —— 这是「重复记录」里最难解释的一种，
        // 因为两条各自都是真的，只是同一笔。
        // 银行这条如果对得上 20 分钟内支付宝/微信同金额、同方向的记录，直接不记，保留支付那条
        // （支付那条带真商户名）。银行卡直接刷卡、代扣、工资到账不会有支付 App 的记录，不会被误吞。
        if (dup == null && c.wallet == Wallet.BANK && c.source != Source.BILL_IMPORT) {
            val payKind = (c.kindHint ?: TxnKind.EXPENSE).db
            val sibling = listOf(Wallet.ALIPAY, Wallet.WECHAT).firstNotNullOfOrNull { w ->
                dao.findNearDuplicate(w, c.amountCents, c.occurredAt, DUP_WINDOW_MS, kindDb = payKind)
            }
            if (sibling != null) {
                Log.d(TAG, "银行提醒与支付通道重合，不重复记：${c.payee} ${c.amountCents / 100.0} -> #${sibling.id}")
                return Outcome(false, "支付宝/微信已记过同一笔，银行这条不重复记", sibling, merged = true)
            }
        }
        if (dup != null) {
            // 一边读到交易单号、另一边没读到，是「同一笔被两个页面各读一遍」最典型的形状：
            // 支付宝的结果页只印金额，详情页才印单号。用户先停在结果页、过几分钟又从账单里点开详情，
            // 两次相隔超过 90 秒，按同通道窗口永远判不成同一笔，账单上就多出一笔。
            // 这种形状放宽到 20 分钟 —— 一个商户不可能给出两笔「一笔有单号、一笔没有」的同额消费。
            val oneSideNoNumber = (c.externalId == null) != (dup.externalId == null)
            val nearSameTx = oneSideNoNumber && gap <= DUP_WINDOW_MS

            val incomingIsBill = c.source == Source.BILL_IMPORT
            val existingIsBill = dup.source == Source.BILL_IMPORT
            val gap = abs(dup.occurredAt - c.occurredAt)
            when {
                // 官方账单是权威数据，回头把通知/无障碍记的那笔补全成「已对账」
                incomingIsBill && !existingIsBill -> {
                    // 账单是官方流水，商户名以账单为准，直接覆盖通知/短信记的那个
                    dao.promoteToMatched(dup.id, c.billNo ?: c.externalId, payee, c.account)
                    // 商户名换了，分类也该按新名字重算一遍（用户手动改过的不动）
                    if (!dup.categoryLocked && payee.isNotBlank()) {
                        val rs = cachedRules ?: dao.rules()
                        val cls = CategoryEngine.classify(payee, c.note, c.raw, rs)
                        if (cls.matched != null && cls.kind == dup.kind && cls.categoryId != dup.categoryId) {
                            dao.updateCategory(dup.id, cls.categoryId, false)
                            Log.d(TAG, "按账单重算分类 #${dup.id} ${dup.categoryId} -> ${cls.categoryId}")
                        }
                    }
                    Log.d(TAG, "账单补全已有记录 #${dup.id} ${dup.payee} -> $payee ${dup.amountCents / 100.0}")
                    return Outcome(false, "已与账单对上号：$payee", dup, merged = true)
                }
                !incomingIsBill && existingIsBill -> {
                    return Outcome(false, "已有更权威的账单记录", dup)
                }
                // 无障碍读的是页面本身，通知只有一行字（微信那条常常只写「微信支付」）。
                // 同一笔钱通知先到、无障碍后到时，以无障碍为准 —— 把那条整条换成
                // 无障碍读到的商户名、交易单号和原文，来源也改成无障碍。
                // 用户翻流水看到的就是「无障碍」，而不是「通知」，商户名也不再是泛称。
                // 时间差也要卡住：超过 20 分钟的「同金额通知」是另一笔消费，
                // 不能因为来源不同就被并掉
                gap <= DUP_WINDOW_MS &&
                    c.source == Source.ACCESSIBILITY && dup.source == Source.NOTIFICATION &&
                    !dup.categoryLocked -> {
                    dao.upgradeFromAccessibility(dup.id, payee, c.externalId, c.raw, c.account)
                    val rs = cachedRules ?: dao.rules()
                    val cls = CategoryEngine.classify(payee, c.note, c.raw, rs)
                    if (cls.matched != null && cls.kind == dup.kind && cls.categoryId != dup.categoryId) {
                        dao.updateCategory(dup.id, cls.categoryId, false)
                    }
                    Log.d(TAG, "按无障碍补全通知记的那笔 #${dup.id} ${dup.payee} -> $payee")
                    return Outcome(
                        false, "同一笔，已按无障碍读到的内容更新",
                        dao.get(dup.id) ?: dup, merged = true
                    )
                }
                // 同一页被无障碍反复抓到，是拖时间重复记录最常见的一种：
                // 付完停在结果页没退，隔几分钟又来一次事件，第二次照样读得全。
                // 这种靠时间窗口（同通道 90 秒）根本抓不住 —— 现场那两笔相隔 5 分 53 秒，
                // 并不是两笔真消费，是同一页被读了两次。
                //
                // 用页面文字做指纹：只留汉字和字母，去掉数字和标点。
                // 同一页的指纹必然一模一样，不同页几乎撞不上 —— 而真买两件的话，
                // 商户和按钮文字也会一样，这种情况按「宁可漏不可错记」并掉。
                gap <= DUP_WINDOW_MS && dup.source == c.source &&
                    c.source == Source.ACCESSIBILITY &&
                    pageFingerprint(c.raw).isNotEmpty() &&
                    pageFingerprint(c.raw) == pageFingerprint(dup.rawText) -> {
                    Log.d(TAG, "同一页重复读到，跳过 " + c.payee + " " + (c.amountCents / 100.0))
                    return Outcome(false, "同一页重复读到，已跳过", dup, merged = true)
                }
                gap <= (if (nearSameTx) DUP_WINDOW_MS
                        else if (dup.source == c.source) SAME_CHANNEL_STRICT_MS
                        else DUP_STRICT_MS) -> {
                    // 单号只在新这条上：补进旧记录。以后再遇到同单号的，一眼就能认出来是同一笔
                    if (c.externalId != null && dup.externalId == null) {
                        dao.updateExternalId(dup.id, c.externalId)
                        Log.d(TAG, "补上交易单号 #${dup.id}")
                    }
                    // 同一笔钱被两条通道各记了一次。先记的那条常常只有泛称
                    // （银行短信里压根没有商户名），这次来了真名就顺手补上，
                    // 不必等用户去导账单
                    // 旧名字是泛称或不像店名，新名字更像店名 —— 才允许覆盖
                    // 第二种情况：旧名字只是「钱从哪走」，不是「花在哪」。
                    // 微信支付的通知只有「微信支付 5.5元」，商户名是硬塞的通道名；
                    // 这种时候哪怕新名字只有两个字（「美团」「瑞幸」），也比通道名有用得多。
                    // 旧逻辑碰到「微信支付 → 美团」两个都是弱名，直接放弃补名，等于白等。
                    if ((isWeakPayee(dup.payee) && !isWeakPayee(payee)) ||
                        (isChannelOnlyPayee(dup.payee) && payee.isNotBlank() && payee != dup.payee)
                    ) {
                        dao.updatePayee(dup.id, payee, c.account)
                        // 商户名换了必须按新名字重算分类：否则「微信支付」补成「海底捞」
                        // 之后还挂在「其他」上，等于白补。用户手动改过的分类不动。
                        if (!dup.categoryLocked && dup.kind == TxnKind.EXPENSE) {
                            val rs = cachedRules ?: dao.rules()
                            val cls = CategoryEngine.classify(payee, c.note, c.raw, rs)
                            if (cls.matched != null && cls.categoryId != dup.categoryId) {
                                dao.updateCategory(dup.id, cls.categoryId, false)
                                Log.d(TAG, "按新商户名重算分类 #${dup.id} ${dup.categoryId} -> ${cls.categoryId}")
                            }
                        }
                        Log.d(TAG, "补商户名 #${dup.id} ${dup.payee} -> $payee")
                        return Outcome(
                            false, "已补上商户名：$payee",
                            dao.get(dup.id) ?: dup, merged = true
                        )
                    }
                    Log.d(TAG, "疑似重复，跳过 ${c.payee} ${c.amountCents / 100.0}")
                    return Outcome(false, "疑似重复，已跳过", dup)
                }
                // 时间差超过严格窗口但仍在 20 分钟内 —— 允许当成两笔（如连买两次）
            }
        }

        // ---- 补名字（跨小时） ----
        // 早上那笔「微信支付 5.50」，下午用户在微信里点开账单详情，无障碍读到了真商户名。
        // 这时候 20 分钟的判重窗口早关了，按金额查重查不到，要么补名，要么多记一笔。
        //
        // 只在三个条件同时成立时才动手：来得是无障碍读到的真店名、当天同额、
        // 并且**只有一条**候选（它还是纯通道名）。两条候选就分不清是哪一笔，宁可不补。
        if (c.source == Source.ACCESSIBILITY && payee.isNotBlank() &&
            !isWeakPayee(payee) && !isChannelOnlyPayee(payee)
        ) {
            val zone = java.time.ZoneId.systemDefault()
            val dayStart = java.time.Instant.ofEpochMilli(c.occurredAt)
                .atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
            val cands = runCatching {
                dao.findSameAmountBetween(c.amountCents, dayStart, dayStart + 24 * 60 * 60 * 1000L, kindForDup)
                    .filter { isChannelOnlyPayee(it.payee) && !it.categoryLocked }
            }.getOrDefault(emptyList())
            if (cands.size == 1) {
                val old = cands.first()
                dao.updatePayee(old.id, payee, c.account)
                val rs2 = cachedRules ?: dao.rules()
                val cls2 = CategoryEngine.classify(payee, c.note, c.raw, rs2)
                if (cls2.matched != null && cls2.kind == old.kind && cls2.categoryId != old.categoryId) {
                    dao.updateCategory(old.id, cls2.categoryId, false)
                }
                Log.d(TAG, "跨小时补上商户名 #${old.id} ${old.payee} -> $payee")
                return Outcome(false, "补上商户名：$payee", dao.get(old.id) ?: old, merged = true)
            }
        }

        // ---- 分类 ----
        val rules = cachedRules ?: dao.rules()
        val cls = CategoryEngine.classify(payee, c.note, c.raw, rules)
        val kind = c.kindHint ?: cls.kind
        // 支付平台（支付宝）自己标好的分类比我们的词典准，能用就用
        val platformCat = c.platformCategory?.let { categoryFromPlatform(it) }
        val categoryId = when (kind) {
            TxnKind.TRANSFER -> "other"
            // 退款挂回原来那笔支出的分类：统计时才从「餐饮」里扣，而不是跑到收入里去
            TxnKind.REFUND ->
                (dao.findRefundTarget(payee, c.amountCents, c.occurredAt)
                    ?: dao.findRefundTarget(payee, null, c.occurredAt))?.categoryId ?: "other"
            TxnKind.EXPENSE -> platformCat ?: cls.categoryId
            else -> cls.categoryId
        }

        val status = when {
            c.source == Source.BILL_IMPORT -> TxnStatus.CONFIRMED
            settings.autoCommit -> TxnStatus.CONFIRMED
            else -> TxnStatus.AUTO
        }

        val txn = Txn(
            amountCents = c.amountCents,
            kind = kind,
            categoryId = categoryId,
            wallet = c.wallet,
            payee = payee.ifBlank {
                // 通知里本来就没店名时，写渠道名比写「未知商户」诚实：
                // 用户一眼知道这条是从微信通知来的，账单导入后会自动补上真名
                when (c.wallet) {
                    Wallet.WECHAT -> "微信支付"
                    Wallet.ALIPAY -> "支付宝"
                    Wallet.BANK -> "银行卡"
                    else -> "未知商户"
                }
            },
            note = c.note.trim(),
            occurredAt = c.occurredAt,
            source = c.source,
            status = status,
            rawText = c.raw.take(300),
            externalId = c.billNo ?: c.externalId,
            account = c.account,
            fingerprint = fingerprintOf(c.wallet, c.amountCents, c.payee, c.occurredAt)
        )

        val id = dao.insert(txn)
        return if (id > 0) {
            Log.i(TAG, "记账成功 #$id ${txn.payee} ${txn.amountCents / 100.0} -> ${cls.categoryId} (${cls.matched ?: "未命中"})")
            // 记完顺手看眼预算：用户不用打开 App，超了会直接从通知栏提醒
            BudgetAlert.check()
            Outcome(true, cls.matched?.let { "命中「$it」" } ?: "未命中词典，先归到其他", txn.copy(id = id))
        } else {
            Outcome(false, "写入失败")
        }
    }

    /** 手动记一笔：直接确认、锁定分类，并且顺手把「这个说法」学下来。 */
    @Synchronized
    fun manual(
        amountCents: Long,
        kind: TxnKind,
        categoryId: String,
        payee: String,
        note: String,
        wallet: Wallet = Wallet.UNKNOWN,
        occurredAt: Long = System.currentTimeMillis(),
        learn: Boolean = true
    ): Txn? {
        val dao = daoRef ?: return null
        val txn = Txn(
            amountCents = amountCents,
            kind = kind,
            categoryId = categoryId,
            wallet = wallet,
            payee = cleanPayee(payee).ifBlank { note.take(12) },
            note = note,
            occurredAt = occurredAt,
            source = Source.MANUAL,
            status = TxnStatus.CONFIRMED,
            categoryLocked = true,
            fingerprint = fingerprintOf(wallet, amountCents, payee, occurredAt)
        )
        val id = dao.insert(txn)
        if (id <= 0) return null
        if (learn && kind != TxnKind.TRANSFER) {
            RuleLearning.best(txn.payee, note)?.let { dao.upsertRule(it, categoryId, kind) }
        }
        return txn.copy(id = id)
    }

    /** 改分类的结果：学到了什么说法、顺手回溯了多少笔。 */
    data class CorrectResult(val learned: String?, val updated: Int)

    /**
     * 用户改分类。
     *
     * 改一次就要全跟着改：同一个商户的历史记录一起挪到新分类（同一渠道的退款也一起走），
     * 否则用户得一条条手动点，改到第十条就放弃了。
     */
    @Synchronized
    fun correctCategory(txnId: Long, newCategoryId: String): CorrectResult {
        val dao = daoRef ?: return CorrectResult(null, 0)
        val txn = dao.get(txnId) ?: return CorrectResult(null, 0)
        if (txn.categoryLocked && txn.categoryId == newCategoryId) return CorrectResult(null, 0)
        dao.updateCategory(txnId, newCategoryId, locked = true)

        val kind = if (Categories.isIncome(newCategoryId)) TxnKind.INCOME else TxnKind.EXPENSE
        val learned = RuleLearning.best(txn.payee, txn.note)
        if (learned != null) {
            dao.upsertRule(learned, newCategoryId, kind)
            Log.d(TAG, "学会: 「$learned」 -> $newCategoryId")
        }

        // 回溯：同商户名的历史记录（退款按原商户名记的，也在里面）
        var updated = 0
        val payee = txn.payee.trim()
        if (payee.length >= 2) {
            dao.listByPayee(payee, txn.id).forEach { sib ->
                if (sib.categoryId == newCategoryId) return@forEach
                // 已经锁过的照旧锁着，没锁的保持没锁，只换分类
                dao.updateCategory(sib.id, newCategoryId, locked = sib.categoryLocked)
                updated++
            }
        }
        if (updated > 0) Log.d(TAG, "回溯 $updated 笔「$payee」 -> $newCategoryId")
        return CorrectResult(learned, updated)
    }

    /** 词典版本号。每次扩充/调整词典就 +1，老库里挂在「其他」的记录会重算一遍。 */
    private const val DICT_VERSION = 3

    /**
     * 把还挂在「其他」的旧记录按新词典重算一次。
     *
     * 只碰没锁定的、且重算后类型不变的记录 —— 用户手动定过的分类永远不会被改。
     * 词典升级后跑一次即可，靠 Settings.dictVersion 记着跑过没有。
     */
    fun reclassifyOthersIfNeeded(): Int {
        val dao = daoRef ?: return 0
        val settings = settingsRef ?: return 0
        if (settings.dictVersion >= DICT_VERSION) return 0
        val rules = dao.rules()
        var changed = 0
        dao.listByCategory("other").forEach { t ->
            if (t.categoryLocked) return@forEach
            val guess = CategoryEngine.classify(t.payee, t.note, t.rawText, rules)
            if (guess.categoryId != "other" && guess.kind == t.kind) {
                dao.updateCategory(t.id, guess.categoryId, locked = false)
                changed++
            }
        }
        settings.dictVersion = DICT_VERSION
        Log.d(TAG, "词典升级，重算「其他」：$changed 笔换了分类")
        return changed
    }

    /**
     * 把历史上被误记成支出的「还款」改成资金转移。
     *
     * 月付、花呗、白条、信用卡都是先花钱、后还钱：花钱那笔是支出没错，
     * 还钱那笔再记一次支出，同一笔钱就把支出翻了一倍。
     * 以前只有微信走还款判定，美团月付这类顶到支出里去了。
     *
     * 只跑一次，且只碰还挂着「待还 / 应还 / 还款提醒」以外字样的记录 ——
     * 那种是提醒页，本来也不该进库。
     */
    fun fixRepaymentIfNeeded(): Int {
        val dao = daoRef ?: return 0
        val settings = settingsRef ?: return 0
        if (settings.repayFixed) return 0
        var changed = 0
        runCatching {
            changed = dao.reclassifyRepaymentAsTransfer()
        }.onFailure { Log.w(TAG, "修正还款记录失败：" + it.message) }
        settings.repayFixed = true
        if (changed > 0) Log.d(TAG, "还款修正：$changed 笔从支出改成转账")
        return changed
    }

    fun confirm(txnId: Long) {
        daoRef?.setStatus(txnId, TxnStatus.CONFIRMED)
    }

    // ------------------------------------------------------------------ 工具

    private val prefixNoise = Regex("^(微信支付|支付宝|付款给|收款方|商户|交易对方)\\s*[\\-:：]?\\s*")
    private val suffixNoise = Regex("\\s*[\\-—]?\\s*(商户号|订单号|交易单号)[:：]?\\s*\\d+.*$")
    /** 「宁波市北仑区霜语食品店（个体工商户）」——括号里是执照类型，不是店名 */
    private val licenseSuffix = Regex("（(个体工商户|个体户|个人独资|小微企业|有限公司|分公司|经营部|商贸行|企业)）$")

    /**
     * 把各通道拿到的商户名洗成可读、可复用的形式。
     * 「微信支付-小杨生煎」-> 「小杨生煎」；「小杨生煎（北仑店）」原样保留（门店信息有用）。
     */
    /**
     * 这一行看着像不像商户名。微信/支付宝的支付卡片常常第一行就直接写店名，
     * 没有任何「向 XX 付款」的句式，正则会漏，只能逐行判断。
     */
    private val payeeNoise = listOf(
        "微信支付", "支付宝", "支付成功", "付款成功", "已支付", "支付完成",
        "交易提醒", "账单详情", "账单", "明细", "服务通知", "通知", "收款到账",
        "使用零钱", "零钱", "余额", "银行卡", "储蓄卡", "信用卡", "付款方式",
        "支付方式", "优惠", "立减", "折扣", "积分", "退款", "转账", "还款",
        "返回", "完成", "取消", "关闭", "详情", "更多", "复制", "分享",
        // 注意：这里不能放「元」「¥」「￥」——用 contains 匹配会把「元祖蛋糕」
        // 这种带「元」的店名一起排掉，金额行交给 guessPayeeFromLines 里单独判
        "帮助", "客服", "确认", "查看"
    )

    /** 从一行行文本里猜商户名，猜不到返回 null（调用方自己决定兜底成什么）。 */
    fun guessPayeeFromLines(lines: List<String>): String? {
        // 无障碍的控件树不保证按「商户名 → 金额 → 支付方式」排，
        // 取第一条经常抓到「查看账单」「¥35.00」这类边角料，
        // 所以给每个候选打分，挑最像店名的那个；一个像样的都没有才退回第一条。
        // 店名特征分两种：后缀（以它结尾才算）和行业词（出现在哪都算）。
        // 单字一律只认后缀 —— 否则「城」「里」「记」这种字出现在正文里也会给无辜候选加分。
        val shopSuffix = listOf(
            "店", "馆", "铺", "摊", "铺子", "记", "坊", "社", "苑", "园", "厅", "吧", "屋", "楼",
            "城", "里", "行", "部", "站", "场", "院", "舍"
        )
        val shopWord = listOf(
            "超市", "餐厅", "饭店", "面馆", "咖啡", "茶馆", "商场", "广场", "中心",
            "公司", "有限", "药店", "医院", "菜场", "便利店"
        )
        val addressWords = "省市区县镇街路号栋层"
        var best: String? = null
        var bestScore = 0
        var first: String? = null

        for (raw in lines) {
            val t = raw.trim()
            if (t.length !in 2..30) continue
            if (payeeNoise.any { t.contains(it) }) continue
            if (t.endsWith("：") || t.endsWith(":")) continue
            // 一句完整的话不是店名。支付宝的交易提醒整条就是一句话：
            // 「你有一笔20.90元的支出，点击领3元话费券。」——以前这整句话被当成商户名记进流水。
            // 店名里不会有句号逗号，也不会写「点击」「领取」
            if (t.any { it in "，。！;；!?？" }) continue
            if (t.contains("点击") || t.contains("领取") || t.contains("立即")) continue
            // 「11.50」这种金额、「11月9日 18:12」这种时间都排除：数字占一半以上
            val digits = t.count { it.isDigit() }
            if (digits > 0 && digits * 2 >= t.length) continue

            var cleaned = cleanPayee(t)
            if (cleaned.length < 2) continue
            // 「¥35」「35元」这类不是店名。「元祖蛋糕」这种带「元」的店名不能被误杀，
            // 所以这里只在「有钱币符号」或「结尾是元且带数字」时排除。
            if (cleaned.contains("¥") || cleaned.contains("￥")) continue
            if (cleaned.endsWith("元") && cleaned.any { it.isDigit() }) continue

            if (first == null) first = cleaned

            var score = 0
            if (shopSuffix.any { cleaned.endsWith(it) }) score += 3
            if (shopWord.any { cleaned.contains(it) }) score += 3
            if (cleaned.length in 3..15) score += 1
            if (cleaned.any { it in addressWords }) score += 1
            if (digits > 0) score -= 1
            if (cleaned.any { it.isLetter() && it.code < 128 }) score -= 1  // 掺英文的多半是按钮/状态
            if (score > bestScore) {
                bestScore = score
                best = cleaned
            }
        }
        // 一个像店名的都没有时，退回第一条像样的文本 —— 不是返回 null。
        // 返回 null 会让这笔退成「微信支付」这种泛称，用户看到的就是「未知商户」；
        // 而 first 万一是错的，「弱商户名」机制允许后续用更准的名字把它覆盖掉。
        return best ?: first
    }

    fun cleanPayee(raw: String): String {
        var s = raw.trim()
            .replace("\u00a0", " ")
            .replace("\n", " ")
            .trim()
        s = prefixNoise.replace(s, "")
        s = suffixNoise.replace(s, "")
        s = licenseSuffix.replace(s, "")
        s = s.trim(' ', '-', '—', '|', '·', ':', '：', ',', '，')
        return s.take(40)
    }

    /**
     * 支付宝「账单分类」原文 → 我们的分类。
     * 商家在支付宝报备时就有类目，平台分的类比按商户名猜准得多。
     */
    fun categoryFromPlatform(hint: String): String? {
        val h = hint.replace(">", "").trim()
        if (h.isEmpty()) return null
        // 按支付宝账单详情里真实出现的类目校准过：
        // 餐饮美食 / 服饰装扮 / 日用百货 / 交通出行 / 酒店旅行 / 爱车养车 /
        // 家居家装 / 住房物业 / 教育培训 / 运动户外 / 文化休闲 / 数码电器 / 转账红包
        val pairs = listOf(
            "餐饮" to "food", "食品" to "food", "外卖" to "food",
            "咖啡" to "drink", "茶饮" to "drink", "奶茶" to "drink",
            "交通" to "transport", "出行" to "transport", "打车" to "transport",
            "酒店" to "transport", "旅行" to "transport", "爱车" to "transport", "养车" to "transport",
            // 「日用百货」里日用在前，生活用品归家居家常，不算购物
            "日用" to "home", "家居" to "home", "物业" to "home", "住房" to "home", "家装" to "home",
            "服饰" to "shopping", "装扮" to "shopping", "百货" to "shopping", "超市" to "shopping", "购物" to "shopping",
            "数码" to "digital", "电器" to "digital", "通讯" to "digital",
            "医疗" to "health", "健康" to "health", "药店" to "health", "美容" to "health",
            "文化" to "fun", "休闲" to "fun", "娱乐" to "fun", "运动" to "fun", "户外" to "fun", "旅游" to "fun",
            "教育" to "study", "培训" to "study", "图书" to "study",
            "宠物" to "pet",
            // 「转账红包」是给人钱，归人际往来，别算成消费
            "转账" to "social", "红包" to "social", "社交" to "social", "人脉" to "social", "公益" to "social"
        )
        return pairs.firstOrNull { h.contains(it.first) }?.second
    }

    /**
     * 指纹用于「备份恢复时同一笔别重复导入」，所以必须锚在交易发生时间上。
     * 以前用的是 System.currentTimeMillis()，恢复备份时同一笔会被算成新指纹，
     * 换个时间点恢复就可能整批重复导入。
     */
    fun fingerprintOf(wallet: Wallet, amountCents: Long, payee: String, at: Long): String {
        val tenMinBucket = at / (10 * 60 * 1000L)
        return "${wallet.db}|$amountCents|$tenMinBucket|${payee.take(8)}"
    }
}
