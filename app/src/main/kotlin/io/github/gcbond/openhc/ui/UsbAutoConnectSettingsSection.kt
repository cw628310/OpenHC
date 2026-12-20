package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.UsbAutoConnect
import io.github.gcbond.openhc.settings.UsbDeviceLock

/** 「连接方式」组里的一行：插线时不再弹窗（含插线就连），默认关，立即生效。机制见 [UsbAutoConnect]。 */
@Composable
internal fun UsbAutoConnectSettingsSection() {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(UsbAutoConnect.isEnabled(context)) }
    SwitchRow(
        title = stringResource(R.string.settings_usb_auto),
        summary = stringResource(R.string.settings_usb_auto_summary),
        checked = enabled,
        description = stringResource(if (enabled) R.string.settings_usb_auto_hint_on else R.string.settings_usb_auto_hint_off),
    ) {
        UsbAutoConnect.setEnabled(context, it)
        // 以系统里的实际状态为准（切换失败时开关弹回去）。
        enabled = UsbAutoConnect.isEnabled(context)
    }
    UsbDeviceLockRow()
}

/**
 * 「只连指定手机」：选定后有线只认这一台，其它插着充电的设备直接跳过（只充电）。
 * 列表列的是这一刻插着的手机，所以选之前要把手机插上；已选的手机此刻没插时也保留在选项里，不会被冲掉。
 */
@Composable
private fun UsbDeviceLockRow() {
    val context = LocalContext.current
    val lock = remember(context) { UsbDeviceLock(context) }
    var locked by remember(context) { mutableStateOf(lock.key) }
    // 进页面时列一次当前插着的手机；读不到序列号的手机锁不了，不在列表里。
    val phones = remember(context) { UsbDeviceLock.phones(context) }
    val keys = mutableListOf<String?>(null)
    val names = mutableListOf(context.getString(R.string.settings_usb_only_phone_none))
    phones.forEach { (key, label) ->
        keys.add(key)
        names.add(label)
    }
    if (locked != null && locked !in keys) {
        keys.add(locked)
        names.add(lock.label ?: context.getString(R.string.settings_usb_only_phone_absent))
    }
    ChoiceRow(
        title = stringResource(R.string.settings_usb_only_phone),
        summary = stringResource(R.string.settings_usb_only_phone_summary),
        options = names,
        selected = keys.indexOf(locked).coerceAtLeast(0),
    ) { index ->
        val key = keys[index]
        lock.set(key, if (key == null) null else names[index])
        locked = key
    }
}
