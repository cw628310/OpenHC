package io.github.gcbond.openhc.platform.usb

import io.github.gcbond.openhc.platform.log.Log
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 部分国产车机（百度 Apollo 车机系统一系，含若干吉利 / 福特 / 长城的定制版）在
 * `/system/lib/modules/bd_nf.ko` 里带了一个内核级流量防火墙：按「进程名 + 允许的网卡」比对，
 * 默认只放行 `wlan0` / `wwan0`，本应用走 `tun0` 的包会被直接丢掉，用户态完全看不到。
 *
 * 表现：有线连上、TUN 建好、控制连接握手能过，之后认证卡住几秒，手机自己断开；无线走 `wlan0` 不受影响。
 * 丢包不是 100%，所以还会出现「冷启动第一次能通、断开重连必挂」。
 *
 * 这里在每次开机后第一次开始 TUN 会话时卸掉这个模块（只在本次开机有效，重启后照旧加载）。
 * 不改 `/system`、不写厂商白名单（实测写进去也照样丢包）。没有 root 时什么都不做。
 */
internal object VendorFirewall {

    private const val TAG = "OpenHC-Wired"
    private const val SU = "/system/bin/su"
    private const val MODULE = "bd_nf"

    /** 模块一次开机只加载一次，卸掉就不会回来，所以一个进程只查一次。 */
    private val attempted = AtomicBoolean(false)

    /** 在后台线程里检查并卸载，立即返回。 */
    fun detachOnceAsync() {
        if (!attempted.compareAndSet(false, true)) return
        Thread({
            try {
                detach()
            } catch (e: Exception) {
                Log.i(TAG, "检查厂商丢包模块出错：${e.javaClass.simpleName}: ${e.message}")
            }
        }, "OpenHC-VendorFirewall").apply { isDaemon = true }.start()
    }

    private fun detach() {
        val before = su("lsmod") ?: return
        if (!loaded(before)) {
            Log.i(TAG, "厂商丢包模块 $MODULE 未加载")
            return
        }
        Log.i(TAG, "发现厂商丢包模块 $MODULE 会丢弃 tun0 上本应用的包，尝试卸载")
        val output = su("rmmod $MODULE") ?: return
        val after = su("lsmod")
        when {
            after == null -> Log.i(TAG, "卸载 $MODULE 后无法确认状态")
            loaded(after) -> Log.i(TAG, "卸载 $MODULE 失败：${output.trim().ifEmpty { "无输出" }}")
            else -> Log.i(TAG, "已卸载 $MODULE（本次开机内有效）")
        }
    }

    /** `lsmod` 输出里有没有这个模块（第一列是模块名）。 */
    private fun loaded(lsmod: String): Boolean =
        lsmod.lineSequence().any { it.trim().substringBefore(' ').substringBefore('\t') == MODULE }

    /** 以 root 跑一条命令并返回输出；没有 root、调用失败或超时返回 null（各记一行日志）。 */
    private fun su(command: String): String? {
        if (!File(SU).canExecute()) {
            Log.i(TAG, "没有 $SU，跳过厂商丢包模块检查")
            return null
        }
        val process = try {
            ProcessBuilder(SU, "-c", command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            Log.i(TAG, "调用 $SU 失败：${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        return try {
            if (!process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroy()
                Log.i(TAG, "su $command 超时")
                null
            } else {
                process.inputStream.bufferedReader().use { it.readText() }
            }
        } catch (e: Exception) {
            process.destroy()
            Log.i(TAG, "等待 su $command 出错：${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private const val SU_TIMEOUT_SECONDS = 5L
}
