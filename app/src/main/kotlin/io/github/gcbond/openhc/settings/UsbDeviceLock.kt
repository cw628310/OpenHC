package io.github.gcbond.openhc.settings

import android.content.Context
import android.hardware.usb.UsbManager
import androidx.core.content.edit
import io.github.gcbond.openhc.platform.usb.PhoneUsbMode
import io.github.gcbond.openhc.platform.usb.UsbDeviceKey
import io.github.gcbond.openhc.platform.usb.UsbDescriber

/**
 * 设置「只连指定手机」（默认不限制）。车上几个 USB 口同时插着几部手机充电时用：
 * 选定以后，有线会话只对这一台发权限请求和 carInfo，其它设备一律跳过，那些口就只充电。
 *
 * 身份用厂商号 + 序列号（[UsbDeviceKey.of]），手机切成 USB 网卡后也认得出；读不到序列号的手机锁不了，
 * 不会出现在设置页的列表里。选的是手机不是口：换到别的口插同一台手机照样认。
 */
class UsbDeviceLock(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 锁定设备的身份；null = 不限制。 */
    val key: String? get() = prefs.getString(KEY_DEVICE, null)

    /** 设置页显示用的设备名（锁定那一刻记下的）。 */
    val label: String? get() = prefs.getString(KEY_LABEL, null)

    fun set(key: String?, label: String?) {
        prefs.edit {
            putString(KEY_DEVICE, key)
            putString(KEY_LABEL, label)
        }
    }

    companion object {
        /** 当前插着的、可以锁定的手机：华为/荣耀，且读得到序列号。返回「身份 to 显示名」。 */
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

        private const val FILE = "openhc-usb-lock"
        private const val KEY_DEVICE = "device"
        private const val KEY_LABEL = "label"
    }
}
