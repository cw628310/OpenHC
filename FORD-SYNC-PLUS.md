# 福特 Sync+ 改主板定制版

本仓库是基于 [OpenHC](https://github.com/LinkeZhang/OpenHC) 的衍生版本，面向**福特 Sync+ 车机改装安卓主板**的环境维护。
上游只在自己的比亚迪车机上验证；福特 Sync+ 换主板后的蓝牙、热点、音频焦点行为与上游不同，因此这里单独记录本定制版的改动与验证情况。

- 版本：`versionCode 431` / `versionName 0.3.8-merge027`
- 包名：`io.github.gcbond.openhc`（与上游一致）
- 签名：可选**平台签名**（随车机 BSP 提供的 `platform.pk8` / `platform.x509.pem`，用于装进 `/system/priv-app`）或测试签名 `hicarlab-test`。两种签名**不能互相覆盖**：换签名前要先卸载旧版；签名不变时可直接覆盖升级
- 基础：OpenHC 0.3.6（415）+ 0.2.7 定制逻辑 + 上游 0.3.7/0.3.8（416~418）+ android4 分支 324 的部分修复

## 本版修复

### 1. 用着用着就没声音，必须退出重连才恢复

两个根因，都在本版修掉：

- **焦点丢失后双方互等。** 车机别的应用（收音机、蓝牙音乐、其它播放器）抢走媒体焦点时，我们放弃焦点并通知手机暂停；对方放掉焦点后系统不会把焦点还给我们，而手机上被叫停后也不再出声，于是永久静音。
  现在媒体焦点 `LOST` / `LOST_TRANSIENT` / `DELAYED` 后按 **1s → 3s → 10s → 30s** 自动重新申请，拿到后通知手机继续播放；4 次用光就停手，不和一直占着焦点的应用反复抢。手机自己放弃媒体时不抢。
- **一路格式不支持就拉黑整个数据会话。** 通话、语音助手可能把采样参数换一版，旧逻辑把整个会话标记为「放不了」，之后所有音频包被静默丢弃。
  现在只跳过那一包、每种格式只报一次，参数恢复支持后自动重建播放器。

### 2. 焦点被短暂抢占时不再长时间静音

车机焦点被短暂抢一下（通知音、提示音）时，「告诉手机暂停」先压 300ms 宽限；宽限期内焦点回来就不惊动手机，避免手机进入「暂停后要十几秒才恢复」的状态。真正的长时失去焦点仍立即转发。

### 3. 车机侧通话音频（虚拟 Modem）

同步上游 416（源自 android4 分支 322）：成对声明 `virmodemmic1`(256) / `virmodemspeaker1`(512) 服务、回 523 能力询问、上下行各一条 UDP 数据会话、上行 Codec 按 `paraValue` 走 AAC。
以前在车机上打电话声音始终留在手机里，就是因为手机只看这两个服务声明。

### 4. 无线连接前的录音权限

同步 android4 324：虚拟 Modem 跟着麦克风走（`virtualModem = if (mic != null)`）。没有录音权限时不声明麦克风，256/512 整块不声明，手机就把通话声音全留在自己身上。
以前只有有线路径会申请，无线全新安装后通话必然没声音；现在无线开始连接前也会申请（每个安装只自动问一次）。

### 5. 通话中车机音量键

同步上游 418：通话音轨按 `STREAM_VOICE_CALL` 计，但我们没进通话模式，车机音量键只调媒体音量。现在通话在响时前台窗口接住音量键，改调通话音量，其余情况照旧交还系统。

### 6. 快速回连的通道号记忆

同步上游 417 / b6610b2：记住的蓝牙通道号在「连上后被手机立刻关掉」「撞上 PBAP/MAP 系统服务通道」「握手超时」时也会被忘掉，不再每次回连都先在错的通道上白撞几秒、手机上重复弹授权框。

### 7. 福特 Sync+ 主板环境适配（本分支独有）

- 车机自带热点 + 「自动打开车机热点」时，`CarHotspotAuto.warmUp()` 在连接开始时并行开热点，不再串行等 10 秒以上。
- 安卓 8/9 的 hostapd 启动链修复脚本（SELinux 标签、init rc、socket label），走 ADB 单连接复用 + base64 分块下发，避开旧车机 adbd 的限制；失败原因写入 OpenHC 日志。
- 导航默认 11 号声道、声道上限 40 与厂商预设、lane 稳定判定、控制连接厚缓冲 / 导航缓冲、分流焦点晚到重建、RFCOMM 底层 fd 直写、厂商丢包模块卸载（仅 TUN）。

### 8. 声音突然只剩一个喇叭、音质变味（422）

- **导航优先窗口只写不删。** 手机请求过导航/助手焦点后会开一个 2.5 秒窗口，窗口内收包的那一路被记成「导航」，而这个判定一直不回收——之后这路声音永久走导航声道（默认 11 号，厂商扩展声道），在这类主板上往往是中置单声道、音色也不同。现在窗口过期后重新判定，自动回到媒体声道。
- **复用播放器时没比采样参数。** 控制连接的会话号固定是 `control`，不同提示音换采样率/声道数时沿用了旧帧长，字节被切错，听感是变调、发闷、像噪声。现在 PCM 参数变了就重建播放器。
- 新增日志 `第 N 路 重建播放器：…`，写明是参数变、编码变还是用途变。

### 9. 上车就单声道、十几分钟后彻底无声（423）

福特 Sync+ 实测（日志确认）：

- `migrateStreamsOnce()` 首次装机时**无条件把导航声道钉成 11 号**——那是长安/DuerOS 的厂商声道，本主板 11 号只接了中置单声道。现在默认保持「自动」（立体声），并把之前被误钉成 11 号的机器**一次性重置回自动**；确实需要独立导航声道的车机在设置里手动选。
- 多声道分流打开时 route 由手机 SSRC 决定，没有「导航放太久就降级」的兜底。实测第 0 路被标成导航后 19 分钟送了 5 万包（持续音而非导航短句），每出声一次就抢一次导航焦点压低真正的音乐，音乐被压到没声。现在**连续出声超 2500 包（约 15 秒）的导航流降级为媒体**：回立体声声道、不再反复抢焦点。

### 10. 左右喇叭音量不平衡（424）

手机送来的立体声左右电平一致，链路只是 PCM 原样透传；不平衡出在车机侧（左声道功放增益偏小）。设置 → 声音新增「左声道补偿」，`+10% ~ +200%` 分档，在写音轨前只放大左声道采样，右声道不动，默认不补偿。日志里会显示 `左声道补偿 N%`。

### 11. 三段均衡、软限幅与声道护栏（425）

先用 ADB 采集了这台车机的音频通路（`audio_policy_configuration.xml`、`mixer_paths`、`dumpsys media.audio_policy/audio_flinger`、`tinymix`），结论是：

- 三块声卡：NXP **SAF7754**（carlife / reference / voice-fe）、CSR 蓝牙（BT_PCM）、TDM（media-fe）；
- 所有 mixPort 的 `channelMasks` **只有 MONO / STEREO**，输出设备只有 `Speaker` 一个，四条输出线程全汇到它；
- `tinymix` 报 `Number of controls: 0`，SAF7754 没暴露 ALSA 控件。

因此**「检测六个喇叭 + 每喇叭独立分频」在 App 层做不了**：系统只收 2 声道，分到六个喇叭、高低音分频都在 SAF7754 内部。真分频只能改 HAL + DSP 配置（需要 BSP 源码并重新烧机）。

在此约束下本版做了能做的部分：

- **三段均衡**：低 / 中 / 高音各 `-6 ~ +6 dB`，挂系统已注册的 `Equalizer` 到每条音轨的 session，按频段中心频率划分（<250Hz 低音、>2kHz 高音、其余中音）；挂不上只记日志，不影响播放。
- **软限幅**：左声道补偿原来是硬削波，大音量会破音；现在超过约 -2.5dB 拐点后渐近压缩，左右声道都过，永不超过满幅。
- **声道护栏**：设置里选中别家车机的厂商预设号（3 Apollo / 10 BYD / 11 长安 / 34 东风·凯迪拉克·哈弗）时显示警告——本机只有立体声，选它可能没声或跑到个别喇叭。

### 12. 声音时好时坏、音质变、只剩一个喇叭（426）

用 `dumpsys audio` 对比车机自带音乐和 OpenHC 的音轨属性，找到根因：

```
车机自带媒体（uid 10066）：usage=USAGE_MEDIA  content=CONTENT_TYPE_MUSIC
OpenHC（uid 10080）      ：usage=USAGE_UNKNOWN content=CONTENT_TYPE_UNKNOWN
```

「音乐声道」选了具体号之后，`PcmTrack.byStreamNumber()` 走老接口 `AudioTrack(streamType, …)` 建音轨；系统不认识那个号（尤其 11、34 这类厂商值）就把**用途**记成 `USAGE_UNKNOWN`。用途不明的音轨按默认策略处理，落到哪条输出线程、DSP 用哪套音色会随同时出声的其它应用、音量档变化——听感就是**有时候正常、有时候音质变、有时候只剩前/后/左/右某一个喇叭**。

本版把**音乐声道固定为「自动」**：

- 设置页「音乐声道」不再给选（只显示「固定自动」和原因）；
- 每次启动把历史残留的声道号收敛回「自动」（`AudioPreferences.lockMediaStreamAuto()`）。

实测改回后音轨变成 `USAGE_MEDIA + CONTENT_TYPE_MUSIC`（`flags=0x200` 是 deep buffer 标记），和车机自带音乐一字不差；导航声道仍可在设置页手动指定。

### 13. 设置页「声音（实验）」整组移除（427）

车机上点设置 →「声音」会直接崩溃（v425/v426 这段代码里带出来的），而 v426 之后声音已经稳定、左右也自然平衡（原来左边偏小是「用途未知」把声音送进非立体声输出的表现，不是功放问题），页内的均衡 / 左声道补偿 / 声道选择不再需要。

本版把 `SettingsScreen` 的 `AUDIO` 分类和 `AudioSettingsSection` 整组删掉，相关设置全部按默认值运行：

- 音乐声道 = 自动（`USAGE_MEDIA`，与车机自带音乐一致）
- 导航声道 = 自动
- 三段均衡 = 0、左声道补偿 = 100%（不补偿）、声音延后 = 0、低延迟输出 = 开、多声道分流 = 开

底层实现（`AudioPreferences`、`AudioPlayer`、`AudioEffects` 等）保留，后续要恢复界面只需重新接上 `AudioSettingsSection`。

### 14. 有线连接对齐实测能连的 1.0.7 Lite（428）

拿 `OpenHC-1.0.7-SyncPlus.Lite`（同源、更精简）反汇编对比，两端 USB 链路实现相同（插线过滤表、授权 action、carInfo 控制传输、会话状态机逐项一致），差异只有四处，本版逐条对齐：

1. **默认走用户态协议栈**：Lite 的 dex 里没有任何 `VpnService`/`tun0` 引用，有线固定走 `USB_PRIVATE_IPV4` 用户态栈。我们原来默认「自动」（有 VPN 授权就走 TUN），车机上给过授权或常开代理时 TUN 会建不起来/被顶掉。现在 `WiredNetworkMode` 默认 `USER_STACK`，并在升级时把「没选过」和「停在自动」的一次性改过来，用户显式选过 TUN 的不动。
2. **15 秒收尾看门狗**：`end()` 可能卡在关数据面 / 关 USB / 关 TUN 上，导致会话锁不释放，之后每次开始都报「已有有线会话」。现在收尾开始时起一个守护线程，超时强制释放会话锁；`begin()` 发现上一次会话已是 `ENDED` 状态时直接接管。
3. **等切换期间拔线超 5 秒提前结束**：`WAIT_NCM` 收到拔线只记日志、要干等 `phoneSwitchMs`（90 秒）。现在加 5 秒宽限（手机切模式约 1.5 秒出现网卡），超时就结束会话回去重新等插线。
4. **补 USB 诊断日志**：网卡就绪、打开 USB 网卡失败原因都会单独记一行，便于对照。

### 15. 精简连接方式 + 压缩包体（429）

按车上实际只用得到的两条路收敛，并第一次开代码压缩：

1. **有线只留用户态协议栈**：`ConnectionController.beginAttempt` 固定 `WiredRoute(userStack = true)`，不再检查或请求 VPN 授权；设置页删掉「有线连接方式」整行（`WiredModeSettingsSection` 文件删除）。TUN 相关平台类暂时保留在源码里但已不会被走到，后续可整体删。
2. **无线只留车机自带热点**：`WirelessPreferences.carHotspot` 恒为 true、`wifiDirect` 恒为 false，应用不再自己开 LocalOnlyHotspot、也不建 WiFi 直连组；设置页「无线方式」只剩热点名/密码/频段这几项，首页扫码卡片的热点/直连切换随之不再出现。注意：用这条路必须先在设置里填对车机热点的名称和密码。
3. **开 R8 + 资源压缩**：`isMinifyEnabled` / `isShrinkResources` 打开，新增 `app/proguard-rules.pro`——自研包 `io.github.gcbond.openhc.**` 整体 keep（协议解析、反射、序列化、JNI 回调都在里面），主要裁依赖里没用到的部分（BouncyCastle 是大头）。**体积：平台签名包 12 MB → 3.4 MB**（dex 从 3 个共 27 MB 变成 1 个 3.9 MB），已用 dexdump 确认自研类名完整保留。

## 安装

1. 允许车机安装未知来源应用。
2. 覆盖安装本仓库 Releases 里的 APK（版本号 425 > 上游 418，可正常升级）。
3. **换签名要重装**：从 `hicarlab-test` 换成平台签名（或反过来）时，先 `adb uninstall io.github.gcbond.openhc` 再安装，否则会报签名不一致。同签名可直接覆盖。
4. 装进系统分区（可选，需要 root）：`/system/priv-app/OpenHC/OpenHC.apk`，`chmod 644` 后执行 `restorecon`，重启生效。平台签名只是获得系统信任，特权权限仍需 ROM 侧的 `privapp-permissions` 白名单。
5. 首次无线连接会申请录音权限，请允许（否则通话声音留在手机上）。

## 验证

- **长时间播放**：投屏放音乐/视频半小时以上，确认不会静音。
- **焦点恢复**：放音乐时用收音机或其它播放器抢一下焦点再放掉，音乐应在几十秒内自己恢复。
- **声音**：声音设置页已移除，全部按默认跑。若又出现单喇叭/音质变，先用 `dumpsys audio > /sdcard/n` + `grep usage /sdcard/n` 看音轨是不是 `USAGE_MEDIA`（不是就说明声道设置又被写坏了，重启应用会自动收敛）。
- **左右平衡**：默认不补偿；实测 v426 之后左右自然平衡。
- **通话**：无线连上车机后拨打电话，声音应从车机出；通话中按车机音量键应能调通话音量。
- **回连**：断开后重连，不应在错的蓝牙通道上卡顿或重复弹授权框。

出问题时请导出 OpenHC 诊断日志（设置 → 诊断日志），重点看 `OpenHC-Audio` 与 `OpenHC-Bt` 相关行。

## 与上游的关系

本仓库保留上游的提交历史（0.3.7/0.3.8 的合并关系完整），本地改动以独立提交叠加，便于后续继续跟随上游更新。
如上游修复了同类问题，以「功能等价」为准合并，不重复造轮子。

## 附：与 HelloCar 的协议对照

对照对象：`DiZhuang1/HelloCar-HiCar-Android`（另一套公开的 HiCar 车机端实现，Rust 协议核心 + Kotlin UI，Apache-2.0，仅无线、在比亚迪 DiLink + 荣耀手机上验证）。它的 `docs/protocol-notes.md` 独立记录了 Nearby 广播、RFCOMM 与 HiSight 时序，可用来交叉验证我们的实现。

结论：**广播格式完全一致，我们不需要移植；只有「融合桌面」这条两边都没做，且不该盲填。**

1. **BLE 广播（一致）**：Service Data 挂 16 位 UUID `FDEE`，载荷 11 字节 `01 01 01 03 <车型前6位> 04 <后2位> 10 <序列号>`。我们的实现在 [BleAdvertisement.kt](core/nearby/src/main/kotlin/io/github/gcbond/openhc/core/nearby/BleAdvertisement.kt)，另外还支持 tag `11` 发射功率、随机地址声明（末尾 `FF 01`）和序列号重发布（`ReconnectBeaconMachine`），比它记录的更完整。
2. **蓝牙信道（一致）**：`FE35`/`FE36` 由 SDP 动态发现，车机侧注册 server socket 让系统分配信道即可——与我们 `WirelessPlatformExecutor` 的做法相同。
3. **HiSight 能力表（两边都缺 5 项）**：都会回 `his_version` / `his_video_formats` / `his_device_type` / `his_uibc_capability`（另加 `his_feature`），都**不回** `his_extended_field`、`his_media_capability`、`his_player_controller_capability`、`his_presentation_url`、`hn_magic_audio_enabled`。所以两边都不支持「融合桌面」；HelloCar 作者也写明盲填有被手机拒绝协商的风险，需要先抓原生支持该功能的车机应答做模板——我们同样不要凭猜填。
4. **音频通路（架构不同）**：HelloCar 走 HiSight 的 RTP/UDP 音频（ADTS/AAC），所以必须回 `his_audio_codecs: 1`；我们走 DMSDP 虚拟音频设备（PCM），不声明 HiSight 音频能力。这解释了两边音频症状形态不同（它偶发加速/杂音，我们单喇叭/音质变），但根都在车机的 DSP 通路上。
5. **不建议移植**：Rust 协议核心、自研 HiChain（我们用官方 `com.huawei.authagent`，免 PIN 更稳）、UDP 音频（会丢掉 v425/v426 的均衡与声道修复），以及它 800×480 / 2 Mbps 的保守媒体参数。

## 16. 431：默认开机后台自启、投屏成功才显示

**需求**：开机后 OpenHC 只在后台等手机，不把界面显示出来；检测到手机并投屏成功后才出现画面；没手机时一直不显示。

**实现**（这套「开机静默连接」上游本来就写好了，只是被 `SILENT_AVAILABLE = false` 收起，本版放出并默认打开）：

- `BootStart.SILENT_AVAILABLE = true`，`isSilent` 默认开；清单里 `BootStartReceiver` 默认启用（原来默认停用），
  所以「开机自动打开」装上就是开的；`setEnabled` 关闭时改写 `COMPONENT_ENABLED_STATE_DISABLED`
  （否则清单默认启用后「回到默认」关不掉）。
- 静默时走 `SilentBootWatch`：插着手机就在后台等有线；没插就无线后台待命。`ProjectionSurfacer`
  在 `Phase.PROJECTING` / `WirelessPhase.PROJECTING`（或要输连接码、要关 USB 调试）时才把界面带到前台。
- `SilentConnectPolicy.check`：`NO_KNOWN_PHONE` / `NO_PAIRED_PHONE`（还没有能自动回连的手机）改为 **STANDBY**，
  不再打开界面——「没检测到手机就不显示」。缺身份参数、缺权限、缺悬浮窗这些真走不下去的仍打开界面让车主处理。
- `WirelessController.surfaceUi`：静默模式下回连前**不再提前带界面**（v429 起走车机自带热点，
  不再需要「界面在前台才能开热点」），等投屏成功由 `ProjectionSurfacer` 带出。

**注意**：安卓 10 起后台打开界面要悬浮窗权限，后台起前台服务/通知也要对应权限；车机系统的自启动管理要放行。
首次用一台**从没配对过**的手机时，需要自己打开应用扫码（后台不会主动拉界面）。

## 17. USB 设备过滤的现状（行车记录仪等不会被碰）

有线链路的候选设备两层过滤，本来就不是「见 USB 设备就上」：

1. 清单 `res/xml/usb_device_filter.xml`：只列华为（0x12D1）/荣耀（0x339B）的几种产品号，其他设备不会拉起应用；
2. 运行时 `UsbDescriber.phoneMode` → `HuaweiPhone.classify`：非华为/荣耀厂商一律 `NOT_A_PHONE`；
   普通态还要求产品号在白名单，NCM 态要求确实有 CDC NCM 控制口 + CDC 数据口。

`WiredSession.scanDevices` 每秒读一次 `usb.deviceList` 只是**读系统设备列表**，不会对记录仪、U 盘、4G 模块
发权限请求或打开设备。若车上仍出现「记录仪的 USB 被占用/被拉起」，那是车机系统或别的互联服务的行为，
需要按现场现象（弹框内容、日志）再定位，不属于本应用的过滤范围。
