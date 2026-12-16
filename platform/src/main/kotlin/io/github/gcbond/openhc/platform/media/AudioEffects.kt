package io.github.gcbond.openhc.platform.media

import android.media.audiofx.Equalizer

/**
 * 挂在一条音轨的 session 上的三段均衡。
 *
 * 这台车机（freescale MEK-MX8Q + SAF7754）只接受立体声、只有一个 Speaker 输出，喇叭分配和分频都在 DSP 里，
 * App 拿不到也送不进独立声道；能在系统层做的音质调整就是均衡——`audio_effects.xml` 里已注册 `equalizer`，
 * 挂在 AudioFlinger 的混音线程上跑，不占我们的解码/播放线程。
 *
 * 三段按每个频段的中心频率划分：<250Hz 算低音、>2kHz 算高音、其余中音；单位毫贝（100 = 1dB），
 * 超过系统范围的值先压到范围内。挂不上（某些输出线程不支持音效）时只记录原因，绝不影响出声。
 */
class AudioEffects(sessionId: Int, bassMb: Int, midMb: Int, trebleMb: Int) {
    /** 挂的结果，给「音轨就绪」那行日志用。 */
    val note: String

    private var eq: Equalizer? = null

    init {
        var text = ""
        try {
            val e = Equalizer(0, sessionId)
            val range = e.getBandLevelRange()
            val bands = e.getNumberOfBands().toInt()
            val parts = ArrayList<String>(bands)
            for (b in 0 until bands) {
                val hz = e.getCenterFreq(b.toShort()) / 1000 // 返回毫赫兹，换成 Hz
                val level = when {
                    hz < 250 -> bassMb
                    hz > 2_000 -> trebleMb
                    else -> midMb
                }.coerceIn(range[0].toInt(), range[1].toInt())
                e.setBandLevel(b.toShort(), level.toShort())
                parts += "${hz}Hz=${level / 100}dB"
            }
            e.setEnabled(bassMb != 0 || midMb != 0 || trebleMb != 0)
            eq = e
            text = "均衡已挂（${parts.joinToString("、")}）"
        } catch (t: Throwable) {
            text = "均衡挂不上（不影响播放）：${t.javaClass.simpleName}：${t.message}"
        }
        note = text
    }

    fun release() {
        try {
            eq?.release()
        } catch (t: Throwable) {
            // 音轨已释放时随它去。
        }
        eq = null
    }
}
