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
import io.github.gcbond.openhc.settings.UsbBlockList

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
    UsbBlockListRows()
}

/**
 * 「剔除的手机（只充电）」：把不连的那几台插上后逐台打开开关，有线对它们一律跳过，剩下的手机正常连。
 * 列表列的是这一刻插着的手机（所以要选哪台先插哪台）；已剔除但没插的也列出来，随时能取消。
 */
@Composable
private fun UsbBlockListRows() {
    val context = LocalContext.current
    val list = remember(context) { UsbBlockList(context) }
    var blocked by remember(context) { mutableStateOf(list.blocked) }
    val phones = remember(context) { UsbBlockList.phones(context) }
    RowTitle(stringResource(R.string.settings_usb_block_title))
    RowDescription(stringResource(R.string.settings_usb_block_summary))
    phones.forEach { (key, label) ->
        SwitchRow(
            title = label,
            summary = stringResource(if (blocked.containsKey(key)) R.string.settings_usb_block_on else R.string.settings_usb_block_off),
            checked = blocked.containsKey(key),
        ) { checked ->
            list.setBlocked(key, label, checked)
            blocked = list.blocked
        }
    }
    // 已剔除、此刻没插的：也得能取消，不然拔了的手机永远恢复不了。
    blocked.filterKeys { key -> phones.none { it.first == key } }.forEach { (key, label) ->
        SwitchRow(
            title = label,
            summary = stringResource(R.string.settings_usb_block_absent),
            checked = true,
        ) { checked ->
            list.setBlocked(key, label, checked)
            blocked = list.blocked
        }
    }
    if (phones.isEmpty() && blocked.isEmpty()) {
        RowNote(stringResource(R.string.settings_usb_block_empty), warn = false)
    }
}
