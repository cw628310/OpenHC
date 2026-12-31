package io.github.gcbond.openhc.audio

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.gcbond.openhc.core.dmsdp.audio.AudioBus
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEndReason
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.CarAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.ControlAudioSupersede
import io.github.gcbond.openhc.core.dmsdp.audio.LaneRouteStickiness
import io.github.gcbond.openhc.core.dmsdp.audio.PcmByteOrder
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.media.AudioFocusController
import io.github.gcbond.openhc.platform.media.AudioFocusPolicy
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioTuning
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.media.CallVolumeGate
import io.github.gcbond.openhc.settings.AudioPreferences
import java.io.Closeable
import java.util.EnumMap

/**
 * 一次连接的声音出口：接会话的音频回调（都在协议线程上），按数据会话里的每一路（SSRC）和它该放的通道各建一个
 * [AudioPlayer]：媒体、导航、提示与语音、通话各用各的音轨用途，导航放完不影响音乐。调试构建顺带把原始字节和识别结果
 * 写进抓包文件（[AudioCapture]）。日志标签 `OpenHC-Audio`。
 *
 * - 播放器在这一路第一包音频到来时才建（采样参数取自那次数据会话，编码按载荷判断的实际编码），数据会话结束或数据连接断开就关。
 *   识别时判为「不像声音」的载荷不放，免得放出噪声。缓冲参数在连接开始时读一次设置。
 * - 音频焦点（[AudioFocusController]）：手机的焦点消息、各路开始和停止出声、手机的通话状态（来电 / 通话中 / 挂断）和
 *   语音助手状态交给它，它决定申请和放弃；车机别的应用抢走焦点时它让我们压低或静音，并经 [tellPhone] 告诉手机暂停或恢复；
 *   来电和通话中媒体在本地静音，挂断后恢复。
 * - 声明 PCM 时的判定（[AudioEvent.CodecVerdict]）按手机记进设置（[AudioPreferences.recordPcmVerdict]），
 *   「不出声」的手机下次连接改声明 AAC。
 * - 每一路每 [STATS_EVERY] 包记一行统计，带我们这边的延迟拆分。
 */
internal class AudioOutput(
    context: Context,
    private val attemptId: Int,
    /** 无线连接：音乐和导航多垫 [WIRELESS_CUSHION_MILLIS]（[AudioTuning.withCushion]），电话、提示与语音、铃声不垫。 */
    private val wireless: Boolean = false,
    /** 我们是不是在替手机拿着媒体焦点，变化时在焦点线程上回调（媒体按钮会话跟着它建和关）。 */
    private val mediaFocusChanged: (Boolean) -> Unit = {},
    /** 把车机的焦点变化告诉手机（实现方投到协议线程上发）。 */
    private val tellPhone: (CarAudioFocus) -> Unit,
) : AudioStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val lock = Any()
    private val prefs = AudioPreferences(app)
    private val tuning: AudioTuning = prefs.playbackTuning()

    /** 左声道补偿倍数（设置里选的档位），补偿车机左声道功放偏小。 */
    private val leftGain: Float = prefs.leftGainPercent / 100f

    /** 三段均衡（毫贝），挂到每条音轨的 session 上；全 0 表示不开。 */
    private val bassMb = prefs.bassDb * 100
    private val midMb = prefs.midDb * 100
    private val trebleMb = prefs.trebleDb * 100

    /** 导航那一路的整路增益（设置里「导航增益」，1.0 = 原样）：只在车机侧抬电平，不动车机的音量档。 */
    private val navigationGain: Float = prefs.navigationGainFactor

    /** 通话时对方声音的倍数（设置里「对方声音压低」，1.0 = 原样）：只压这一路，麦克风送出去的音量不变。 */
    private val callGain: Float = prefs.callAttenuationFactor

    /** 这一路的整路增益：导航（含语音助手播报）抬高，通话压小，其余原样。 */
    private fun gainFor(usage: AudioUsage): Float = when (usage) {
        AudioUsage.NAVIGATION, AudioUsage.ASSISTANT -> navigationGain
        AudioUsage.CALL -> callGain
        else -> 1f
    }

    /**
     * 播视频时的音乐参数：**中等厚度**，兼顾音画同步和不断音。
     *
     * 不能直接用默认那套：默认起播 80ms、音轨 40ms，是给「纯听音乐、延迟越低越好」准备的。
     * 无线链路抖动比这大，缓冲薄到 80ms 会频繁欠载、重新起播，听起来声音抢在画面前面，
     * 而且欠载重建会占着低延迟输出路径，和视频解码抢 CPU，画面跟着卡。
     *
     * 也不能用纯音乐的厚缓冲（无线还要再多垫 [WIRELESS_CUSHION_MILLIS]）：总延迟接近一秒，
     * 就是音画不同步。这里取中间值，并且**不申请低延迟输出**，让系统用普通缓冲，抗抖动更稳。
     *
     * 数值沿用 android4 分支实测调出来的一套（那边在安卓 5.1 车机上验证过）。
     */
    private val videoTuning: AudioTuning = prefs.playbackTuning().let {
        AudioTuning(
            startMillis = 250,
            targetMillis = 350,
            maxMillis = 800,
            trackMillis = 150,
            startWindowMillis = 0,
            trimHoldMillis = 600_000,
            extraDelayMillis = it.extraDelayMillis,
            lowLatency = false,
            mediaStream = it.mediaStream,
            navigationStream = it.navigationStream,
            callStream = it.callStream,
        )
    }

    /** 控制连接连续音频：纯音乐用厚缓冲，吸收换号和 TCP 到达抖动。 */
    private val continuousTuning = AudioTuning(
        startMillis = 1_000,
        targetMillis = 1_500,
        maxMillis = 3_000,
        trackMillis = 300,
        startWindowMillis = 0,
        trimHoldMillis = 600_000,
        extraDelayMillis = tuning.extraDelayMillis,
        lowLatency = false,
        mediaStream = tuning.mediaStream,
        navigationStream = tuning.navigationStream,
        callStream = tuning.callStream,
    )

    /** 导航是短句，使用比音乐短、比默认厚的独立缓冲。 */
    private val navigationTuning = AudioTuning(
        startMillis = 500,
        targetMillis = 800,
        maxMillis = 1_500,
        trackMillis = 150,
        startWindowMillis = 0,
        trimHoldMillis = 600_000,
        extraDelayMillis = tuning.extraDelayMillis,
        lowLatency = false,
        mediaStream = tuning.mediaStream,
        navigationStream = tuning.navigationStream,
        callStream = tuning.callStream,
    )

    /** lane 稳定判定：multiBus 关时，所有包都可能报 MEDIA，只能靠收包时序区分音乐和导航。 */
    private data class LaneKey(val session: String, val lane: Long)

    private val laneLastAt = HashMap<LaneKey, Long>()
    private val laneRun = HashMap<LaneKey, Int>()
    private val laneUsage = HashMap<LaneKey, AudioUsage>()

    /**
     * 这一路「按导航判」的判定到期时间（只用于 [laneUsage] 里靠导航优先窗口判成 NAVIGATION 的 lane）。
     *
     * 以前只写不删：手机请求过一次导航/助手焦点（窗口 2.5 秒），窗口内还在收包的那一路就被记成导航，
     * 之后一直按导航放——导航声道（默认 11 号，厂商扩展声道）在不少车机上只有中置/单声道、音色也和媒体不同，
     * 听感就是「声音突然只有一个喇叭响、音质也变了」，而且不重连不会自己回来。窗口过了重新判一次就能回媒体。
     */
    private val laneNavUntil = HashMap<LaneKey, Long>()

    /**
     * 被判成导航、却一直在持续出声的路（多声道分流开时 route 由手机 SSRC 决定，没有「放太久就降级」的兜底）。
     *
     * 实测福特 Sync+ 上，第 0 路被标成导航后 19 分钟送了 5 万包（明显是持续音而非导航短句），
     * 它每出声一次就申请导航焦点压低真正的音乐，音乐被一路压到没声。这里对连续出声超过
     * [NAV_CONTINUOUS_PACKETS] 的导航流降级为媒体：回到立体声媒体声道，也不再反复抢焦点。
     */
    private val navContinuousDemoted = HashSet<LaneKey>()
    private var musicLane: LaneKey? = null
    private val navDemoted = HashSet<LaneKey>()
    private var navUntil = 0L

    /** 分流焦点消息是否已经触发过一次「把误建的媒体流重建成导航流」。 */
    private var splitRerouted = false

    /** 抓包到第一次有音频回调时才建（没声明扬声器、手机没要声音的连接不用开线程和文件）。 */
    private var capture: AudioCapture? = null

    /** 一路一个播放器：键是（数据会话、SSRC、通道）。 */
    private val streams = LinkedHashMap<StreamKey, Stream>()

    /** 已经记过「分流时媒体锁定不搬音轨」日志的路，每路只记一次，免得按包刷屏。 */
    private val mediaRouteLocked = HashSet<StreamKey>()
    /** 已经报过「放不了」的格式（会话 + 采样参数），只用来避免日志刷屏，不再用来禁整个会话。 */
    private val unsupportedLogged = HashSet<String>()

    /** 焦点决定的各用途音量（新建的播放器也照这个设）。 */
    private val volumes = EnumMap<AudioUsage, Float>(AudioUsage::class.java)

    /** 最近一次收到控制连接上的声音的时间（elapsedRealtime）；在 [lock] 里读写。 */
    private var lastControlAudioAt = Long.MIN_VALUE / 2

    /** 最近一次收到数据连接上声音的时间（elapsedRealtime），从没收到过是 [ControlAudioSupersede.NEVER]；在 [lock] 里读写。 */
    private var lastDataAudioAt = ControlAudioSupersede.NEVER

    /** 因为数据连接已经在送、丢掉控制连接那一路声音的包数（只记第一包和统计行）。 */
    private var supersededPackets = 0L
    private var focus: AudioFocusController? = null
    private var closed = false
    private var muted = 0L

    /** 导航那一路是不是正在出声；只在安卓 8.0 以下由我们自己压低音乐时用。 */
    private var navigationSounding = false

    /** 主线程 Handler：焦点丢失后的短暂宽限计时用。 */
    private val main = Handler(Looper.getMainLooper())

    /** 还没到点的「音乐静音」任务；宽限期内焦点又回来就撤掉它。 */
    private var muteTask: Runnable? = null

    /**
     * 还没到点的「告诉手机暂停」任务。车机焦点被别的应用短暂抢一下时，先不惊动手机；
     * 宽限期内焦点回来就撤掉它，手机根本没收到暂停，也就没有恢复慢的问题。
     */
    private var phonePauseTask: Runnable? = null

    /** 已经告诉过手机暂停 / 停下 / 压低、还没告诉它接着放。拿回焦点时据此决定要不要发恢复。 */
    private var phoneToldLoss = false

    /**
     * 安卓 8.0 起系统会自己压低；更老的系统在导航申请焦点时由焦点策略压低。
     * 只有「导航不申请焦点 + 安卓 8.0 以下」才需要这里手动压低，避免和焦点策略重复压两次。
     */
    private val manualNavigationDuck =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O && !prefs.navigationRequestsFocus

    /**
     * 视频是不是在播（决定音乐用厚缓冲还是薄缓冲）。
     *
     * 视频链路只要十几毫秒，音频厚缓冲却要一秒多，差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
     * 播视频时音乐改用薄缓冲，纯听音乐时用厚缓冲保证不断音。
     */
    @Volatile
    private var videoActive = false

    /**
     * 一个播放器对应的一路声音。[lane] 是这一路的编号（[AudioPacket.lane]，见 [AudioBus.lane]）：手机往一路声音里混进
     * 提示音之类时，SSRC 高 16 位的用途会变（例如 1 → 4097、1 → 0），SSRC 的附加标志位也会来回换，这些都还是同一路，
     * 要接着用原来的播放器，不然会同时有两个播放器交替放空。载荷带包尾路号时只按包尾分路。
     *
     * [route] 不参与查找，只用来给日志取名字和记这一路当前的声道：微信语音这类 VoIP 的用途位会在一句话中间
     * 在 2（通话）和 0（不带）之间来回抖，拿 route 当 key 会建出两个播放器、把同一份声音切成两半，
     * 听感是一句话重复好几遍（实测踩到）。真的换了声道（例如第 0 路从导航换成语音助手）由 [streamFor] 重建。
     */
    private data class StreamKey(val dataSessionId: String, val lane: Long, val route: AudioRoute = AudioRoute.MEDIA)

    /** 一路声音。[sounding] 跟着播放器的「开始出声 / 放空」走，焦点按它算这个用途还在不在响。 */
    private inner class Stream(val key: StreamKey, val usage: AudioUsage) : AudioPlayer.Listener {
        /** 建出来的时刻（[SystemClock.elapsedRealtime]），用途抖动窗口从这里算。 */
        val bornAt = SystemClock.elapsedRealtime()
        lateinit var player: AudioPlayer
        var packets = 0L
        private var sounding = false
        private var finished = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            Log.i(TAG, "[$attemptId] ${label()}播放器：$event")
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> sound(true)
                is AudioPlayer.Event.Starved -> sound(false)
                is AudioPlayer.Event.Failed -> if (event.fatal) sound(false)
                else -> Unit
            }
            if (key.route == AudioRoute.NAVIGATION) {
                when (event) {
                    is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> duckForNavigation(true)
                    is AudioPlayer.Event.Starved -> duckForNavigation(false)
                    else -> Unit
                }
            }
        }

        /**
         * 播放器线程和关闭它的线程都会调：在这一路的锁里翻状态并交给焦点控制（它只是投递，不阻塞），保证同一路的
         * 开始、停止按顺序到。锁的先后固定是「这一路 → [lock]」，持有 [lock] 时不碰这一路的锁。关掉之后不再算出声。
         */
        @Synchronized
        fun sound(on: Boolean) {
            if (on == sounding || (on && finished)) return
            sounding = on
            // 通话那一路在响时，车机音量键要改成调通话音量（见 [CallVolumeGate]）。跟焦点无关，先报。
            if (usage == AudioUsage.CALL) CallVolumeGate.setCallTrack(this@AudioOutput, on)
            val controller = focusController() ?: return
            if (on) controller.soundStarted(usage) else controller.soundStopped(usage)
        }

        /** 关掉这一路。不要在持有 [lock] 时调用。 */
        fun finish() {
            synchronized(this) { finished = true }
            sound(false)
            player.close()
        }

        fun label(): String = "${key.route.label}（${AudioBus.laneLabel(key.lane)}）"
    }

    override fun onAudioEvent(event: AudioEvent) {
        Log.i(TAG, "[$attemptId] $event")
        capture()?.onEvent(event)
        when (event) {
            is AudioEvent.PhoneFocus -> onPhoneFocus(event.message)
            is AudioEvent.PhoneCallState -> {
                val phase = when (event.phase) {
                    PhoneCallPhase.IDLE -> AudioFocusPolicy.CallPhase.IDLE
                    PhoneCallPhase.RINGING -> AudioFocusPolicy.CallPhase.RINGING
                    PhoneCallPhase.ACTIVE -> AudioFocusPolicy.CallPhase.ACTIVE
                    null -> null
                }
                if (phase != null) {
                    // 手机报来电 / 通话中：车机音量键改成调通话音量（见 [CallVolumeGate]）。
                    CallVolumeGate.setCallPhase(this, phase != AudioFocusPolicy.CallPhase.IDLE)
                    focusController()?.callStateChanged(phase)
                }
            }
            is AudioEvent.PhoneVoiceState -> focusController()?.assistantStateChanged(event.active, voiceIsSeparate())
            is AudioEvent.StreamRouted ->
                if (event.unknownUsage) Log.w(TAG, "[$attemptId] SSRC ${event.ssrc} 带的用途 ${event.usage} 不认识，按媒体放")
            is AudioEvent.CodecVerdict -> onVerdict(event)
            is AudioEvent.TransportFallback -> event.phone?.let { phone ->
                prefs.addUdpPhone(phone)
                Log.i(TAG, "[$attemptId] $event；记下这台手机，下次连接直接用 UDP")
            }
            is AudioEvent.Ended -> {
                stopSession(event.stream.dataSessionId, "数据会话结束（${event.reason.label}）")
                // 手机拆掉数据会话就是不放了：焦点一并放掉（通话中的通话焦点除外），它重新出声时会再要；被新的替换时不放。
                // 例外：声音正在走控制连接时（老鸿蒙），手机每隔几秒就拆一次没连上的数据会话，声音却一直在放，这时不放焦点，
                // 焦点跟着控制连接那一路的出声、停声走。只看最近 [CONTROL_AUDIO_ACTIVE_MS] 内有没有收到：纯血鸿蒙只在数据连接
                // 连上前从控制连接送一点，之后照常放焦点。
                if (event.reason == AudioEndReason.PEER_TEARDOWN || event.reason == AudioEndReason.LISTEN_FAILED) {
                    val since = SystemClock.elapsedRealtime() - synchronized(lock) { lastControlAudioAt }
                    if (since > CONTROL_AUDIO_ACTIVE_MS) synchronized(lock) { focus }?.dataSessionEnded()
                }
            }
            is AudioEvent.PeerClosed -> stopSession(event.stream.dataSessionId, "数据连接断开")
            else -> Unit
        }
    }

    override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
        capture()?.onRawData(stream, data, offset, length)
    }

    override fun onAudioPacket(packet: AudioPacket) {
        val stale = ArrayList<Stream>(0)
        try {
            deliver(packet, stale)
        } finally {
            for (stream in stale) stream.finish()
        }
    }

    /** 在 [lock] 里找到（或建好）这一路、送进播放器；要关掉的旧播放器放进 [stale]，由调用方出锁之后关。 */
    private fun deliver(packet: AudioPacket, stale: MutableList<Stream>) {
        synchronized(lock) {
            if (closed) return
            if (!packet.playable) {
                muted++
                if (muted == 1L) Log.w(TAG, "[$attemptId] 载荷不像声音（多半还有一层没解开），静音不放；看分帧识别的日志和抓包")
                return
            }
            val control = packet.stream.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)
            val now = SystemClock.elapsedRealtime()
            // 声明了多音频总线时，core 已按 SSRC 里的 bus/usage 做确定性路由；只有没声明时才需要看收包时序猜。
            if (!prefs.multiBus && packet.route == AudioRoute.MEDIA) {
                noteLane(LaneKey(packet.stream.dataSessionId, packet.lane), now)
            }
            if (control) {
                lastControlAudioAt = now
            } else {
                lastDataAudioAt = now
            }
            // 数据连接已经在送声音时，控制连接那一路送的是同一份声音，丢掉，免得两个播放器各放一遍（见 ControlAudioSupersede）。
            if (ControlAudioSupersede.drop(control, now, lastDataAudioAt)) {
                supersededPackets++
                if (supersededPackets == 1L) {
                    // 之前从控制连接建出来的播放器也一起关掉：它里面还攒着同一份声音的旧数据，留着会继续放一遍。
                    val dup = streams.values.filter { it.key.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID) }
                    for (stream in dup) streams.remove(stream.key)
                    stale += dup
                    Log.i(
                        TAG,
                        "[$attemptId] 数据连接已经在送声音，控制连接那一路是重复的，丢掉不放" +
                            if (dup.isEmpty()) "（累计在统计里）" else "（关掉控制连接的 ${dup.size} 个播放器）",
                    )
                }
                return
            }
            val stream = streamFor(packet, stale) ?: return
            val target = stream.player
            when (packet.codec) {
                AudioCodec.PCM -> target.queuePcm(
                    packet.data, packet.offset, packet.length, packet.byteOrder == PcmByteOrder.BIG_ENDIAN,
                )
                AudioCodec.AAC -> target.queueAac(packet.data, packet.offset, packet.length)
            }
            stream.packets++
            // 多声道分流开时，一路被标成导航就没有降级兜底；导航是短句，连续出声超阈值说明是持续音
            // 被误判，降级为媒体——回立体声媒体声道，也不再反复抢焦点压低真正的音乐（福特 Sync+ 19 点无声的真因）。
            if (stream.usage == AudioUsage.NAVIGATION && stream.packets >= NAV_CONTINUOUS_PACKETS) {
                val key = LaneKey(packet.stream.dataSessionId, packet.lane)
                if (navContinuousDemoted.add(key)) {
                    Log.i(TAG, "[$attemptId] ${stream.label()} 已连续出声 ${stream.packets} 包，判定不是导航短句，降级为媒体")
                    streams.remove(stream.key)
                    stale += stream
                }
            }
            if (stream.packets % STATS_EVERY == 0L) {
                val underruns = target.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
                val dup = if (supersededPackets > 0) "，控制连接重复丢 $supersededPackets 包" else ""
                Log.i(
                    TAG,
                    "[$attemptId] ${stream.label()}已送进播放器 ${stream.packets} 包（静音 $muted$dup）；${target.latency ?: "延迟还没测到"}；" +
                        "起播压回丢 ${target.startTrimmedMillis}ms，削峰丢 ${target.trimmedMillis}ms（${target.trimmedChunks} 块），" +
                        "突发超限丢 ${target.droppedMillis}ms，放空 ${target.starvations} 次$underruns",
                )
            }
        }
    }

    /**
     * 视频开始/停止出帧时由视频侧调用。
     *
     * 只影响**之后新建**的音乐播放器：已经在播的播放器换缓冲要重建音轨，会断一下声音，比不同步更难受。
     * 实际使用中投屏时视频流一直在，第一个音乐播放器建出来就是对的。
     */
    fun onVideoActive(active: Boolean) {
        if (videoActive == active) return
        videoActive = active
        Log.i(TAG, "[$attemptId] 视频${if (active) "开始出帧，音乐改用薄缓冲（保证音画同步）" else "停止出帧，音乐恢复厚缓冲"}")
    }

    /** 连接结束：停掉播放、放掉焦点、写完抓包。只在调度线程上调用（执行器已经停了，不会再有回调）。 */
    override fun close() {
        muteTask?.let { main.removeCallbacks(it) }
        muteTask = null
        phonePauseTask?.let { main.removeCallbacks(it) }
        phonePauseTask = null
        val all = synchronized(lock) {
            if (closed) return
            closed = true
            streams.values.toList().also { streams.clear() }
        }
        for (stream in all) stream.finish()
        // 连接收尾：把「在通话」的标记撤掉，音量键交还系统。
        CallVolumeGate.clear(this)
        // 各路的「停止出声」已经投给焦点控制；它在这些之后放掉全部焦点、停线程。
        synchronized(lock) { focus.also { focus = null } }?.close()
        synchronized(lock) { capture }?.close()
    }

    // ---------------- 内部 ----------------

    private fun capture(): AudioCapture? = synchronized(lock) {
        if (closed) return null
        capture ?: AudioCaptureFactory.create(app, attemptId).also { capture = it }
    }

    /** 焦点控制在第一次用到时才建（没有声音的连接不开线程）。连接关掉之后为 null。 */
    private fun focusController(): AudioFocusController? = synchronized(lock) {
        focus ?: if (closed) null else AudioFocusController(
            app,
            FocusListener(),
            navigationRequestsFocus = prefs.navigationRequestsFocus,
            duckRatio = prefs.duckRatio,
        ).also { focus = it }
    }

    /** 导航出声时把音乐压低（只用于安卓 8.0 以下；8.0 起系统自己会压）。 */
    private fun duckForNavigation(on: Boolean) {
        if (!manualNavigationDuck) return
        synchronized(lock) {
            if (closed || navigationSounding == on) return
            navigationSounding = on
            val mediaVolume = volumes[AudioUsage.MEDIA] ?: 1f
            val target = if (on) mediaVolume * prefs.duckRatio else mediaVolume
            for (stream in streams.values) {
                if (stream.usage == AudioUsage.MEDIA) stream.player.setVolume(target)
            }
            Log.i(TAG, "[$attemptId] 导航${if (on) "出声，音乐压到 ${"%.0f%%".format(prefs.duckRatio * 100)}" else "播完，音乐恢复"}")
        }
    }

    /**
     * 焦点控制算出的音量。媒体静音（0）先压 [FOCUS_GRACE_MILLIS]：被别的应用短暂抢一下焦点时音乐不断音；
     * 宽限内焦点回来（音量恢复 > 0）就撤掉这次静音。压低、其它用途、恢复都立即生效。
     */
    private fun onFocusVolume(usage: AudioUsage, volume: Float) {
        if (usage != AudioUsage.MEDIA || volume > 0f) {
            muteTask?.let { main.removeCallbacks(it) }
            muteTask = null
            applyVolume(usage, volume)
            return
        }
        if (muteTask != null) return
        val task = Runnable {
            synchronized(lock) { muteTask = null }
            applyVolume(usage, 0f)
            Log.i(TAG, "[$attemptId] 媒体焦点丢了超过 ${FOCUS_GRACE_MILLIS}ms，音乐静音")
        }
        muteTask = task
        main.postDelayed(task, FOCUS_GRACE_MILLIS)
    }

    private fun applyVolume(usage: AudioUsage, volume: Float) {
        synchronized(lock) {
            if (closed) return
            volumes[usage] = volume
            for (stream in streams.values) if (stream.usage == usage) stream.player.setVolume(volume)
        }
    }

    private inner class FocusListener : AudioFocusController.Listener {
        override fun onVolume(usage: AudioUsage, volume: Float) {
            onFocusVolume(usage, volume)
        }

        override fun onPhoneChange(change: AudioFocusPolicy.PhoneChange) {
            when (change) {
                AudioFocusPolicy.PhoneChange.GAINED -> {
                    val told = synchronized(lock) {
                        phonePauseTask?.let { main.removeCallbacks(it) }
                        phonePauseTask = null
                        phoneToldLoss.also { phoneToldLoss = false }
                    }
                    // 只对真正通知过手机的恢复才发；宽限期内被撤掉的短暂暂停，手机没收到暂停，也就不必发恢复。
                    if (told) {
                        if (synchronized(lock) { closed }) return
                        tellPhone(CarAudioFocus.GAINED)
                    }
                }
                AudioFocusPolicy.PhoneChange.LOST_TRANSIENT -> {
                    // 短暂失去焦点先压 [FOCUS_GRACE_MILLIS] 再告诉手机暂停：被别的应用抢一下时不惊动手机。
                    if (synchronized(lock) { closed || phonePauseTask != null }) return
                    val task = Runnable {
                        val proceed = synchronized(lock) {
                            phonePauseTask = null
                            if (closed) false else { phoneToldLoss = true; true }
                        }
                        if (proceed) {
                            Log.i(TAG, "[$attemptId] 手机焦点短暂失去超过 ${FOCUS_GRACE_MILLIS}ms，告诉手机暂停")
                            tellPhone(CarAudioFocus.LOST_TRANSIENT)
                        }
                    }
                    synchronized(lock) { phonePauseTask = task }
                    main.postDelayed(task, FOCUS_GRACE_MILLIS)
                }
                AudioFocusPolicy.PhoneChange.LOST -> {
                    synchronized(lock) {
                        phonePauseTask?.let { main.removeCallbacks(it) }
                        phonePauseTask = null
                        phoneToldLoss = true
                        if (closed) return
                    }
                    tellPhone(CarAudioFocus.LOST)
                }
                AudioFocusPolicy.PhoneChange.DUCK -> {
                    synchronized(lock) {
                        phonePauseTask?.let { main.removeCallbacks(it) }
                        phonePauseTask = null
                        phoneToldLoss = true
                        if (closed) return
                    }
                    tellPhone(CarAudioFocus.DUCK)
                }
            }
        }

        override fun onLog(message: String) {
            Log.i(TAG, "[$attemptId] $message")
        }

        override fun onMediaFocus(held: Boolean) {
            mediaFocusChanged(held)
        }
    }

    /**
     * 手机有没有把语音助手（提示与语音）单独分流成一路。
     *
     * 分流时回答在独立的一路上，压低媒体那一路（音乐）才能听清；不分流时提示音、音乐、回答全混在媒体一路，
     * 压低媒体等于把回答自己也压到 30%——实测鸿蒙 NEXT 和 4.2 都不分流，表现就是「助手回答声音很小、
     * 但点击的提示音正常」。所以只有看到真的建出过「提示与语音」的播放器，才算分流。
     */
    private fun voiceIsSeparate(): Boolean = synchronized(lock) {
        streams.values.any { it.usage == AudioUsage.ASSISTANT }
    }

    /**
     * 手机的焦点消息交给焦点控制，带着手机要的焦点类型（不分流的手机播报导航时要的是「短暂、压低别人」，
     * 不能因此长期拿走车机收音机的焦点）。分流消息按它的用途。老式消息（type 1～5）：通话、铃声按各自的用途
     * （它们本来就是单独一路）；别的用途手机不分流时混在媒体里，一律当媒体——只有说的确实是媒体（或用途不明）的放弃
     * 才放媒体焦点，免得别的用途的放弃把音乐的焦点放掉。
     */
    private fun onPhoneFocus(message: PhoneAudioFocus) {
        val route = message.route
        val usage = when {
            message.split -> route?.let { usageOf(it) } ?: return
            route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> usageOf(route)
            else -> AudioUsage.MEDIA
        }
        val controller = focusController() ?: return
        // 分流焦点消息晚于首个音频包：第 0 路可能已经按媒体建了播放器，趁现在按导航/语音重建。
        if (message.split && message.action != PhoneAudioFocus.Action.ABANDON_ALL) rerouteSplitOnce(usage)
        when (message.action) {
            PhoneAudioFocus.Action.REQUEST -> {
                // 导航或语音助手请求焦点 → 打开导航优先窗口。
                if (usage == AudioUsage.NAVIGATION || usage == AudioUsage.ASSISTANT) noteNavFocus()
                controller.phoneRequested(usage, AudioFocusPolicy.Gain.ofPhoneFocusType(message.focusType))
            }
            PhoneAudioFocus.Action.ABANDON ->
                if (message.split || usage != AudioUsage.MEDIA || route == null || route == AudioRoute.MEDIA) {
                    controller.phoneAbandoned(usage)
                }
            PhoneAudioFocus.Action.ABANDON_ALL -> {
                clearNavFocus()
                controller.phoneAbandonedAll()
            }
            PhoneAudioFocus.Action.POLICY, PhoneAudioFocus.Action.OTHER -> Unit
        }
    }

    private fun onVerdict(event: AudioEvent.CodecVerdict) {
        val phone = event.phone ?: return
        val record = prefs.recordPcmVerdict(phone.key, phone.name, event.verdict, System.currentTimeMillis())
        val outcome = when {
            record.useAac -> "这台手机下次连接改声明 AAC（设置页「声音」里能看到、能恢复）"
            event.verdict.failure -> "连续不出声 ${record.failures} 次，出过声的手机要连续 2 次才改用 AAC"
            else -> "记下：这台手机能用 PCM"
        }
        Log.i(TAG, "[$attemptId] $phone：${event.verdict.label}；$outcome")
    }

    /**
     * 一条 lane 又收到一个包：更新 burst 计数、最近活跃时间、以及是否认定为音乐。
     * 只在 route 仍是 MEDIA（multiBus 关）时调用；route 自己说导航就是导航。
     */
    private fun noteLane(key: LaneKey, now: Long) = synchronized(lock) {
        val last = laneLastAt[key]
        val gap = if (last != null) now - last else Long.MAX_VALUE
        laneLastAt[key] = now

        // gap 够大 → lane 安静了很久，之前的用途判定作废。
        if (gap >= MUSIC_SWITCH_SILENCE_MILLIS) {
            val hadUsage = laneUsage.remove(key)
            laneNavUntil.remove(key)
            navDemoted.remove(key)
            val current = musicLane
            val currentSilent = current?.let { now - (laneLastAt[it] ?: 0) } ?: Long.MAX_VALUE
            // 新出现的 lane 不要在音乐还在响时抢走 musicLane；只有原来没有音乐、或音乐已经静了很久才接管。
            if (current == null || current == key || currentSilent >= MUSIC_SWITCH_SILENCE_MILLIS) {
                musicLane = key
            }
            val extra = hadUsage?.let { "（上一轮是 ${it.label}，作废）" }.orEmpty()
            Log.i(TAG, "[$attemptId] ${labelOf(key)} 安静 $gap ms 后又接着收包，按音乐放$extra")
        }

        // gap 小于 burst 阈值 → 同一个 burst 继续累加 run；否则重置为 1（新 burst 或新 lane）。
        val run = if (gap < BURST_GAP_MILLIS) (laneRun[key] ?: 0) + 1 else 1
        laneRun[key] = run

        if (last == null) Log.i(TAG, "[$attemptId] 新的一路在收包：${labelOf(key)}（音源 ${key.session}）")

        // 这条 lane 连放够多、又没被标记过导航 → 看看是不是可以接管 musicLane。
        if (run >= MUSIC_RUN_PACKETS && laneUsage[key] != AudioUsage.NAVIGATION) {
            val current = musicLane
            val musicSilent = if (current != null) now - (laneLastAt[current] ?: now) else Long.MAX_VALUE
            val sameOrFresh = gap < MUSIC_SWITCH_SILENCE_MILLIS ||
                musicSilent <= MUSIC_SWITCH_SILENCE_MILLIS ||
                current == key
            if (!sameOrFresh) {
                musicLane = key
                Log.i(TAG, "[$attemptId] ${labelOf(key)} 连放 $run 包，切换音乐 lane（原 ${current?.let(::labelOf) ?: "无"} 静音 $musicSilent ms）")
            }
        }
    }

    /**
     * route 报 MEDIA 的 lane 此刻应该按什么用途放。
     *
     * 1. 被 [navDemoted] 标记过 → MEDIA（连续导航太久，认定是长音）。
     * 2. 已经是音乐 lane → MEDIA。
     * 3. 已知是 NAVIGATION：连放超过 [NAV_DEMOTE_PACKETS] 或音乐静了很久且放够 [MUSIC_RUN_PACKETS] → 降级；
     *    否则继续按导航。
     * 4. 未知或 MEDIA：没有音乐 lane → MEDIA；音乐还在放或导航焦点窗口内 → NAVIGATION；否则 MEDIA。
     */
    private fun roleFor(key: LaneKey, run: Int, now: Long): AudioUsage = synchronized(lock) {
        if (key in navDemoted || key == musicLane) return AudioUsage.MEDIA
        return when (laneUsage[key]) {
            AudioUsage.NAVIGATION -> {
                val musicSilent = musicLane?.let { now - (laneLastAt[it] ?: now) } ?: Long.MAX_VALUE
                val mismatch = musicSilent > MUSIC_SWITCH_SILENCE_MILLIS && run >= MUSIC_RUN_PACKETS
                if (run >= NAV_DEMOTE_PACKETS || mismatch) {
                    if (navDemoted.add(key)) {
                        Log.i(TAG, "[$attemptId] ${labelOf(key)}已连续 $run 包，认定不是播报，本次音源内不再按导航放")
                    }
                    AudioUsage.MEDIA
                } else {
                    AudioUsage.NAVIGATION
                }
            }
            else -> {
                val music = musicLane ?: return AudioUsage.MEDIA
                val musicAt = laneLastAt[music] ?: return AudioUsage.MEDIA
                if (now - musicAt > CONCURRENT_MILLIS && now > navUntil) AudioUsage.MEDIA else AudioUsage.NAVIGATION
            }
        }
    }

    /** 手机请求导航/助手焦点时打开一个短暂窗口：期间 MEDIA lane 优先按导航放。 */
    private fun noteNavFocus() = synchronized(lock) {
        navUntil = SystemClock.elapsedRealtime() + NAV_WINDOW_MILLIS
        navDemoted.clear()
    }

    /** 手机放弃焦点、导航走完时关闭导航优先窗口。 */
    private fun clearNavFocus() = synchronized(lock) { navUntil = 0L }

    private fun labelOf(key: LaneKey): String = "第 ${key.lane + 1} 路"

    /**
     * 分流焦点消息晚于首个音频包时，第 [AudioBus.SPLIT] 路可能已经按媒体建好了播放器。
     * 第一次收到分流用途的焦点消息时把它关掉一次，后续音频包会按导航/语音重建。
     */
    private fun rerouteSplitOnce(usage: AudioUsage) {
        if (splitRerouted || usage == AudioUsage.MEDIA) return
        val stale = ArrayList<Stream>()
        synchronized(lock) {
            if (closed || splitRerouted) return
            for (key in streams.keys.toList()) {
                if (AudioBus.ofLane(key.lane) != AudioBus.SPLIT) continue
                val stream = streams[key] ?: continue
                if (stream.usage != AudioUsage.MEDIA) continue
                streams.remove(key)
                stale += stream
            }
            if (stale.isNotEmpty()) {
                splitRerouted = true
                Log.i(
                    TAG,
                    "[$attemptId] 分流焦点消息晚于首个音频包：已把第 ${AudioBus.SPLIT} 路的媒体流重建成${usage.label}流",
                )
            }
        }
        for (stream in stale) stream.finish()
    }

    /**
     * 这一路的播放器：没有就建（格式取自数据会话，编码按载荷判断）。放不了的数据会话返回 null。
     * 编码变了的旧播放器从表里拿掉、放进 [stale]（持有 [lock] 时不关它）。
     */
    private fun streamFor(packet: AudioPacket, stale: MutableList<Stream>): Stream? {
        val info = packet.stream
        // 一路声音一个播放器，路号就够（同一路里 SSRC 会变）。route 不参与查找，原因见 StreamKey。
        val laneKey = StreamKey(info.dataSessionId, packet.lane)
        val now = SystemClock.elapsedRealtime()
        val existingStream = streams[laneKey]

        // multiBus 关时，MEDIA 包要靠 lane 时序判定是音乐还是导航。
        // 已经是通话/铃声的流不参与，交给 LaneRouteStickiness 保持，避免微信语音的 0/2 抖动被我们拆开。
        val heuristic = !prefs.multiBus && packet.route == AudioRoute.MEDIA &&
            (existingStream == null ||
                existingStream.key.route == AudioRoute.MEDIA ||
                existingStream.key.route == AudioRoute.NAVIGATION)
        val judged = if (heuristic) {
            val key = LaneKey(info.dataSessionId, packet.lane)
            val cached = laneUsage[key]
            // 靠导航优先窗口判成导航的，窗口过了要重新判一次，否则音乐会被一直放在导航声道上
            // （导航声道在不少车机上是单声道/不同音色，听感就是「只剩一个喇叭、音质变了」）。
            val windowOver = cached == AudioUsage.NAVIGATION && key != musicLane &&
                now > (laneNavUntil[key] ?: 0L)
            val usage = if (cached == null || windowOver) {
                roleFor(key, laneRun[key] ?: 0, now).also {
                    laneUsage[key] = it
                    if (it == AudioUsage.NAVIGATION) laneNavUntil[key] = navUntil else laneNavUntil.remove(key)
                    if (windowOver) Log.i(TAG, "[$attemptId] ${labelOf(key)} 导航优先窗口已过，重新判定为${it.label}")
                }
            } else {
                cached
            }
            if (usage == AudioUsage.NAVIGATION) AudioRoute.NAVIGATION else AudioRoute.MEDIA
        } else {
            // 多声道分流开时 route 来自手机 SSRC；但这路若已因「持续音被误判成导航」被降级，按媒体放。
            if (packet.route == AudioRoute.NAVIGATION &&
                LaneKey(info.dataSessionId, packet.lane) in navContinuousDemoted
            ) {
                AudioRoute.MEDIA
            } else {
                packet.route
            }
        }

        streams[laneKey]?.let { existing ->
            val encoding = encodingOf(packet.codec)
            val sameEncoding = existing.player.format.encoding == encoding
            // PCM 的帧长由声道数决定：声道变了还沿用旧播放器，字节会按错的帧长切开，
            // 听感就是突然变调、只剩一个声道或者干脆变成噪声（控制连接的会话号固定是 control，
            // 不同提示音换采样参数时最容易撞上）。AAC 的声道以解码器输出为准，不按声明比较。
            val sameFormat = encoding != AudioPlayer.Encoding.PCM_16 ||
                (existing.player.format.sampleRate == info.sampleRate &&
                    existing.player.format.channels == info.channels)
            // 微信语音这类 VoIP 会在一句话中间来回切「2 通话」和「0 不带」，规则见 LaneRouteStickiness。
            // 我们自己的 lane 判定已经在上面做过平滑，命中时直接采用，不让 usage==0 把它粘回旧声道。
            val route = if (heuristic) {
                judged
            } else if (prefs.multiBus && sameEncoding && sameFormat &&
                existing.key.route == AudioRoute.MEDIA && judged != AudioRoute.MEDIA
            ) {
                // 福特定制：手机在分流时，媒体这一路的用途不跟着手机的标志搬。
                // 实测（12-21 通话中）：手机把放音乐的第 8 路标成「提示与语音」，
                // 于是「媒体 → 提示与语音」重建播放器、挂断又建回来，音乐被在 music_out 和语音线程之间
                // 搬了一次，听感就是喇叭/音质突然变。分流时导航、通话本来就有自己的路，
                // 不需要靠改媒体这一路的用途来出声；格式或编码真变了仍然按上面的判断重建。
                if (mediaRouteLocked.add(laneKey)) {
                    Log.i(
                        TAG,
                        "[$attemptId] 第 ${packet.lane + 1} 路 手机把用途改成 ${judged.label}，" +
                            "分流时媒体锁定不搬音轨（仍按媒体放）",
                    )
                }
                AudioRoute.MEDIA
            } else {
                LaneRouteStickiness.route(
                    currentRoute = existing.key.route,
                    packetRoute = judged,
                    usage = packet.usage,
                    ageMillis = now - existing.bornAt,
                )
            }
            if (sameEncoding && sameFormat && route == existing.key.route) return existing
            val why = when {
                !sameFormat -> "声音参数变了（${existing.player.format} → ${info.sampleRate}Hz/${info.channels}声道/$encoding）"
                !sameEncoding -> "编码变了（${existing.player.format.encoding} → $encoding）"
                else -> "声道用途变了（${existing.key.route.label} → ${route.label}）"
            }
            Log.i(TAG, "[$attemptId] 第 ${packet.lane + 1} 路 重建播放器：$why")
            streams.remove(laneKey)
            stale += existing
        }
        val encoding = encodingOf(packet.codec)
        // 数据连接开始送之后，控制连接那一个（源 0）如果还挂着就关掉：它在数据连接建立前只送了开头几包就停了，
        // 来不及被 ControlAudioSupersede 命中（那条只在控制连接的数据包到达时触发），于是留下一条没喂过数据、
        // 也没人关的媒体音轨。它攒着旧声音，以后再收到包就会晚一秒多放一遍。
        if (!info.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)) {
            val lingering = streams.values.filter {
                it.key.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID) && it.key.route == judged
            }
            for (old in lingering) {
                streams.remove(old.key)
                stale += old
                Log.i(
                    TAG,
                    "[$attemptId] 关播放器：${old.key.route.label}（${AudioStreamInfo.CONTROL_SESSION_ID}），数据连接接管",
                )
            }
        }
        if (encoding == AudioPlayer.Encoding.PCM_16 && info.bitsPerSample != 16) {
            return unsupported(info, "只支持 16 位 PCM，手机给的是 ${info.bitsPerSample} 位")
        }
        val format = try {
            AudioPlayer.Format(info.sampleRate, info.channels, encoding)
        } catch (e: IllegalArgumentException) {
            return unsupported(info, e.message ?: "格式不支持")
        }
        val usage = usageOf(judged)
        val stream = Stream(laneKey.copy(route = judged), usage)
        // 播视频时音乐用专门的中等厚度参数（[videoTuning]）：默认那套太薄会欠载抢拍，
        // 纯音乐那套太厚又差一秒。纯听音乐时照旧，无线再多垫一点。
        val videoThin = videoActive && usage == AudioUsage.MEDIA
        val control = info.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)
        val cushioned = wireless && !videoThin && (usage == AudioUsage.MEDIA || usage == AudioUsage.NAVIGATION)
        val chosen = when {
            control && usage == AudioUsage.NAVIGATION -> navigationTuning
            control && videoThin -> videoTuning
            control -> continuousTuning
            videoThin -> videoTuning
            cushioned -> tuning.withCushion(WIRELESS_CUSHION_MILLIS)
            else -> tuning
        }
        stream.player = AudioPlayer(format, stream, chosen, usage, leftGain, bassMb, midMb, trebleMb, gainFor(usage))
        volumes[usage]?.let { stream.player.setVolume(it) }
        streams[laneKey] = stream
        Log.i(
            TAG,
            "[$attemptId] 建播放器：${stream.label()}，$format，音轨用途 ${usage.label}" +
                "（按载荷判断是 ${packet.codec.label}，声明的是 ${info.codec.label}）；${stream.player.tuning}" +
                (if (leftGain != 1f) "；左声道补偿 ${(leftGain * 100).toInt()}%" else "") +
                (if (bassMb != 0 || midMb != 0 || trebleMb != 0) "；均衡 低${prefs.bassDb}dB/中${prefs.midDb}dB/高${prefs.trebleDb}dB" else "") +
                when {
                    usage == AudioUsage.NAVIGATION || usage == AudioUsage.ASSISTANT ->
                        if (navigationGain != 1f) "；导航增益 +${prefs.navigationGainDb}dB" else ""
                    usage == AudioUsage.CALL -> if (callGain != 1f) "；对方声音压低 ${prefs.callAttenuationDb}dB" else ""
                    else -> ""
                },
        )
        return stream
    }

    /**
     * 这一包放不了（格式不认识）。**只跳过这一包，不把整个数据会话拉黑**：
     * 以前会把会话记进黑名单，之后所有包都静默丢掉——通话、语音助手把采样参数换过一次之后，
     * 音乐就再也放不出来，只能退出重连。现在每种格式只报一次，后面的包参数变回支持的就重建播放器。
     */
    private fun unsupported(stream: AudioStreamInfo, why: String): Stream? {
        val key = "${stream.dataSessionId}/${stream.sampleRate}/${stream.channels}/${stream.bitsPerSample}/${stream.codec}"
        if (unsupportedLogged.add(key)) {
            Log.w(TAG, "[$attemptId] 这一路声音放不了：$why；跳过这一包，参数变回支持的会自己恢复")
        }
        return null
    }

    private fun stopSession(dataSessionId: String, why: String) {
        val stopped = synchronized(lock) {
            val gone = streams.values.filter { it.key.dataSessionId == dataSessionId }
            for (stream in gone) streams.remove(stream.key)
            // 这条数据会话结束时清理 lane 跟踪状态，免得会话没了还保留旧 lane 判断。
            for (map in arrayOf(laneLastAt, laneRun, laneUsage, laneNavUntil)) {
                map.keys.removeAll { it.session == dataSessionId }
            }
            navDemoted.removeAll { it.session == dataSessionId }
            navContinuousDemoted.removeAll { it.session == dataSessionId }
            if (musicLane?.session == dataSessionId) musicLane = null
            gone
        }
        for (stream in stopped) {
            stream.finish()
            Log.i(TAG, "[$attemptId] 关播放器：${stream.label()}，$why")
        }
    }

    private companion object {
        const val TAG = "OpenHC-Audio"

        /** 每一路每这么多包记一行统计（媒体 AAC 约 10 秒）。 */
        const val STATS_EVERY = 500L


        /** 无线时音乐和导航多攒的毫秒数：车机扫描 WiFi 时投屏信道一次停 0.1～0.3 秒，留点余量。 */
        const val WIRELESS_CUSHION_MILLIS = 300

        /** 控制连接上的声音这么久之内收到过，就算还在放。 */
        private const val CONTROL_AUDIO_ACTIVE_MS = 1_500L

        /** 焦点丢失后先不立刻静音，留这么久；宽限内焦点回来就完全不动音量。 */
        private const val FOCUS_GRACE_MILLIS = 300L

        /** lane 连续包间隔小于这个毫秒数算同一 burst，累加 run；否则 run 重置为 1。 */
        private const val BURST_GAP_MILLIS = 400L

        /** 非音乐 lane 连放达到这个包数、且音乐 lane 静音够久，就切换 musicLane 过去。 */
        private const val MUSIC_RUN_PACKETS = 600

        /** musicLane 静音超过这个毫秒数才允许被新 lane 接管。 */
        private const val MUSIC_SWITCH_SILENCE_MILLIS = 5_000L

        /** 导航 lane 连放达到这个包数就从导航降级为媒体。 */
        private const val NAV_DEMOTE_PACKETS = 3_000

        /** 多声道分流开时，被判导航的路连续出声这么多包（约 15 秒）就认定为持续音、降级为媒体。 */
        private const val NAV_CONTINUOUS_PACKETS = 2_500L

        /** 手机请求导航焦点时开的导航优先时间窗。 */
        private const val NAV_WINDOW_MILLIS = 2_500L

        /** 音乐 lane 最近活跃后，新 lane 这么久内都按并发处理。 */
        private const val CONCURRENT_MILLIS = 600L

        fun encodingOf(codec: AudioCodec): AudioPlayer.Encoding =
            if (codec == AudioCodec.PCM) AudioPlayer.Encoding.PCM_16 else AudioPlayer.Encoding.AAC

        fun usageOf(route: AudioRoute): AudioUsage = when (route) {
            AudioRoute.MEDIA -> AudioUsage.MEDIA
            AudioRoute.NAVIGATION -> AudioUsage.NAVIGATION
            AudioRoute.VOICE -> AudioUsage.ASSISTANT
            AudioRoute.CALL -> AudioUsage.CALL
            AudioRoute.RINGTONE -> AudioUsage.RINGTONE
        }
    }
}
