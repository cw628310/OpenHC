package io.github.gcbond.openhc.startup

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.wifi.runLocalAdbSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 后台检查/修复车机 hostapd 启动链（脚本见 assets/openhc_hotspot_fix.sh）。
 *
 * 只针对安卓 8/9 这类 hostapd 启动链会坏的旧车机；安卓 10 起热点布局不同，交给 0.3.6 自带的网络 ADB 方案。
 * 只在需要时调用 su，修复一次后写入标记，之后每次启动只做只读检查。没有 root 时再用本机网络 ADB 试一次。
 */
internal object HotspotFix {

    private const val TAG = "OpenHC-HSFIX"
    private const val CONF = "/data/misc/wifi/hostapd.conf"
    private val RCS = listOf(
        "/system/etc/init/hostapd.android.rc",
        "/vendor/etc/init/hostapd.android.rc",
        "/system/etc/init/hostapd.rc",
        "/vendor/etc/init/hostapd.rc",
    )
    private const val SCRIPT_ASSET = "openhc_hotspot_fix.sh"

    /**
     * 标记文件名带版本号：修复逻辑变了就让新版必跑一次，不会被旧版留下的「十分钟内刚试过」标记挡住。
     * 改了 adbFix / 脚本行为时同步升这里的版本号。
     */
    private const val MARKER = "hsfix.v2.last"
    private const val MARKER_FRESH_MS = 600_000L
    private const val SU_TIMEOUT_SECONDS = 90L

    /** ADB 推送脚本时写到车机上的临时位置（shell 域可写，不受 SELinux 限制）。 */
    private const val TMP_SCRIPT = "/data/local/tmp/openhc_hotspot_fix.sh"

    /**
     * base64 分块大小（字符数）。每块单独 `base64 -d` 再追加，所以必须是 4 的倍数；
     * 单条 shell 命令控制在 ~1 KB 出头，避开旧车机 adbd 对单条命令的长度限制（一次性 echo 8 KB 会失败）。
     */
    private const val B64_CHUNK = 1024

    private val started = AtomicBoolean(false)

    fun ensure(context: Context) {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
            Log.i(TAG, "安卓 ${Build.VERSION.RELEASE} 不使用 hostapd 脚本修复")
            return
        }
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        Thread({ work(app) }, "openhc-hsfix").apply { isDaemon = true }.start()
    }

    private fun work(context: Context) {
        try {
            Log.i(TAG, "开始检查 hostapd 启动链")
            val rc = RCS.firstOrNull { File(it).isFile } ?: run {
                Log.i(TAG, "找不到 hostapd 的 rc 文件")
                return
            }
            val line = serviceLine(rc)
            Log.i(TAG, "rc=$rc service=$line")

            val marker = File(context.filesDir, MARKER)
            val recently = marker.exists() && System.currentTimeMillis() - marker.lastModified() < MARKER_FRESH_MS
            val looksHealthy = line != null && line.contains(CONF) && binOk(line)
            if (looksHealthy && recently) {
                Log.i(TAG, "hostapd 启动链正常，且十分钟内刚检查过，跳过")
                return
            }

            // rc 看着正常不代表热点能用：真正让它起不来的常常是运行时环境（SELinux  enforcing、socket 目录
            // label 丢失），脚本的 runtime() 会修这些且幂等。所以即使 looksHealthy 也仍跑一次脚本，
            // 让脚本自己输出 result=healthy / result=fixed；只有「刚检查过」才跳过，避免反复打扰。
            val script = File(context.filesDir, SCRIPT_ASSET)
            copyAsset(context, SCRIPT_ASSET, script)

            var out = runSu(script)
            if (!out.contains("result=")) {
                out = adbFix(context, script) ?: out
            }

            marker.createNewFile()
            marker.setLastModified(System.currentTimeMillis())

            when {
                out.contains("result=fixed") -> {
                    Log.i(TAG, "hostapd 启动链已修复，需要重启车机")
                    toast(context, "热点启动链已修复，请重启车机")
                }
                out.contains("result=healthy") -> Log.i(TAG, "hostapd 启动链正常")
                out.contains("exit=") -> Log.i(TAG, "hostapd 启动链未修复：${brief(out)}")
                else -> Log.i(TAG, "hostapd 检查没有结果：${brief(out)}")
            }
        } catch (t: Throwable) {
            Log.i(TAG, "hostapd 检查出错：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun runSu(script: File): String {
        var out = ""
        for (su in listOf("su", "/system/xbin/su", "/sbin/su", "/system/bin/su", "/debug_ramdisk/su")) {
            out = run(listOf(su, "-c", "sh ${script.absolutePath} fix"))
            Log.i(TAG, "su=$su out=${brief(out)}")
            if (out.contains("FIX:") || out.contains("uid=0")) break
        }
        return out
    }

    /**
     * su 不可用时走本机网络 ADB（127.0.0.1:5555）：adbd 是 root 就直接跑。
     *
     * 整条修复（确认身份 → 推脚本 → 执行）复用同一条 ADB 连接：有的旧车机 adbd 第二条连接会立刻被拒，
     * 之前 `id` 成功但 `push` 返回 null 就是这个原因。脚本按 base64 分块推送，每条 shell 命令都很短，
     * 避开单条命令过长被 adbd 拒收。每一步的成败都写进诊断日志，不再像以前那样失败原因被吞掉。
     */
    private fun adbFix(context: Context, script: File): String? {
        return try {
            runLocalAdbSession(context) { client ->
                // 在这条连接上跑一条命令，失败记日志并返回 null（不中断整条连接，由调用方决定是否继续）。
                fun sh(label: String, cmd: String): String? = try {
                    client.shell(cmd)
                } catch (t: Throwable) {
                    Log.i(TAG, "adb 步骤失败[$label]：${t.javaClass.simpleName}: ${t.message}")
                    null
                }

                val id = sh("id", "id -u") ?: return@runLocalAdbSession null
                Log.i(TAG, "adb-id=${brief(id)}")
                val isRoot = id.trim().endsWith("0")
                if (!isRoot) {
                    Log.i(TAG, "adb 不是 root：${brief(id)}，su 也不可用，无法修复")
                    return@runLocalAdbSession id
                }

                // 分块把脚本写到 /data/local/tmp：每块 1024 个 base64 字符（4 的倍数，可独立解码），
                // 用 printf 原样输出再 base64 -d 追加，单条命令短，旧 adbd 也能收下。
                val b64 = Base64.encodeToString(readAll(script), Base64.NO_WRAP)
                if (sh("clear", ": > $TMP_SCRIPT") == null) return@runLocalAdbSession null
                var i = 0
                while (i < b64.length) {
                    val end = minOf(i + B64_CHUNK, b64.length)
                    if (sh("chunk-$i", "printf '%s' '${b64.substring(i, end)}' | base64 -d >> $TMP_SCRIPT") == null) {
                        return@runLocalAdbSession null
                    }
                    i = end
                }
                val wc = sh("chmod", "chmod 755 $TMP_SCRIPT && wc -c < $TMP_SCRIPT")
                Log.i(TAG, "adb 脚本已推送：${brief(wc?.trim() ?: "(null)")} 字节（源 ${readAll(script).size} 字节）")
                if (wc == null) return@runLocalAdbSession null

                val run = sh("fix", "sh $TMP_SCRIPT fix") ?: return@runLocalAdbSession null
                Log.i(TAG, "adb-fix=${brief(run)}")
                run
            }
        } catch (t: Throwable) {
            Log.i(TAG, "adb 修复出错：${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun run(command: List<String>): String {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            return "spawn-failed=${t.javaClass.simpleName}"
        }
        val buffer = ByteArrayOutputStream()
        val reader = Thread({
            try {
                process.inputStream.use { input ->
                    val bytes = ByteArray(4096)
                    while (true) {
                        val n = input.read(bytes)
                        if (n <= 0 || buffer.size() > 262_144) break
                        buffer.write(bytes, 0, n)
                    }
                }
            } catch (_: Throwable) {
            }
        }, "openhc-hsfix-read")
        reader.isDaemon = true
        reader.start()

        val done = try {
            process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            false
        }
        if (!done) process.destroy()
        try {
            reader.join(1_500)
        } catch (_: Throwable) {
        }
        val text = buffer.toString("UTF-8")
        return if (done) "exit=${process.exitValue()}\n$text" else "exit=timeout\n$text"
    }

    private fun serviceLine(path: String): String? = try {
        File(path).useLines { lines -> lines.firstOrNull { it.startsWith("service hostapd") } }
    } catch (t: Throwable) {
        null
    }

    private fun binOk(line: String): Boolean {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 3) return false
        val bin = File(parts[2])
        return bin.isFile && bin.canExecute()
    }

    private fun copyAsset(context: Context, name: String, out: File) {
        context.assets.open(name).use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        }
        out.setExecutable(true, false)
    }

    private fun readAll(file: File): ByteArray = file.readBytes()

    private fun brief(text: String): String {
        val oneLine = text.replace("\r", " ").replace("\n", " | ")
        return if (oneLine.length > 800) oneLine.take(800) + "..." else oneLine
    }

    private fun toast(context: Context, message: String) {
        try {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        } catch (_: Throwable) {
        }
    }
}
