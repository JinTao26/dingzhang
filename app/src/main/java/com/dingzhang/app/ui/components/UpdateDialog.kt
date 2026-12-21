package com.dingzhang.app.ui.components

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dingzhang.app.ui.theme.Dz
import com.dingzhang.app.update.UpdateChecker
import com.dingzhang.app.update.UpdateDownloader

/**
 * 版本更新弹窗。开屏自动提示和「我的」里手动检查共用这一个。
 *
 * - 自动弹出时给「暂不更新」：记住这个版本号，同版本不再打扰；下一版还会提示。
 * - 手动打开时两个按钮都只是"知道了"和"去下载"，不给"暂不更新"——
 *   用户既然主动点了检查，就不该被再问一次要不要跳过。
 */
@Composable
fun UpdateDialog(
    result: UpdateChecker.Result,
    fromAuto: Boolean,
    onDismiss: () -> Unit,
    onSkipVersion: () -> Unit,
    onDownload: () -> Unit,
    onOpenPage: (() -> Unit)? = null,
    /** 下载卡住时换一条线路。为 null 就不显示这个入口（老调用点不受影响） */
    onRetryDownload: (() -> Unit)? = null
) {
    val ctx = LocalContext.current
    // 下载和安装都在这个弹窗里完成：进度、换线路、安装按钮都看这里的状态
    val dl by UpdateDownloader.state.collectAsState()
    val thisVersion = result.latestVersion.orEmpty()
    val dlForThis = dl.active && dl.version == thisVersion
    val dlRunning = dlForThis && !dl.ready && dl.error == null
    val dlReady = dlForThis && dl.ready

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.9f)
                .clip(RoundedCornerShape(26.dp))
                .background(Dz.Card)
                .padding(20.dp)
        ) {
            Text(
                if (result.hasUpdate) "有新版本了" else "版本检查",
                style = MaterialTheme.typography.titleLarge,
                color = Dz.Ink
            )
            Text(
                when {
                    result.hasUpdate -> "当前 ${result.currentVersion} → 最新 ${result.latestVersion.orEmpty()}"
                    result.latestVersion != null -> "已是最新版本 ${result.currentVersion}"
                    else -> result.message
                },
                style = MaterialTheme.typography.bodySmall,
                color = Dz.InkFaint,
                modifier = Modifier.padding(top = 4.dp)
            )

            // 更新说明：不管有没有更新都显示，这样「检查更新」本身就是一个看说明的入口
            val notes = plainNotes(result.notes)
            val points = result.highlights.map { plainNotes(it) }.filter { it.isNotBlank() }
            if (points.isNotEmpty() || notes.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "更新说明",
                        style = MaterialTheme.typography.labelMedium,
                        color = Dz.InkSoft
                    )
                    if (result.publishedAt.isNotBlank()) {
                        Spacer(Modifier.weight(1f))
                        Text(
                            dateLabel(result.publishedAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = Dz.InkFaint
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))

                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Dz.Cream)
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp)
                ) {
                    // 有分点就一条一条列；一条一行比一整段密不透风的字好读太多
                    if (points.isNotEmpty()) {
                        points.forEach { p ->
                            Row(Modifier.padding(bottom = 7.dp)) {
                                Text(
                                    "·",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Dz.Sakura
                                )
                                Text(
                                    p,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Dz.InkSoft,
                                    modifier = Modifier.padding(start = 6.dp)
                                )
                            }
                        }
                        if (notes.isNotBlank() && !notes.contains(points.first().take(12))) {
                            Text(
                                "更详细的变化可以点下面的「完整说明」看",
                                style = MaterialTheme.typography.labelSmall,
                                color = Dz.InkFaint
                            )
                        }
                    } else {
                        Text(
                            notes,
                            style = MaterialTheme.typography.bodySmall,
                            color = Dz.InkSoft
                        )
                    }
                }

                if (onOpenPage != null) {
                    Text(
                        "在浏览器里看完整说明",
                        style = MaterialTheme.typography.labelSmall,
                        color = Dz.Sakura,
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .clickable { onOpenPage() }
                    )
                }
            }

            if (result.hasUpdate && result.apkUrl == null) {
                Text(
                    "这个版本没附 APK，去 Release 页看构建产物",
                    style = MaterialTheme.typography.labelSmall,
                    color = Dz.InkFaint,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            // 国内直连 GitHub 常常卡在进度条不动。与其让用户去开梯子，
            // 不如在这儿摆一句「换条线路」——点一下换下一个源重试，链接不用他管
            if (result.hasUpdate && result.apkUrl != null && onRetryDownload != null) {
                Text(
                    "下载一直不动？点这里换条线路重试",
                    style = MaterialTheme.typography.labelSmall,
                    color = Dz.Sakura,
                    modifier = Modifier
                        .padding(top = 12.dp)
                        .clickable { onRetryDownload() }
                )
            }

            // 下载进度 / 结果：直接写在弹窗里，不用去通知栏找
            if (result.hasUpdate && dlForThis) {
                Text(
                    when {
                        dlReady -> "下载完成，点「安装更新」即可"
                        dl.error != null -> dl.error.orEmpty()
                        dl.progress >= 0 -> "正在下载 ${dl.progress}%"
                        else -> "正在下载…"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (dl.error != null) Dz.Sakura else Dz.InkSoft,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }

            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Dz.Cream)
                        .clickable {
                            if (fromAuto && result.hasUpdate) onSkipVersion() else onDismiss()
                        }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (fromAuto && result.hasUpdate) "暂不更新" else "知道了",
                        style = MaterialTheme.typography.labelLarge,
                        color = Dz.InkSoft
                    )
                }
                if (result.hasUpdate) {
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (dlRunning) Dz.InkFaint.copy(alpha = 0.4f) else Dz.Sakura)
                            .clickable(enabled = !dlRunning) {
                                if (dlReady) UpdateDownloader.install(ctx) else onDownload()
                            }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            when {
                                dlReady -> "安装更新"
                                dlRunning -> if (dl.progress >= 0) "下载中 ${dl.progress}%" else "下载中…"
                                else -> "下载更新"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = Color.White
                        )
                    }
                }
            }
        }
    }
}

/**
 * Release 正文是 Markdown，原样贴出来会满屏 `##` 和 `**`。
 * 这里只做最小的清理：去掉标记、保留文字，不追求排版还原。
 */
internal fun plainNotes(raw: String): String {
    if (raw.isBlank()) return ""
    var s = raw
    s = s.replace(Regex("""!\[[^\]]*]\([^)]*\)"""), "")
    s = s.replace(Regex("""\[([^\]]*)]\([^)]*\)"""), "\$1")
    s = s.replace(Regex("""^#{1,6}\s*""", RegexOption.MULTILINE), "")
    s = s.replace(Regex("""\*\*(.+?)\*\*"""), "\$1")
    s = s.replace(Regex("""`([^`]+)`"""), "\$1")
    s = s.replace(Regex("""^[-*]\s+""", RegexOption.MULTILINE), "· ")
    s = s.replace(Regex("""\n{3,}"""), "\n\n")
    return s.trim()
}

/** 清单里的时间可能是 2026-11-12T02:00:00Z，只取日期给人看 */
private fun dateLabel(raw: String): String {
    val d = raw.trim().take(10)
    if (d.length < 10) return ""
    val y = d.substring(0, 4)
    val m = d.substring(5, 7).trimStart('0')
    val day = d.substring(8, 10).trimStart('0')
    return y + " 年 " + m + " 月 " + day + " 日发布"
}
