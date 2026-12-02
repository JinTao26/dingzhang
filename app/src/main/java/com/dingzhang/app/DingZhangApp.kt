package com.dingzhang.app

import android.app.Application
import com.dingzhang.app.ingest.IngestPipeline
import com.dingzhang.app.ui.theme.ThemeController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class DingZhangApp : Application() {

    override fun onCreate() {
        super.onCreate()
        // 数据库、设置在这里就位，后台服务随时可以写账
        IngestPipeline.init(this)
        // 主题也要在前台界面起来之前就定好，否则首帧会是默认配色再跳一次
        ThemeController.init(this)
        // 无障碍被系统收掉最常见的一条路是「进程被省电策略回收」，
        // 前台服务挂住就能挡掉大半。开关在「我的」页，嫌通知栏多一行可以关
        com.dingzhang.app.ingest.A11yKeeperService.startIfWanted(this)
        // 词典扩了以后，把历史里还挂在「其他」的账在后台重算一遍（只碰没锁定的）
        Thread {
            val changed = IngestPipeline.reclassifyOthersIfNeeded()
            if (changed > 0) bumpDataVersion()
            // 月付 / 花呗 / 白条 / 信用卡的还款以前会被记成支出，
            // 同一笔钱算两次。新记的已经拦住了，这里把老账也改过来
            val repaired = IngestPipeline.fixRepaymentIfNeeded()
            if (repaired > 0) bumpDataVersion()
        }.start()
    }

    companion object {
        /**
         * 数据变更计数器。后台服务改了库之后 +1，UI 收集它来刷新。
         * 比 LiveData 轻，也不用为「服务 + 界面」同进程这种场景引一整套 Flow 架构。
         */
        private val _dataVersion = MutableStateFlow(0)
        val dataVersion: StateFlow<Int> = _dataVersion

        fun bumpDataVersion() {
            _dataVersion.value = _dataVersion.value + 1
        }
    }
}
