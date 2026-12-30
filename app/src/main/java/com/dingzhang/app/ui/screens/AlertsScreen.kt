package com.dingzhang.app.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.dingzhang.app.DingZhangApp
import com.dingzhang.app.core.model.Money
import com.dingzhang.app.core.model.Source
import com.dingzhang.app.core.model.TxnKind
import com.dingzhang.app.core.model.Wallet
import com.dingzhang.app.data.AlertItem
import com.dingzhang.app.ingest.Captured
import com.dingzhang.app.ingest.IngestPipeline
import com.dingzhang.app.ui.theme.Dz
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「未识别」收件箱。
 *
 * 银行那条通道以前认不出就静默丢掉：用户只知道钱动了、账没记上，连原文都看不到。
 * 现在原文都留在这儿，能看见那条推送到底写了什么，没用的删掉、真花了的手动记一笔。
 *
 * 参考的做法是同类 App 的「未识别」桶（Folio 的 RecognizedSms / UnrecognizedSms）：
 * 解析不了的原料不丢，交回用户处理，而不是靠不停往词表里加词。
 */
@Composable
fun AlertsScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    var items by remember { mutableStateOf<List<AlertItem>>(emptyList()) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA) }

    LaunchedEffect(tick) {
        items = withContext(Dispatchers.IO) {
            IngestPipeline.alerts?.listUnhandled() ?: emptyList()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Dz.Cream)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "←",
                style = MaterialTheme.typography.titleLarge,
                color = Dz.Ink,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onClose() }
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            )
            Column(Modifier.weight(1f).padding(start = 6.dp)) {
                Text("未识别", style = MaterialTheme.typography.headlineSmall, color = Dz.Ink)
                Text(
                    "银行推送到了、但没读出账目的，都在这儿",
                    style = MaterialTheme.typography.bodySmall,
                    color = Dz.InkSoft
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        if (items.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Dz.Card)
                    .padding(20.dp)
            ) {
                Text(
                    "没有待处理的。\n认不出的银行推送会落到这里：读出金额的能记一笔，没读出的只能删掉。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Dz.InkSoft
                )
            }
            return@Column
        }

        Text(
            "${items.size} 条没认出",
            style = MaterialTheme.typography.labelMedium,
            color = Dz.Warn,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        items.forEach { item ->
            AlertCard(
                item = item,
                timeText = fmt.format(Date(item.postedAt)),
                onRecord = {
                    val kind = if (item.kindDb.isBlank()) null else TxnKind.from(item.kindDb)
                    val c = Captured(
                        amountCents = item.amountCents,
                        wallet = Wallet.BANK,
                        payee = item.payee.ifBlank { item.sender.ifBlank { "银行提醒" } },
                        source = Source.NOTIFICATION,
                        occurredAt = item.postedAt,
                        note = item.sender,
                        raw = item.body,
                        kindHint = kind
                    )
                    IngestPipeline.submitAsync(c) { o ->
                        if (o.accepted || o.merged || o.reason.contains("重复")) {
                            IngestPipeline.alerts?.delete(item.id)
                        }
                        DingZhangApp.bumpDataVersion()
                    }
                    // autoCommit 默认开、界面上也没有关它的开关，记进去就是「已确认」，
                    // 说「待确认」会让用户去账单里找一个并不存在的待确认标记
                    Toast.makeText(ctx, "已记一笔，去账单里看一眼", Toast.LENGTH_SHORT).show()
                    tick++
                },
                onDelete = {
                    scope.launch {
                        withContext(Dispatchers.IO) { IngestPipeline.alerts?.delete(item.id) }
                        tick++
                    }
                }
            )
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun AlertCard(
    item: AlertItem,
    timeText: String,
    onRecord: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Dz.Card)
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                item.sender.ifBlank { "银行" },
                style = MaterialTheme.typography.titleSmall,
                color = Dz.Ink,
                modifier = Modifier.weight(1f)
            )
            Text(timeText, style = MaterialTheme.typography.labelSmall, color = Dz.InkFaint)
        }
        if (item.title.isNotBlank()) {
            Text(
                item.title,
                style = MaterialTheme.typography.labelMedium,
                color = Dz.InkSoft,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        Text(
            item.body,
            style = MaterialTheme.typography.bodySmall,
            color = Dz.InkSoft,
            modifier = Modifier.padding(top = 6.dp)
        )
        if (item.amountCents > 0) {
            Text(
                (if (item.kindDb == "income") "+" else "-") + Money.yuan(item.amountCents),
                style = MaterialTheme.typography.titleMedium,
                color = if (item.kindDb == "income") Dz.Income else Dz.Ink,
                modifier = Modifier.padding(top = 8.dp)
            )
        } else {
            Text(
                "没读到金额，这条只能手动记",
                style = MaterialTheme.typography.labelSmall,
                color = Dz.Warn,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (item.amountCents > 0) {
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Dz.Sakura)
                        .clickable { onRecord() }
                        .padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("记一笔", style = MaterialTheme.typography.labelLarge, color = Color.White)
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Dz.Cream)
                    .clickable { onDelete() }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("删掉", style = MaterialTheme.typography.labelLarge, color = Dz.InkSoft)
            }
        }
    }
}
