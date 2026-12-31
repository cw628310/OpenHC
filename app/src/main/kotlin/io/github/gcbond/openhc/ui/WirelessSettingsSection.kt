package io.github.gcbond.openhc.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.platform.bluetooth.BleBeacon
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.WirelessPreferences

/**
 * 无线连接的两项设置在设置页里分在两组：「连接方式」里是只用数据线连接，「启动」里是自动连接手机。切换立即生效。
 *
 * 这两行分在不同的组里、又互相影响（只用数据线连接开着时提示别的不起作用，自动连接手机开着时「启动」组要列出悬浮窗权限），
 * 所以状态放在这里，由设置页创建一份（[rememberWirelessSettingsState]）传给各行。BLE 广播的调试项随被动等待一起不再显示。
 */
@Stable
internal class WirelessSettingsState(context: Context) {
    private val prefs = WirelessPreferences(context)
    private val controller = (context.applicationContext as? OpenHcApp)?.wireless

    var wiredOnly by mutableStateOf(prefs.wiredOnly)
        private set
    var preferWired by mutableStateOf(prefs.preferWired)
        private set
    var lanMode by mutableStateOf(prefs.lanMode)
        private set
    var carHotspotFallback by mutableStateOf(prefs.carHotspotFallback2G)
        private set
    var autoConnectMode by mutableStateOf(prefs.autoConnectMode)
        private set
    /** 「自动」这张卡显示这次会走哪条路：车机能不能发 BLE 广播。 */
    val bleSupported: Boolean = run {
        val adapter = BluetoothStatus.adapter(context)
        adapter != null && BleBeacon.support(adapter) is BleBeacon.Support.Available
    }
    val connectOnBluetooth: Boolean get() = autoConnectMode.enabled
    var quickConnect by mutableStateOf(prefs.quickConnect)
        private set
    var wifiDirect by mutableStateOf(prefs.wifiDirect)
        private set
    var carHotspot by mutableStateOf(prefs.carHotspot)
        private set
    var carHotspotName by mutableStateOf(prefs.carHotspotName)
        private set
    var carHotspotPassword by mutableStateOf(prefs.carHotspotPassword)
        private set
    var carHotspotFiveGhz by mutableStateOf(prefs.carHotspotFiveGhz)
        private set

    fun changeWiredOnly(value: Boolean) {
        wiredOnly = value
        prefs.wiredOnly = value
        controller?.onWiredOnlyChanged()
    }

    /** 无线方式：0 车机开热点、1 直连、2 车机自带热点。下一次无线连接生效，正在进行的连接照旧。 */
    fun changeWirelessMode(mode: Int) {
        wifiDirect = mode == 1
        carHotspot = mode == 2
        prefs.wifiDirect = wifiDirect
        prefs.carHotspot = carHotspot
    }

    fun changeCarHotspotName(value: String) {
        carHotspotName = value
        prefs.carHotspotName = value
    }

    fun changeCarHotspotPassword(value: String) {
        carHotspotPassword = value
        prefs.carHotspotPassword = value
    }

    fun changeCarHotspotFiveGhz(value: Boolean) {
        carHotspotFiveGhz = value
        prefs.carHotspotFiveGhz = value
    }

    fun changeAutoConnectMode(mode: AutoConnectMode) {
        autoConnectMode = mode
        prefs.autoConnectMode = mode
        controller?.onAutoConnectChanged()
    }

    fun changeQuickConnect(value: Boolean) {
        quickConnect = value
        prefs.quickConnect = value
    }

    /** 有线优先 / 无线优先：下一次无线连接开始时读，立即生效（自动连接手机也按它判断）。 */
    fun changePreferWired(value: Boolean) {
        preferWired = value
        prefs.preferWired = value
    }

    /** 同一局域网：下一次无线连接开始时读。 */
    fun changeLanMode(value: Boolean) {
        lanMode = value
        prefs.lanMode = value
    }

    /** 频段兜底：下一次无线连接没连成时用它决定要不要改到 2.4 GHz。 */
    fun changeCarHotspotFallback(value: Boolean) {
        carHotspotFallback = value
        prefs.carHotspotFallback2G = value
    }

}

@Composable
internal fun rememberWirelessSettingsState(): WirelessSettingsState {
    val context = LocalContext.current
    return remember(context) { WirelessSettingsState(context) }
}

/** 只用数据线连接（默认关）：开着时无线关掉，提示自动连接手机不起作用。 */
@Composable
internal fun WiredOnlySetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_wired_only),
        summary = stringResource(R.string.settings_wireless_wired_only_summary),
        checked = state.wiredOnly,
        description = stringResource(R.string.settings_wireless_wired_only_hint),
        note = if (state.wiredOnly) stringResource(R.string.settings_wireless_wired_only_note) else null,
        onCheckedChange = state::changeWiredOnly,
    )
}

/**
 * 自动连接手机：四张卡片选一个（自动 / 车机客户端模式 / BLE 广播 / 关闭），默认车机客户端模式（快速回连）。
 * 选中的模式在应用启动、回到前台时按它自动连；「自动」按车机能不能发 BLE 广播分流。改完立即生效。
 */
@Composable
internal fun ConnectOnBluetoothSetting(state: WirelessSettingsState) {
    val modes = AutoConnectMode.entries
    CardChoiceRow(
        title = stringResource(R.string.settings_auto_mode),
        summary = stringResource(R.string.settings_wireless_connect_on_bt_summary),
        options = listOf(
            CardOption(
                stringResource(R.string.settings_auto_mode_auto),
                stringResource(
                    if (state.bleSupported) R.string.settings_auto_mode_auto_ble else R.string.settings_auto_mode_auto_client,
                ),
            ),
            CardOption(stringResource(R.string.settings_auto_mode_client), stringResource(R.string.settings_auto_mode_client_text)),
            CardOption(stringResource(R.string.settings_auto_mode_beacon), stringResource(R.string.settings_auto_mode_beacon_text)),
            CardOption(stringResource(R.string.settings_auto_mode_off), stringResource(R.string.settings_auto_mode_off_text)),
        ),
        selected = modes.indexOf(state.autoConnectMode).coerceAtLeast(0),
        description = stringResource(R.string.settings_auto_mode_hint),
        detail = { index ->
            when (modes[index]) {
                AutoConnectMode.CLIENT -> {
                    { DetailNote(stringResource(R.string.settings_auto_mode_client_note)) }
                }
                AutoConnectMode.BEACON -> {
                    { DetailNote(stringResource(R.string.settings_auto_mode_beacon_note), warn = true) }
                }
                AutoConnectMode.AUTO -> {
                    { DetailNote(stringResource(R.string.settings_auto_mode_auto_note)) }
                }
                AutoConnectMode.OFF -> null
            }
        },
    ) { state.changeAutoConnectMode(modes[it]) }
}

/** 首页显示「快速回连」（默认关）：开着时首页在「开始连接」左边多一个一键回连按钮。 */
@Composable
internal fun QuickConnectSetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_quick_connect),
        summary = stringResource(R.string.settings_wireless_quick_connect_summary),
        checked = state.quickConnect,
        description = stringResource(R.string.settings_wireless_quick_connect_hint),
        onCheckedChange = state::changeQuickConnect,
    )
}

/**
 * 优先连接：有线、无线都能连时先走哪个（默认有线优先）。
 *
 * 有线优先时插着数据线就不开始无线；换成无线优先，插着线也照常走无线（自动连接手机也不因为有线正连着而跳过）。
 */
@Composable
internal fun PreferWiredSetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_prefer_wired),
        summary = stringResource(R.string.settings_wireless_prefer_wired_summary),
        checked = state.preferWired,
        description = stringResource(R.string.settings_wireless_prefer_wired_hint),
        onCheckedChange = state::changePreferWired,
    )
}

/**
 * 无线方式固定「车机自带热点」（429 起）：本分支不再提供「车机开热点（LocalOnlyHotspot）」和「WiFi 直连」，
 * 这一行只展示方式并展开热点名/密码/频段设置。偏好读取已在 WirelessPreferences 里钉死。
 *
 * 「同一局域网」开着时不做热点，用车主填的密码 + 车机当前连着的 Wi-Fi 拼连接串（见 LanNetwork）；
 * 这时热点名那一栏不用填，「频段」也不起作用（频率从当前连接里读）。
 */
@Composable
internal fun WirelessModeSetting(state: WirelessSettingsState) {
    CardChoiceRow(
        title = stringResource(R.string.settings_wireless_mode),
        summary = stringResource(R.string.settings_wireless_mode_summary),
        options = listOf(
            CardOption(stringResource(R.string.settings_wireless_mode_car), stringResource(R.string.settings_wireless_mode_car_text)),
        ),
        selected = 0,
        description = stringResource(R.string.settings_wireless_mode_car_note),
        detail = {
            {
                LanModeSetting(state)
                CarHotspotFields(state)
                CarHotspotFallbackSetting(state)
                CarHotspotAutoSetting()
                ScanPauseSetting()
            }
        },
    ) { }
}

/** 「同一局域网」开关：车机先连上手机的热点（或同一个路由器），OpenHC 不再开热点。 */
@Composable
private fun LanModeSetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_wireless_lan),
        summary = stringResource(R.string.settings_wireless_lan_summary),
        checked = state.lanMode,
        description = stringResource(R.string.settings_wireless_lan_hint),
        note = if (state.lanMode) stringResource(R.string.settings_wireless_lan_note) else null,
        onCheckedChange = state::changeLanMode,
    )
}

/** 频段兜底：5 GHz 没连成时自动改用 2.4 GHz 再试一次（只往下兜）。 */
@Composable
private fun CarHotspotFallbackSetting(state: WirelessSettingsState) {
    SwitchRow(
        title = stringResource(R.string.settings_car_hotspot_fallback),
        summary = stringResource(R.string.settings_car_hotspot_fallback_summary),
        checked = state.carHotspotFallback,
        description = stringResource(R.string.settings_car_hotspot_fallback_hint),
        enabled = !state.lanMode,
        onCheckedChange = state::changeCarHotspotFallback,
    )
}


/** 车机自带热点的名称、密码（输入即保存，密码显示成圆点；宽屏时并排）和频段。 */
@Composable
private fun CarHotspotFields(state: WirelessSettingsState) {
    GroupRow(spacing = 8.dp) {
        val name: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = state.carHotspotName,
                onValueChange = { state.changeCarHotspotName(it) },
                label = { Text(stringResource(R.string.settings_car_hotspot_name)) },
                singleLine = true,
                modifier = modifier,
            )
        }
        val password: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(
                value = state.carHotspotPassword,
                onValueChange = { state.changeCarHotspotPassword(it) },
                label = { Text(stringResource(R.string.settings_car_hotspot_password)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = modifier,
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= FIELDS_ACROSS_MIN) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    name(Modifier.weight(1f))
                    password(Modifier.weight(1f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    name(Modifier.fillMaxWidth())
                    password(Modifier.fillMaxWidth())
                }
            }
        }
        if (state.carHotspotName.isEmpty() || state.carHotspotPassword.isEmpty()) {
            RowNote(stringResource(R.string.settings_car_hotspot_missing))
        }
    }
    ChoiceRow(
        title = stringResource(R.string.settings_car_hotspot_band),
        summary = stringResource(R.string.settings_car_hotspot_band_summary),
        options = listOf("2.4 GHz", "5 GHz"),
        selected = if (state.carHotspotFiveGhz) 1 else 0,
        description = stringResource(R.string.settings_car_hotspot_band_hint),
    ) { state.changeCarHotspotFiveGhz(it == 1) }
}

/** 热点名和密码并排放的最小宽度。 */
private val FIELDS_ACROSS_MIN = 560.dp
