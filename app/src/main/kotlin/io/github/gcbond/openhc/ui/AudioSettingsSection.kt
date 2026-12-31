package io.github.gcbond.openhc.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.settings.AudioPreferences

/**
 * 设置页「声音」一组：导航增益、通话声道、通话时对方的声音压低。改动在下次连接时生效。
 *
 * 只动车机侧的电平和路由，不碰车机的音量档，也不碰手机那边的音量：导航抬的是我们这一路的电平，
 * 对方的声音压的是通话那一路，车机麦克风送出去的声音不变。
 * （v427 删掉的那一整组「声音（实验）」里的均衡、左声道补偿、试听等没有恢复，这里只留这三项。）
 */
@Composable
internal fun AudioSettingsSection() {
    val context = LocalContext.current
    val prefs = remember(context) { AudioPreferences(context.applicationContext ?: context) }
    SettingsGroup(stringResource(R.string.settings_group_sound)) {
        NavigationGainSetting(prefs)
        CallStreamSetting(prefs)
        CallAttenuationSetting(prefs)
    }
}

/** 导航增益：导航播报比音乐小、听不清时往上调，只抬导航那一路。 */
@Composable
private fun NavigationGainSetting(prefs: AudioPreferences) {
    var db by remember { mutableIntStateOf(prefs.navigationGainDb) }
    val values = AudioPreferences.NAVIGATION_GAIN_CHOICES
    ChoiceRow(
        title = stringResource(R.string.settings_audio_nav_gain),
        summary = stringResource(R.string.settings_audio_nav_gain_summary),
        options = values.map {
            if (it == 0) stringResource(R.string.settings_audio_nav_gain_off) else stringResource(R.string.settings_audio_nav_gain_item, it)
        },
        selected = values.indexOf(db).coerceAtLeast(0),
        description = stringResource(R.string.settings_audio_nav_gain_hint),
    ) { index ->
        db = values[index]
        prefs.navigationGainDb = values[index]
    }
}

/** 通话声道：对方的声音放到车机的哪个声道，默认自动。 */
@Composable
private fun CallStreamSetting(prefs: AudioPreferences) {
    var stream by remember { mutableIntStateOf(prefs.callStream) }
    val values = CALL_STREAM_CHOICES
    ChoiceRow(
        title = stringResource(R.string.settings_audio_call_stream),
        summary = stringResource(R.string.settings_audio_call_stream_summary),
        options = values.map {
            if (it == AudioStreamChoice.AUTO) {
                stringResource(R.string.settings_audio_stream_auto)
            } else {
                stringResource(R.string.settings_audio_call_stream_item, it)
            }
        },
        selected = values.indexOf(stream).coerceAtLeast(0),
        description = stringResource(R.string.settings_audio_call_stream_hint),
    ) { index ->
        stream = values[index]
        prefs.callStream = values[index]
    }
}

/** 通话时对方的声音压低多少：0 为不压。 */
@Composable
private fun CallAttenuationSetting(prefs: AudioPreferences) {
    var db by remember { mutableIntStateOf(prefs.callAttenuationDb) }
    val values = AudioPreferences.CALL_ATTENUATION_CHOICES
    ChoiceRow(
        title = stringResource(R.string.settings_audio_call_attenuation),
        summary = stringResource(R.string.settings_audio_call_attenuation_summary),
        options = values.map {
            if (it == 0) {
                stringResource(R.string.settings_audio_call_attenuation_off)
            } else {
                stringResource(R.string.settings_audio_call_attenuation_item, it)
            }
        },
        selected = values.indexOf(db).coerceAtLeast(0),
        description = stringResource(R.string.settings_audio_call_attenuation_hint),
    ) { index ->
        db = values[index]
        prefs.callAttenuationDb = values[index]
    }
}

/** 通话声道可选的几个号：自动，以及实测过有独立通话/语音声道的车机号。 */
private val CALL_STREAM_CHOICES = listOf(AudioStreamChoice.AUTO, 3, 10, 11)
