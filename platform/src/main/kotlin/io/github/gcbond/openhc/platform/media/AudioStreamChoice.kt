package io.github.gcbond.openhc.platform.media

/**
 * 一路声音放到车机的哪个声道（纯逻辑，可在电脑上测）。
 *
 * - [AUTO]：按这一路的用途交给系统选（[trackAttributes]），默认就是它；
 * - 1～40：声道号，也就是安卓老式的流类型（3 媒体、5 通知、9 语音播报……），11 起多半是车机厂商自己加的
 *   （例如单独的导航声道）。按号建音轨见 [PcmTrack]。编号和 DiPlay 的声道设置一致，0 同样表示自动。
 *
 * 上限放宽到 40 是为了容纳 0x22=34 这类厂商值（东风 / 凯迪拉克 / 哈弗元峰）。
 */
object AudioStreamChoice {
    const val AUTO = 0
    const val MIN = 1
    const val MAX = 40

    /** 不在 1～40 里的一律按自动（存坏了的值、没存过）。 */
    fun normalize(value: Int): Int = if (value in MIN..MAX) value else AUTO

    /** 给日志和设置页看的写法，带厂商预设名。 */
    fun label(value: Int): String = when {
        value == AUTO -> "自动"
        else -> vehiclePreset(value)?.let { "$value 号（$it）" } ?: "$value 号"
    }

    /**
     * DuerOS / LINCOLN 实测的厂商导航声道号（从 VehicleFactoryAdapter 的硬编码值确认）。
     * 和 [label] 一起只用于说明；真正按号建音轨仍在 [PcmTrack]。
     */
    fun vehiclePreset(value: Int): String? = when (value) {
        3 -> "Apollo 默认，导航和媒体共用，靠焦点压低"
        10 -> "BYD，利用车机独立音量档"
        11 -> "长安，厂商扩展导航声道"
        34 -> "东风 / 凯迪拉克 / 哈弗元峰，0x22 超标准值"
        else -> null
    }
}
