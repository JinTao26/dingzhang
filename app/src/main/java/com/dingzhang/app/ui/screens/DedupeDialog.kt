package com.dingzhang.app.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dingzhang.app.DingZhangApp
import com.dingzhang.app.data.Dedupe
import com.dingzhang.app.ui.theme.Dz
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 清理重复记录。
 *
 * 自动记账的判重只能按「当时手里有什么」来判，总有漏的：付款结果页没印金额、
 * 过一会儿从账单里点开详情又读一遍。事后扫一遍最实在 —— 但绝不静默删，
 * 扫出来先让人看清是哪两笔，点一下才合。
 */
@Composable
fun DedupeDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var pairs by remember { mutableStateOf<List<Dedupe.Duo>>(emptyList()) }
    var done by remember { mutableStateOf(0) }
    // 合并要逐条改库、删记录，几十组就是几十次写入 —— 放主线程会卡帧，甚至 ANR
    var merging by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        pairs = withContext(Dispatchers.IO) { Dedupe.scan(30) }
        loading = false
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .fillMaxWidth(0.9f)
                .clip(RoundedCornerShape(26.dp))
                .background(Dz.Card)
                .padding(20.dp)
        ) {
            Text("清理重复记录", style = MaterialTheme.typography.titleLarge, color = Dz.Ink)
            Text(
                "扫最近 30 天：同金额、同方向、10 分钟内、商户名对得上的，算一笔",
                style = MaterialTheme.typography.labelSmall,
                color = Dz.InkFaint,
                modifier = Modifier.padding(top = 4.dp)
            )

            Spacer(Modifier.height(12.dp))

            when {
                loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = Dz.Sakura,
                        strokeWidth = 2.dp
                    )
                    Text(
                        "  正在扫…",
                        style = MaterialTheme.typography.bodySmall,
                        color = Dz.InkSoft
                    )
                }

                done > 0 -> Text(
                    "已合并 $done 组，流水里不会再看到那一笔。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Dz.Ink
                )

                pairs.isEmpty() -> Text(
                    "没扫到重复的。\n如果你看到明显重复的两笔，多半是金额或商户名对不上 —— 那种我不敢替你合并，去账单里手动删一条更稳。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Dz.InkSoft
                )

                else -> {
                    Text(
                        "扫到 ${pairs.size} 组，确认后合并（保留信息更全的那条）",
                        style = MaterialTheme.typography.labelMedium,
                        color = Dz.Warn
                    )
                    Spacer(Modifier.height(8.dp))
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Dz.Cream)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                    ) {
                        pairs.take(12).forEach { d ->
                            Row(Modifier.padding(bottom = 7.dp)) {
                                Text("·", style = MaterialTheme.typography.bodySmall, color = Dz.Sakura)
                                Text(
                                    Dedupe.describe(d),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Dz.InkSoft,
                                    modifier = Modifier.padding(start = 6.dp)
                                )
                            }
                        }
                        if (pairs.size > 12) {
                            Text(
                                "还有 ${pairs.size - 12} 组没列出来，一并处理",
                                style = MaterialTheme.typography.labelSmall,
                                color = Dz.InkFaint
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Dz.Cream)
                        .clickable { onClose() }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (done > 0) "好了" else "先不动",
                        style = MaterialTheme.typography.labelLarge,
                        color = Dz.InkSoft
                    )
                }
                if (!loading && done == 0 && pairs.isNotEmpty()) {
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Dz.Sakura)
                            .clickable(enabled = !merging) {
                                if (merging) return@clickable
                                merging = true
                                scope.launch {
                                    val n = withContext(Dispatchers.IO) { Dedupe.merge(pairs) }
                                    done = n
                                    merging = false
                                    DingZhangApp.bumpDataVersion()
                                    Toast.makeText(ctx, "合并了 $n 组", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("合并这 ${pairs.size} 组", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    }
                }
            }
        }
    }
}
