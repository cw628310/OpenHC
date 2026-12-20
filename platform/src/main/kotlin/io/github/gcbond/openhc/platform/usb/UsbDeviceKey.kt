package io.github.gcbond.openhc.platform.usb

import android.hardware.usb.UsbDevice
import java.util.Locale

/**
 * 「只连指定手机」用的设备身份：厂商号 + 序列号。
 *
 * 为什么不用厂商号 + 产品号：手机收到 carInfo 切成 USB 网卡后产品号会变（普通态 0x107D… → NCM 态另一个），
 * 按产品号锁定会在切网卡那一刻把自己关在门外。序列号在一次插入的两个状态里都保持不变，所以用它。
 * 设备节点名（/dev/bus/usb/…）在切网卡后也会变，同样不能用。
 *
 * 读不到序列号的设备返回 null：这种设备锁不了，设置页不列出来，也不会被「只连指定手机」匹配上。
 */
object UsbDeviceKey {

    fun of(device: UsbDevice): String? {
        val serial = try {
            device.serialNumber
        } catch (e: RuntimeException) {
            null
        }
        if (serial.isNullOrBlank()) return null
        return "%04x#%s".format(Locale.ROOT, device.vendorId, serial)
    }

    /** 设置页显示用：产品名，读不到就写厂商号 + 产品号。 */
    fun label(device: UsbDevice): String {
        val name = try {
            device.productName
        } catch (e: RuntimeException) {
            null
        }
        return name?.takeIf { it.isNotBlank() }
            ?: "%04x:%04x".format(Locale.ROOT, device.vendorId, device.productId)
    }
}
