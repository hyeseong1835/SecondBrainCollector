package dev.hyeseong.lifelog.collector.watch

import android.content.Context

interface SensorBackend {
    val modeLabel: String
    val usesSamsungIbi: Boolean
    fun start(
        context: Context,
        onIbi: (ibiList: List<Int>, hrBpm: Int?) -> Unit,
        onHrOnly: (hrBpm: Int) -> Unit,
        onLog: (String) -> Unit,
    )
    fun stop()
}
