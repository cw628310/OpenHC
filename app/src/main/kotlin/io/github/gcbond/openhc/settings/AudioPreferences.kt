package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioTransport
import io.github.gcbond.openhc.core.dmsdp.audio.MicProfile
import io.github.gcbond.openhc.core.dmsdp.audio.PcmVerdict
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneRef
import io.github.gcbond.openhc.core.session.AudioSettings
import io.github.gcbond.openhc.core.session.MicSettings
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.media.AudioTuning

/**
 * 声音相关的设置（单独一个 SharedPreferences 文件）。改动在下一次连接时生效。任意线程可读写。
 *
 * 编码默认 PCM（延迟比 AAC 低），配合按手机的兜底：某台手机在 PCM 下不出声，就记下来、下次连接对它改声明 AAC
 * （见 [PcmFallbackBook]），设置页能看到并恢复。用户自己选了 AAC 就一律 AAC。传输方式、多声道分流、低延迟输出
 * 是给真机实验用的调试开关，平时保持默认。
 */
class AudioPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    init {
        migrateStreamsOnce()
        lockMediaStreamAuto()
    }

    /**
     * 媒体声道固定「自动」。
     *
     * 手选任何声道号都会走老接口 `AudioTrack(streamType, …)` 建音轨，系统把用途记成 `USAGE_UNKNOWN`
     * （见 [io.github.gcbond.openhc.platform.media.PcmTrack]）。用途不明时音频策略按默认策略处理，
     * 路由会随并发情况漂——福特 Sync+ 实测（13:12、13:21 两次 `dumpsys audio`）：媒体音轨是
     * `usage=USAGE_UNKNOWN`，听感就是「有时正常、有时音质变、有时只剩一个喇叭」；改回自动后变成
     * `USAGE_MEDIA + CONTENT_TYPE_MUSIC`，和车机自带音乐一字不差。
     *
     * 所以每次启动都收敛一次，旧设置或界面误选都拉不回来。导航声道仍可在设置页手动指定。
     */
    private fun lockMediaStreamAuto() {
        if (prefs.getInt(KEY_MEDIA_STREAM, AudioStreamChoice.AUTO) == AudioStreamChoice.AUTO) return
        prefs.edit { putInt(KEY_MEDIA_STREAM, AudioStreamChoice.AUTO) }
        Log.i(TAG, "媒体声道设置不是「自动」，已改回自动：手选声道号会让系统把用途记成未知，声音会时好时坏")
    }

    /**
     * 一次性把声道设置收敛到实测值（对齐 DuerOS / LINCOLN 车机的做法，避免声音在媒体/导航之间乱跳）。
     *
     * 历史设置里可能残留各种声道号，旧版本还默认「自动」；这里只做一次：
     * 1. 先把媒体、导航都重置回「自动」，媒体因此走 `USAGE_MEDIA`，系统按标准映射到 3 号；
     * 2. 再把导航钉到车机独立导航声道 11 号。
     *
     * 之后用户自己在设置页改过的值不会被覆盖（迁移键已置位）。
     */
    private fun migrateStreamsOnce() {
        if (!prefs.getBoolean(KEY_STREAM_AUTO_MIGRATED, false)) {
            prefs.edit {
                putInt(KEY_MEDIA_STREAM, AudioStreamChoice.AUTO)
                putInt(KEY_NAVIGATION_STREAM, AudioStreamChoice.AUTO)
                putBoolean(KEY_STREAM_AUTO_MIGRATED, true)
            }
        }
        if (!prefs.getBoolean(KEY_NAV_STREAM_MIGRATED, false)) {
            // 不再默认把导航钉到 11 号：那是长安 / DuerOS / LINCOLN 车机的独立导航声道，
            // 福特 Sync+ 等改装主板上 11 号只接了中置单声道，导航/提示音会被放成「只有一个喇叭、音质不对」。
            // 默认保持自动（立体声），确实需要独立导航声道的车机由用户在设置里手动选。
            prefs.edit { putBoolean(KEY_NAV_STREAM_MIGRATED, true) }
        }
        // 一次性把「之前被钉成 11 号」的机器重置回自动：这批福特 Sync+ 用户的单喇叭就是这么来的。
        // 若你的车机确实是长安且 11 号声道正常，在设置页重新选回 11 即可，此迁移只跑一次。
        if (!prefs.getBoolean(KEY_NAV_STREAM_AUTO_RESET, false)) {
            if (prefs.getInt(KEY_NAVIGATION_STREAM, AudioStreamChoice.AUTO) == CAR_NAVIGATION_STREAM) {
                prefs.edit { putInt(KEY_NAVIGATION_STREAM, AudioStreamChoice.AUTO) }
            }
            prefs.edit { putBoolean(KEY_NAV_STREAM_AUTO_RESET, true) }
        }
    }

    /** 把手机的声音放到车机上（向手机声明扬声器）。默认开。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /** 向手机要的编码。默认 PCM；只有明确选过 AAC 才是 AAC。 */
    var codec: AudioCodec
        get() = if (prefs.getString(KEY_CODEC, null) == VALUE_AAC) AudioCodec.AAC else AudioCodec.PCM
        set(value) = prefs.edit { putString(KEY_CODEC, if (value == AudioCodec.AAC) VALUE_AAC else VALUE_PCM) }

    /** 调试：SETUP 里提议的传输方式。默认 TCP。 */
    var transport: AudioTransport
        get() = if (prefs.getString(KEY_TRANSPORT, null) == VALUE_UDP) AudioTransport.UDP else AudioTransport.TCP
        set(value) = prefs.edit { putString(KEY_TRANSPORT, if (value == AudioTransport.UDP) VALUE_UDP else VALUE_TCP) }

    /** 调试：声明多音频总线（导航语音单独一路、走导航声道）。默认开；关掉就回到所有声音混在媒体一路。 */
    var multiBus: Boolean
        get() = prefs.getBoolean(KEY_MULTI_BUS, true)
        set(value) = prefs.edit { putBoolean(KEY_MULTI_BUS, value) }

    /**
     * 声音延后（毫秒）：在最低缓冲之上多攒这么多，声音整体往后挪。默认 0（最低）。
     * 声音比画面早时往上调；只认 [DELAY_CHOICES] 里的值，别的按 0。
     */
    var delayMillis: Int
        get() = prefs.getInt(KEY_DELAY, 0).takeIf { it in DELAY_CHOICES } ?: 0
        set(value) = prefs.edit { putInt(KEY_DELAY, if (value in DELAY_CHOICES) value else 0) }

    /** 调试：安卓 8.0 起向系统要低延迟的输出路径。默认开；关掉用来对比延迟。 */
    var lowLatency: Boolean
        get() = prefs.getBoolean(KEY_LOW_LATENCY, true)
        set(value) = prefs.edit { putBoolean(KEY_LOW_LATENCY, value) }

    /** 音乐（媒体那一路）放到车机的哪个声道：自动（默认）或 1～40 号，见 [AudioStreamChoice]。 */
    var mediaStream: Int
        get() = AudioStreamChoice.normalize(prefs.getInt(KEY_MEDIA_STREAM, AudioStreamChoice.AUTO))
        set(value) = prefs.edit { putInt(KEY_MEDIA_STREAM, AudioStreamChoice.normalize(value)) }

    /** 导航播报那一路放到车机的哪个声道：自动（默认）或 1～40 号，见 [AudioStreamChoice]。 */
    var navigationStream: Int
        get() = AudioStreamChoice.normalize(prefs.getInt(KEY_NAVIGATION_STREAM, AudioStreamChoice.AUTO))
        set(value) = prefs.edit { putInt(KEY_NAVIGATION_STREAM, AudioStreamChoice.normalize(value)) }

    /** 通话（对方的声音）那一路放到车机的哪个声道：自动（默认）或 1～40 号，见 [AudioStreamChoice]。 */
    var callStream: Int
        get() = AudioStreamChoice.normalize(prefs.getInt(KEY_CALL_STREAM, AudioStreamChoice.AUTO))
        set(value) = prefs.edit { putInt(KEY_CALL_STREAM, AudioStreamChoice.normalize(value)) }

    /**
     * 导航播报的增益（dB）：0 为原样，往上 1～[MAX_NAVIGATION_GAIN_DB]。只认 [NAVIGATION_GAIN_CHOICES] 里的值。
     *
     * 车机导航声道的音量归车机管，很多改装主板那一档偏小；这里在车机侧把导航那一路的电平抬高，
     * 不动车机的音量档。超过满幅的部分由播放器的软限幅渐近压缩，不会硬破音。
     */
    var navigationGainDb: Int
        get() = prefs.getInt(KEY_NAVIGATION_GAIN, 0).takeIf { it in NAVIGATION_GAIN_CHOICES } ?: 0
        set(value) = prefs.edit { putInt(KEY_NAVIGATION_GAIN, if (value in NAVIGATION_GAIN_CHOICES) value else 0) }

    /**
     * 通话时对方的声音压低多少 dB（0 为不压，最大 [MAX_CALL_ATTENUATION_DB]）。只认 [CALL_ATTENUATION_CHOICES] 里的值。
     *
     * 车机通话音量是给车主自己说话准备的，对方的声音常常偏大；这里只把对方那一路调低，车机麦克风送出去的音量不变。
     */
    var callAttenuationDb: Int
        get() = prefs.getInt(KEY_CALL_ATTENUATION, 0).takeIf { it in CALL_ATTENUATION_CHOICES } ?: 0
        set(value) = prefs.edit { putInt(KEY_CALL_ATTENUATION, if (value in CALL_ATTENUATION_CHOICES) value else 0) }

    /** 导航增益的倍数（1.0 = 原样），传给播放器。 */
    val navigationGainFactor: Float get() = dbToFactor(navigationGainDb)

    /** 通话时对方声音的倍数（1.0 = 原样，越小越小声），传给播放器。 */
    val callAttenuationFactor: Float get() = dbToFactor(-callAttenuationDb)

    private fun dbToFactor(db: Int): Float = if (db == 0) 1f else Math.pow(10.0, db / 20.0).toFloat()

    /**
     * 左声道的补偿倍数（%）：车机左声道功放偏小时把它放大，100 为原样。
     * 手机送来的立体声两声道电平一样，左右不平衡出在车机放大器上，只能在车机侧补。
     * 只认 [LEFT_GAIN_CHOICES] 里的值，别的按 100。
     */
    var leftGainPercent: Int
        get() = prefs.getInt(KEY_LEFT_GAIN, 100).takeIf { it in LEFT_GAIN_CHOICES } ?: 100
        set(value) = prefs.edit { putInt(KEY_LEFT_GAIN, if (value in LEFT_GAIN_CHOICES) value else 100) }

    /** 三段均衡（dB）：低/中/高音，0 为原样；只认 [EQ_CHOICES] 里的值。挂到每条音轨的 session 上。 */
    var bassDb: Int
        get() = prefs.getInt(KEY_EQ_BASS, 0).takeIf { it in EQ_CHOICES } ?: 0
        set(value) = prefs.edit { putInt(KEY_EQ_BASS, if (value in EQ_CHOICES) value else 0) }

    var midDb: Int
        get() = prefs.getInt(KEY_EQ_MID, 0).takeIf { it in EQ_CHOICES } ?: 0
        set(value) = prefs.edit { putInt(KEY_EQ_MID, if (value in EQ_CHOICES) value else 0) }

    var trebleDb: Int
        get() = prefs.getInt(KEY_EQ_TREBLE, 0).takeIf { it in EQ_CHOICES } ?: 0
        set(value) = prefs.edit { putInt(KEY_EQ_TREBLE, if (value in EQ_CHOICES) value else 0) }

    /**
     * 导航播报那一路是否自己向系统申请音频焦点。默认开。
     *
     * 关掉后导航 TTS 走独立声道，完全不申请焦点，靠车机 HAL / AudioPolicy 混音；
     * 导航声道设成厂商独立号、音乐走 3 号时，这样可以避免来回申请焦点和重复压低。
     */
    var navigationRequestsFocus: Boolean
        get() = prefs.getBoolean(KEY_NAV_FOCUS, true)
        set(value) = prefs.edit { putBoolean(KEY_NAV_FOCUS, value) }

    /**
     * 导航 / 语音助手等短暂声音压低音乐到多少比例（0.05～1.0）。
     * 默认 0.333（CarLife DualNormal 的 1/3）；只在系统不会自动压低的车上生效。
     */
    var duckRatio: Float
        get() = prefs.getFloat(KEY_DUCK_RATIO, 0.333f).coerceIn(0.05f, 1f)
        set(value) = prefs.edit { putFloat(KEY_DUCK_RATIO, value.coerceIn(0.05f, 1f)) }

    /** 车机麦克风交给手机（打电话、语音助手）。默认开；没有录音权限时照样不声明。 */
    var micEnabled: Boolean
        get() = prefs.getBoolean(KEY_MIC_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_MIC_ENABLED, value) }

    /**
     * 调试：向手机声明麦克风能力（16kHz 单声道 PCM）。默认开，手机会要 PCM；关掉就不声明能力，
     * 手机按自己的默认参数要（可能要 AAC），用来对比。
     */
    var micDeclareProfile: Boolean
        get() = prefs.getBoolean(KEY_MIC_PROFILE, true)
        set(value) = prefs.edit { putBoolean(KEY_MIC_PROFILE, value) }

    /** 开始连接前是否已经自动申请过一次录音权限（之后只在设置页里由用户主动申请）。 */
    var micPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_MIC_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_MIC_ASKED, value) }

    /** 下一次连接的麦克风设置：关掉或没有录音权限时为 null（不声明麦克风，手机用自己的）。 */
    fun micSettings(permissionGranted: Boolean): MicSettings? =
        if (micEnabled && permissionGranted) MicSettings(if (micDeclareProfile) MicProfile.PCM_16K_MONO else null) else null

    /** 按手机记下的 PCM 结果（读的是当前快照）。 */
    fun pcmFallbacks(): PcmFallbackBook = synchronized(LOCK) { PcmFallbackBook.decode(prefs.getString(KEY_PCM_BOOK, null)) }

    /** 记一次 PCM 判定（协议线程上调用），返回这台手机更新后的记录。 */
    fun recordPcmVerdict(key: String, name: String?, verdict: PcmVerdict, nowMillis: Long): PcmPhoneRecord = synchronized(LOCK) {
        val book = PcmFallbackBook.decode(prefs.getString(KEY_PCM_BOOK, null))
        val record = book.record(key, name, verdict, nowMillis)
        prefs.edit { putString(KEY_PCM_BOOK, book.encode()) }
        record
    }

    /** 设置页「恢复 PCM」：忘掉这台手机的记录。 */
    fun forgetPcmFallback(key: String) = synchronized(LOCK) {
        val book = PcmFallbackBook.decode(prefs.getString(KEY_PCM_BOOK, null))
        book.forget(key)
        prefs.edit { putString(KEY_PCM_BOOK, book.encode()) }
    }

    /** 要用 UDP 传声音的手机（它们不走 TCP 方式的声音连接，见 [AudioSettings]）：条目是「编号@HiCar 版本」，旧条目只有编号。 */
    fun udpPhones(): Set<String> = synchronized(LOCK) { prefs.getStringSet(KEY_UDP_PHONES, null)?.toSet() ?: emptySet() }

    /**
     * 记下一台要用 UDP 的手机（协议线程上调用）：同一台手机以前的条目（别的 HiCar 版本）换成这一条；
     * 最多记 [MAX_UDP_PHONES] 台，多了清掉重记。
     */
    fun addUdpPhone(phone: PhoneRef) = synchronized(LOCK) {
        val now = prefs.getStringSet(KEY_UDP_PHONES, null)?.toMutableSet() ?: HashSet()
        now.removeAll { PhoneRef.entryOf(it, phone.key) }
        if (now.size >= MAX_UDP_PHONES) now.clear()
        now += phone.listEntry
        prefs.edit { putStringSet(KEY_UDP_PHONES, now) }
    }

    /** 下一次连接的音频设置；关掉声音时为 null（不声明扬声器，声音留在手机上）。 */
    fun toSettings(): AudioSettings? = if (enabled) {
        AudioSettings(transport, codec, multiBus, if (codec == AudioCodec.PCM) pcmFallbacks().aacPhones() else emptySet(), udpPhones())
    } else {
        null
    }

    /** 下一次连接的播放参数：缓冲默认最低，加上声音延后；音乐、导航、通话各放到哪个声道。 */
    fun playbackTuning(): AudioTuning = AudioTuning(
        extraDelayMillis = delayMillis,
        lowLatency = lowLatency,
        mediaStream = mediaStream,
        navigationStream = navigationStream,
        callStream = callStream,
    )

    companion object {
        /** 设置页给的「声音延后」档位（毫秒），0 是最低。 */
        val DELAY_CHOICES = listOf(0, 50, 100, 150, 200, 300)

        /** 左声道补偿的档位（%）。超过 200 会明显削波，不再往上给。 */
        val LEFT_GAIN_CHOICES = listOf(100, 110, 120, 130, 140, 150, 175, 200)

        /** 均衡的档位（dB）。+6dB 往上容易和左声道补偿叠加削波，不再给更大。 */
        val EQ_CHOICES = listOf(-6, -4, -2, 0, 2, 4, 6)

        /** 导航增益的档位（dB）。再大就和均衡、左声道补偿叠加到满是限幅了。 */
        val NAVIGATION_GAIN_CHOICES = listOf(0, 3, 6, 9, 12, 15, 18, 24)
        const val MAX_NAVIGATION_GAIN_DB = 24

        /** 通话时对方声音压低的档位（dB）。压太多听不清对方说话。 */
        val CALL_ATTENUATION_CHOICES = listOf(0, 3, 6, 9, 12, 15, 18)
        const val MAX_CALL_ATTENUATION_DB = 18

        /** 记录的读改写在协议线程和界面线程上都会发生。 */
        private val LOCK = Any()

        /** 车机独立导航声道的实测值（DuerOS / LINCOLN 车机为 11）。 */
        private const val CAR_NAVIGATION_STREAM = 11

        private const val TAG = "OpenHC-Audio"
        private const val FILE = "openhc-audio"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_CODEC = "debug_codec"
        private const val KEY_TRANSPORT = "debug_transport"
        private const val KEY_UDP_PHONES = "udp_phones"
        private const val MAX_UDP_PHONES = 32
        private const val KEY_MULTI_BUS = "debug_multi_bus"
        private const val KEY_DELAY = "delay_millis"
        private const val KEY_LEFT_GAIN = "left_gain_percent"
        private const val KEY_EQ_BASS = "eq_bass_db"
        private const val KEY_EQ_MID = "eq_mid_db"
        private const val KEY_EQ_TREBLE = "eq_treble_db"
        private const val KEY_LOW_LATENCY = "debug_low_latency"
        private const val KEY_MEDIA_STREAM = "media_stream"
        private const val KEY_NAVIGATION_STREAM = "navigation_stream"
        private const val KEY_CALL_STREAM = "call_stream"
        private const val KEY_NAVIGATION_GAIN = "navigation_gain_db"
        private const val KEY_CALL_ATTENUATION = "call_attenuation_db"
        private const val KEY_STREAM_AUTO_MIGRATED = "stream_auto_migrated_v1"
        private const val KEY_NAV_STREAM_MIGRATED = "nav_stream_11_migrated_v1"
        private const val KEY_NAV_STREAM_AUTO_RESET = "nav_stream_auto_reset_v423"
        private const val KEY_NAV_FOCUS = "navigation_requests_focus"
        private const val KEY_DUCK_RATIO = "duck_ratio"
        private const val KEY_MIC_ENABLED = "mic_enabled"
        private const val KEY_MIC_PROFILE = "debug_mic_profile"
        private const val KEY_MIC_ASKED = "mic_permission_asked"
        private const val KEY_PCM_BOOK = "pcm_fallback_v1"
        private const val VALUE_PCM = "pcm"
        private const val VALUE_AAC = "aac"
        private const val VALUE_TCP = "tcp"
        private const val VALUE_UDP = "udp"
    }
}
