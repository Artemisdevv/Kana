package com.artemis.ebookreader.formats

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal const val EXTRACT = IBinder.FIRST_CALL_TRANSACTION
internal const val ABORT = EXTRACT + 1

internal object MobiNative {
    init { System.loadLibrary("kana_mobi") }

    external fun extract(fd: Int, sink: MobiSink): Int
}

// No large Binder payloads and no paths or native handles cross the process boundary.
internal class MobiSink(private val output: DataOutputStream) {
    fun metadata(key: String, value: ByteArray) = part(key, -1, value)

    fun part(kind: String, uid: Int, bytes: ByteArray) {
        output.writeUTF(kind)
        output.writeInt(uid)
        output.writeInt(bytes.size)
        output.write(bytes)
    }
}

class MobiExtractionService : Service() {
    private val running = AtomicBoolean()

    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            when (code) {
                ABORT -> {
                    if (running.get()) Process.killProcess(Process.myPid())
                }
                EXTRACT -> {
                    val input = data.readFileDescriptor() ?: return false
                    val pipe = data.readFileDescriptor() ?: run { input.close(); return false }
                    if (!running.compareAndSet(false, true)) {
                        input.close()
                        pipe.close()
                        return false
                    }
                    thread(name = "MOBI extraction") {
                        try {
                            input.use { file ->
                                DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(pipe).buffered()).use { output ->
                                    output.writeInt(Process.myUid())
                                    output.flush()
                                    val result = MobiNative.extract(file.fd, MobiSink(output))
                                    output.writeUTF("")
                                    output.writeInt(result)
                                    val peak = runCatching {
                                        java.io.File("/proc/self/status").useLines { lines ->
                                            lines.first { it.startsWith("VmHWM:") }.filter(Char::isDigit).toInt()
                                        }
                                    }.getOrDefault(0)
                                    output.writeInt(peak)
                                    running.set(false)
                                }
                            }
                        } catch (_: IOException) {
                            // Cancellation closes the reader, including while JNI is emitting a part.
                        } finally {
                            running.set(false)
                            pipe.close()
                        }
                    }
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = endpoint

    override fun onUnbind(intent: Intent): Boolean {
        if (running.get()) Process.killProcess(Process.myPid())
        return false
    }
}
