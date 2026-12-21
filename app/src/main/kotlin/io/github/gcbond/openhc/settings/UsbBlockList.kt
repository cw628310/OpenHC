package io.github.gcbond.openhc.settings

import android.content.Context
import android.hardware.usb.UsbManager
import androidx.core.content.edit
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDeviceKey
import io.github.gcbond.openhc.platform.usb.UsbDescriber

/**
 * 设置「剔除的手机（只充电）」，可以选多台。车上几个 USB 口同时插着几部手机充电时用：
 * 把不连的那几台插上、逐台勾掉，有线会话就对它们一律跳过（不发权限请求、不发 carInfo），
 * 剩下没剔除的手机正常连接。
 *
 * 身份用厂商号 + 序列号（[UsbDeviceKey.of]），手机切成 USB 网卡后也认得出；读不到序列号的手机剔除不了，
 * 不会出现在设置页的列表里。认的是手机不是口：换口插照样剔除，拔掉再插也记得。
 */
class UsbBlockList(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 剔除名单：身份 to 显示名（勾选那一刻记下的产品名）。 */
    val blocked: Map<String, String>
        get() = prefs.all.mapNotNull { (key, value) ->
            if (key.startsWith(PREFIX) && value is String) key.removePrefix(PREFIX) to value else null
        }.toMap()

    val keys: Set<String> get() = blocked.keys

    fun setBlocked(key: String, label: String, blocked: Boolean) {
        prefs.edit {
            if (blocked) putString(PREFIX + key, label) else remove(PREFIX + key)
        }
    }

    companion object {
        /** 当前插着的、可以剔除的手机：华为/荣耀，且读得到序列号。返回「身份 to 显示名」。 */
        fun phones(context: Context): List<Pair<String, String>> {
            val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return emptyList()
            return try {
                usb.deviceList.values
                    .filter { UsbDescriber.phoneMode(it) != PhoneUsbMode.NOT_A_PHONE }
                    .mapNotNull { device -> UsbDeviceKey.of(device)?.let { it to UsbDeviceKey.label(device) } }
                    .distinctBy { it.first }
            } catch (e: RuntimeException) {
                emptyList()
            }
        }

        private const val FILE = "openhc-usb-block"
        private const val PREFIX = "dev:"
    }
}
