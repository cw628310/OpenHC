package io.github.gcbond.openhc.platform.bluetooth

import android.bluetooth.BluetoothSocket
import android.os.ParcelFileDescriptor
import io.github.gcbond.openhc.platform.log.Log
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * 部分车机（福特 i.MX8 / Android 8.1）的蓝牙栈：对 accept 出来的 RFCOMM socket，
 * 框架 BluetoothOutputStream.write 内部的 ioctl 被 SELinux 拒绝，抛
 * "ioctl failed: EACCES (Permission denied)"；但同一 socket 的 read 正常。
 *
 * 这里绕过框架 OutputStream，反射取到底层 fd 后用 write(2) 直接写。
 * 取不到 fd 或直写失败时，退回原来的 write，行为不比之前差。
 */
internal object BtRaw {

    private const val TAG = "OpenHC-RAW"

    /** 每个 BluetoothSocket 实例一个 fd，绝不能跨连接共用（控制通道和认证子通道是两个 socket）。 */
    private val fdCache = WeakHashMap<BluetoothSocket, FileDescriptor>()

    @Volatile
    private var classDumped = false

    @Volatile
    private var fdTableDumped = false

    @Volatile
    private var firstSuccessLogged = false

    fun write(socket: BluetoothSocket, stream: OutputStream, data: ByteArray) {
        if (!classDumped) {
            classDumped = true
            dumpClass(socket)
        }
        val fd = resolveFd(socket)
        if (fd != null) {
            try {
                // 不能 close：FileOutputStream 包的是 socket 自己的 fd，关掉会把连接一起关掉。
                val out = FileOutputStream(fd)
                out.write(data)
                out.flush()
                if (!firstSuccessLogged) {
                    firstSuccessLogged = true
                    Log.i(TAG, "已改用底层 fd 直写 RFCOMM（len=${data.size}）")
                }
                return
            } catch (t: Throwable) {
                Log.i(TAG, "底层 fd 直写失败，退回框架流：${t.javaClass.simpleName}: ${t.message}")
                synchronized(fdCache) { fdCache.remove(socket) }
            }
        }
        stream.write(data)
        stream.flush()
    }

    private fun resolveFd(socket: BluetoothSocket): FileDescriptor? {
        synchronized(fdCache) {
            fdCache[socket]?.let { return it }
        }
        if (!fdTableDumped) {
            fdTableDumped = true
            dumpFdTable()
        }
        val fd = findFd(socket) ?: run {
            Log.i(TAG, "拿不到 RFCOMM socket 的 fd，继续用框架流")
            return null
        }
        synchronized(fdCache) { fdCache[socket] = fd }
        Log.i(TAG, "RFCOMM fd 已缓存，socket=${System.identityHashCode(socket)}")
        return fd
    }

    /** 只用于日志：这个 socket 对象自带的 fd 数字。 */
    private fun findFd(socket: BluetoothSocket): FileDescriptor? {
        val c: Class<*> = socket.javaClass
        val methodNames = listOf("getFileDescriptor", "getParcelFileDescriptor", "getSocketFileDescriptor", "getSocketFd", "getFd")
        for (name in methodNames) {
            try {
                val m: Method = c.getMethod(name)
                m.isAccessible = true
                asFd(m.invoke(socket))?.let {
                    Log.i(TAG, "RFCOMM fd 来自 $name")
                    return it
                }
            } catch (t: Throwable) {
                // 没有这个方法，继续找。
            }
        }
        var k: Class<*>? = c
        while (k != null && k != Any::class.java) {
            for (f in k.declaredFields) {
                try {
                    f.isAccessible = true
                    asFd(f.get(socket))?.let {
                        Log.i(TAG, "RFCOMM fd 来自字段 ${f.name}")
                        return it
                    }
                } catch (t: Throwable) {
                    // 字段不可读，继续找。
                }
            }
            k = k.superclass
        }
        return scanFdTable()
    }

    private fun asFd(value: Any?): FileDescriptor? = when (value) {
        is FileDescriptor -> value
        is ParcelFileDescriptor -> value.fileDescriptor
        else -> null
    }

    private fun scanFdTable(): FileDescriptor? {
        val dir = File("/proc/self/fd")
        val names = dir.list() ?: return null
        val ttyList = ArrayList<Int>()
        val sockList = ArrayList<Int>()
        for (n in names) {
            val num = n.toIntOrNull() ?: continue
            if (num < 10) continue
            val path = try {
                File(dir, n).canonicalPath
            } catch (t: Throwable) {
                continue
            }
            when {
                path.startsWith("/dev/rfcomm") || path.startsWith("/dev/tty") -> ttyList.add(num)
                path.startsWith("socket:[") -> sockList.add(num)
            }
        }
        Collections.sort(ttyList)
        Collections.sort(sockList)
        Log.i(TAG, "扫描 fd 表：tty=$ttyList sock=$sockList")
        val chosen = ttyList.firstOrNull() ?: sockList.lastOrNull() ?: return null
        return fdOfInt(chosen)
    }

    private fun fdOfInt(num: Int): FileDescriptor? = try {
        val fd = FileDescriptor()
        val f = FileDescriptor::class.java.getDeclaredField("descriptor")
        f.isAccessible = true
        f.setInt(fd, num)
        Log.i(TAG, "RFCOMM fd 取自 fd 表：$num")
        fd
    } catch (t: Throwable) {
        Log.i(TAG, "从 fd 表构造 FileDescriptor 失败：${t.javaClass.simpleName}")
        null
    }

    private fun dumpFdTable() {
        try {
            val dir = File("/proc/self/fd")
            val names = dir.list() ?: return
            val sb = StringBuilder("fd 表")
            for (n in names) {
                val path = try {
                    File(dir, n).canonicalPath
                } catch (t: Throwable) {
                    continue
                }
                sb.append(' ').append(n).append('=').append(path)
            }
            Log.i(TAG, sb.toString())
        } catch (t: Throwable) {
            Log.i(TAG, "打印 fd 表失败：${t.javaClass.simpleName}")
        }
    }

    private fun dumpClass(socket: BluetoothSocket) {
        try {
            val c: Class<*> = socket.javaClass
            val fields = StringBuilder("字段")
            val methods = StringBuilder("方法")
            var k: Class<*>? = c
            while (k != null && k != Any::class.java) {
                for (f in k.declaredFields) fields.append(' ').append(f.name).append(':').append(f.type.simpleName)
                for (m in k.declaredMethods) {
                    methods.append(' ').append(m.name).append('/').append(m.parameterTypes.size).append(':').append(m.returnType.simpleName)
                }
                k = k.superclass
            }
            Log.i(TAG, "socket 类 ${c.name}；$fields；$methods")
        } catch (t: Throwable) {
            Log.i(TAG, "打印 socket 类失败：${t.javaClass.simpleName}")
        }
    }
}
