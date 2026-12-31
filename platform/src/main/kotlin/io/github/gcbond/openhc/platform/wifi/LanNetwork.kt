package io.github.gcbond.openhc.platform.wifi

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread

/**
 * 「同一局域网」：不做热点、不找车机自带热点，直接用**车机当前已经连着的那个 Wi-Fi**（常见的是手机自己开的热点，
 * 或者店里那台路由器）当手机加入的网络。用法同 [LocalHotspotHandle]。
 *
 * 连接串（见 [io.github.gcbond.openhc.core.nearby.WifiConnectionInfo]）必须带网络名、BSSID、频率和一个 WPA2 口令，
 * 所以：
 * - 网络名、BSSID、频率从系统的当前连接里读（[WifiManager.getConnectionInfo]，安卓 8 上读得到；读不到就明说）；
 * - 口令只能由车主填（普通应用读不到已保存网络的口令），就是这套 Wi-Fi 的密码；
 * - 车机在这个网络上的 IPv4 从同一份连接信息里拿，找不到网卡名时报「读不到地址」。
 *
 * 开着期间每 [WATCH_MS] 看一次还连着没有（车机断网、换了网络都算丢了），丢了报 [LocalHotspotEvents.onLost]。
 * 线程：自己的工作线程；[LocalHotspotEvents] 在这条线程上回调。
 */
class LanNetwork(
    context: Context,
    private val passphrase: String,
    private val events: LocalHotspotEvents,
    private val log: (String) -> Unit,
) : LocalHotspotHandle {
    private val app: Context = context.applicationContext ?: context
    private val thread = HandlerThread("OpenHC-LanNetwork").also { it.start() }
    private val handler = Handler(thread.looper)

    // 以下只在工作线程上访问。
    private var stopped = false
    private var ready: LocalHotspot? = null
    private var failReason: String? = null
    private val watch = Runnable { watch() }

    override fun start() {
        handler.post {
            log("用同一局域网（车机当前连着的 Wi-Fi），不做热点")
            val hotspot = resolve()
            if (hotspot == null) {
                stopped = true
                events.onFailed(failReason ?: "读不到车机连着的 Wi-Fi")
                return@post
            }
            ready = hotspot
            log("同一局域网就绪：$hotspot（口令由车主填写）")
            events.onReady(hotspot)
            handler.postDelayed(watch, WATCH_MS)
        }
    }

    /** 拼出当前这个 Wi-Fi 的热点信息；拼不出来时把原因写进 [failReason]，返回 null。 */
    @Suppress("DEPRECATION")
    private fun resolve(): LocalHotspot? {
        val info = connection()
        if (info == null) {
            failReason = "车机现在没连着 Wi-Fi：「同一局域网」要求先在车机设置里连上手机的热点（或同一个路由器），再填好它的密码"
            return null
        }
        val ssid = LocalHotspotRules.networkName(info.ssid.orEmpty())
        if (ssid == null) {
            failReason = "读不到车机连着的 Wi-Fi 名称（安卓可能要求定位权限，或系统把名称藏起来了）"
            return null
        }
        val bssid = info.bssid?.lowercase()?.takeIf { MAC.matches(it) }
        if (bssid == null) {
            failReason = "读不到车机连着的 Wi-Fi 的 BSSID，手机认不出这个网络，多半连不上"
            return null
        }
        val ip = ipv4(info.ipAddress)
        if (ip == null) {
            failReason = "车机在这个 Wi-Fi 上还没有 IPv4 地址，等它连好再开始"
            return null
        }
        val frequency = info.frequency
        if (frequency <= 0) {
            failReason = "读不到这个 Wi-Fi 的频率，手机按它找网，填错就连不上"
            return null
        }
        val iface = InterfaceAddresses.ipv4Snapshot().entries.firstOrNull { ip in it.value }?.key ?: "wlan0"
        return LocalHotspot(
            ip, ssid, bssid, passphrase, frequency, iface,
            HotspotMacSource.REPORTED, HotspotFrequencySource.REPORTED, HotspotSecurity.OK,
        )
    }

    override fun stop() {
        handler.post {
            stopped = true
            handler.removeCallbacksAndMessages(null)
            thread.quitSafely()
        }
    }

    private fun watch() {
        val current = ready ?: return
        if (stopped) return
        val info = connection()
        if (info == null || ipv4(info.ipAddress) != current.localIp) {
            stopped = true
            events.onLost("车机退出了这个 Wi-Fi（「同一局域网」要求车机一直连着它）")
            return
        }
        handler.postDelayed(watch, WATCH_MS)
    }

    @Suppress("DEPRECATION")
    private fun connection(): android.net.wifi.WifiInfo? = try {
        val manager = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        manager?.connectionInfo?.takeIf { it.networkId != -1 }
    } catch (e: RuntimeException) {
        null
    }

    /** 系统给的 IPv4 是网络字节序的整数；没地址返回 null。 */
    private fun ipv4(value: Int): String? {
        if (value == 0) return null
        return "${value and 0xFF}.${value ushr 8 and 0xFF}.${value ushr 16 and 0xFF}.${value ushr 24 and 0xFF}"
    }

    private companion object {
        const val WATCH_MS = 2_000L
        val MAC = Regex("^([0-9a-f]{2}:){5}[0-9a-f]{2}$")
    }
}
