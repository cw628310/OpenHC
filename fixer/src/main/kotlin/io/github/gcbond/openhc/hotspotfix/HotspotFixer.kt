package io.github.gcbond.openhc.hotspotfix

import android.content.Context
import android.util.Base64
import io.github.gcbond.openhc.core.common.adb.AdbAuth
import io.github.gcbond.openhc.core.common.adb.AdbClient
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.TimeUnit

/**
 * 一键修复车机 hostapd 启动链：把 OpenHC 里那套逻辑（`HotspotFix` + `hotspot_fix.sh`）搬成一个独立小工具。
 *
 * 顺序和 OpenHC 一样：**先 su，再本机网络 ADB**。
 * - su：`su -c "sh <脚本> fix"`，脚本自己以 `id -u` 判断是不是 root；
 * - 没有 su：连 `127.0.0.1:5555`（车机自己的 adbd）。第一次连先把本应用生成的 RSA 公钥发过去，车机上弹
 *   「允许调试吗」由车主勾「一律允许」；之后单独开一条连接试，认了就在这条连接上跑完所有命令
 *   （旧车机 adbd 第二条连接会被拒，所以必须复用一条）。脚本按 base64 分块写进 /data/local/tmp，
 *   每条 shell 命令都很短，避开旧 adbd 对单条命令长度的限制。
 * - adbd 不是 root（`id -u` 不是 0）时修不了：脚本要写 /system 和改 SELinux。
 *
 * 输出逐行交给 [onLine]（`FIX: ...` 是脚本自己的判定行），结束后给 [Outcome]。
 */
internal object HotspotFixer {

    /** 修复脚本（和 OpenHC 里 assets/openhc_hotspot_fix.sh 同一份，见 .trae/skills/android8-hotspot-fix）。 */
    private const val SCRIPT_ASSET = "hotspot_fix.sh"

    /** 车机上执行脚本用的临时位置（shell 域可写）。 */
    private const val TMP_SCRIPT = "/data/local/tmp/openhc_hotspot_fix.sh"

    /** base64 分块大小：必须是 4 的倍数，单条命令约 1KB 出头。 */
    private const val B64_CHUNK = 1024

    private const val SU_TIMEOUT_SECONDS = 90L
    private const val CONNECT_TIMEOUT_MS = 2_000
    private const val HANDSHAKE_TIMEOUT_MS = 8_000
    private const val COMMAND_TIMEOUT_MS = 30_000
    private const val APPROVAL_TIMEOUT_MS = 60_000L
    private const val APPROVAL_POLL_MS = 2_000L

    private val SU_PATHS = listOf("su", "/system/xbin/su", "/system/bin/su", "/sbin/su", "/debug_ramdisk/su")

    enum class Outcome { HEALTHY, FIXED, FAILED, NO_ROOT, NO_ADB, ERROR }

    /** 在后台线程上跑一次修复；[onLine] 与 [onDone] 都在调用线程（不是主线程）上回调，调用方自己切回去。 */
    fun run(context: Context, onLine: (String) -> Unit, onDone: (Outcome) -> Unit) {
        val outcome = try {
            val script = copyAsset(context, onLine)
            var out = runSu(script, onLine)
            if (!out.contains("result=")) {
                onLine("— su 没有结果，改用本机网络 ADB（127.0.0.1:5555）—")
                val adb = adbFix(context, script, onLine)
                if (adb != null) out = adb else return finish(Outcome.NO_ADB, onDone)
            }
            classify(out, onLine)
        } catch (t: Throwable) {
            onLine("出错：${t.javaClass.simpleName}: ${t.message}")
            Outcome.ERROR
        }
        finish(outcome, onDone)
    }

    private fun finish(outcome: Outcome, onDone: (Outcome) -> Unit) {
        onDone(outcome)
    }

    private fun classify(out: String, onLine: (String) -> Unit): Outcome = when {
        out.contains("result=healthy") -> Outcome.HEALTHY
        out.contains("result=fixed") -> Outcome.FIXED
        out.contains("root=no") || out.contains("uid=") -> Outcome.NO_ROOT
        else -> Outcome.FAILED
    }

    // ---------------------------------------------------------------- su

    private fun runSu(script: File, onLine: (String) -> Unit): String {
        var last = ""
        for (su in SU_PATHS) {
            onLine("试 $su …")
            val result = exec(listOf(su, "-c", "sh ${script.absolutePath} fix"), onLine)
            last = result
            if (result.contains("FIX:") || result.contains("uid=0")) return result
        }
        return last
    }

    private fun exec(command: List<String>, onLine: (String) -> Unit): String {
        val process = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            onLine("启动失败：${t.javaClass.simpleName}")
            return "spawn-failed=${t.javaClass.simpleName}"
        }
        val out = StringBuilder()
        val reader = Thread({
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    out.append(line).append('\n')
                    onLine(line)
                }
            } catch (_: Throwable) {
            }
        }, "hsfixer-read").apply { isDaemon = true }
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
        return "exit=${if (done) process.exitValue() else "timeout"}\n$out"
    }

    // ---------------------------------------------------------------- 本机网络 ADB

    /**
     * 本机 adbd：先请求授权（车机弹框），再在新的连接上跑完所有命令。
     * 连不上（没开网络 ADB）返回 null；连上但不是 root 也会返回输出（调用方按 root=no 处理）。
     */
    private fun adbFix(context: Context, script: File, onLine: (String) -> Unit): String? {
        val keys = try {
            loadKeys(context)
        } catch (t: Throwable) {
            onLine("ADB 钥匙读不了：${t.javaClass.simpleName}")
            return null
        }
        if (!offerKey(context, keys, onLine)) return null

        val client = approvedSession(keys, onLine) ?: run {
            onLine("车机没有认可本应用的 ADB 钥匙（没点「允许」，或没勾「一律允许」）")
            return null
        }
        val socket = client.socket
        return try {
            socket.soTimeout = COMMAND_TIMEOUT_MS
            fun sh(cmd: String): String {
                val text = client.client.shell(cmd)
                onLine("adb> $cmd")
                text.lineSequence().filter { it.isNotBlank() }.forEach { onLine("  $it") }
                return text
            }
            val uid = sh("id -u").trim()
            if (!uid.endsWith("0")) {
                onLine("adbd 不是 root（id -u = ${uid.ifEmpty { "?" }}）：脚本要写 /system、改 SELinux，非 root 修不了")
                return "uid=$uid"
            }
            val b64 = Base64.encodeToString(script.readBytes(), Base64.NO_WRAP)
            sh(": > $TMP_SCRIPT")
            var i = 0
            while (i < b64.length) {
                val end = minOf(i + B64_CHUNK, b64.length)
                sh("printf '%s' '${b64.substring(i, end)}' | base64 -d >> $TMP_SCRIPT")
                i = end
            }
            sh("chmod 755 $TMP_SCRIPT && wc -c < $TMP_SCRIPT")
            sh("sh $TMP_SCRIPT fix")
        } catch (e: IOException) {
            onLine("ADB 执行出错：${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    /** 先把公钥发给车机让它弹授权框；连不上说明没开网络 ADB，返回 false。 */
    private fun offerKey(context: Context, keys: KeyPair, onLine: (String) -> Unit): Boolean {
        val socket = open() ?: run {
            onLine("连不上 127.0.0.1:5555：车机没开「网络 ADB」（开发者选项），也没有 su")
            return false
        }
        return try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val client = AdbClient(BufferedInputStream(socket.getInputStream()), socket.getOutputStream(), keys, COMMENT)
            val access = client.connect(mayAsk = true)
            onLine("已请求车机授权（$access）" + if (access == AdbClient.Access.READY) "" else "：车机上弹「允许调试吗」时请勾「一律允许」再点「允许」")
            true
        } catch (e: IOException) {
            onLine("ADB 握手出错：${e.javaClass.simpleName}")
            true
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    /** 每 2 秒开一条新连接试，直到车机认这把钥匙（最多 60 秒）。认了就把这条连接交给调用方用。 */
    private fun approvedSession(keys: KeyPair, onLine: (String) -> Unit): Session? {
        val deadline = System.currentTimeMillis() + APPROVAL_TIMEOUT_MS
        var waited = 0L
        while (System.currentTimeMillis() < deadline) {
            val socket = open() ?: return null
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                val client = AdbClient(BufferedInputStream(socket.getInputStream()), socket.getOutputStream(), keys, COMMENT)
                when (client.connect(mayAsk = false)) {
                    AdbClient.Access.READY -> {
                        onLine("本机 ADB 已授权（等了 ${waited / 1000} 秒）")
                        return Session(socket, client)
                    }
                    AdbClient.Access.TLS_ONLY -> {
                        onLine("车机的网络 ADB 只接受加密无线调试，本工具用不了")
                        socket.close()
                        return null
                    }
                    else -> socket.close()
                }
            } catch (e: IOException) {
                try {
                    socket.close()
                } catch (_: IOException) {
                }
            }
            try {
                Thread.sleep(APPROVAL_POLL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            waited += APPROVAL_POLL_MS
        }
        return null
    }

    private class Session(val socket: Socket, val client: AdbClient)

    private fun open(): Socket? {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 5555), CONNECT_TIMEOUT_MS)
            socket
        } catch (e: IOException) {
            try {
                socket.close()
            } catch (_: IOException) {
            }
            null
        }
    }

    /** 本应用自己的 ADB 钥匙（2048 位 RSA），存在私有目录；和 OpenHC 用的是两把，互不影响。 */
    private fun loadKeys(context: Context): KeyPair = synchronized(KEY_LOCK) {
        val dir = File(context.noBackupFilesDir, "adb")
        val private = File(dir, "key")
        val public = File(dir, "key.pub")
        val factory = KeyFactory.getInstance("RSA")
        if (private.isFile && public.isFile) {
            return KeyPair(
                factory.generatePublic(X509EncodedKeySpec(public.readBytes())),
                factory.generatePrivate(PKCS8EncodedKeySpec(private.readBytes())),
            )
        }
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("建不了钥匙目录")
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(AdbAuth.KEY_BITS) }.generateKeyPair()
        private.writeBytes(pair.private.encoded)
        public.writeBytes(pair.public.encoded)
        pair
    }

    private val KEY_LOCK = Any()
    private const val COMMENT = "OpenHC-HotspotFix"

    private fun copyAsset(context: Context, onLine: (String) -> Unit): File {
        val out = File(context.filesDir, "hotspot_fix.sh")
        context.assets.open(SCRIPT_ASSET).use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        }
        out.setExecutable(true, false)
        onLine("脚本已就绪：${out.absolutePath}（${out.length()} 字节）")
        return out
    }
}
