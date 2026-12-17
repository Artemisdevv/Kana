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
    // Binder identities are capabilities. A delayed abort from a previous
    // binding can never kill the next API 24-28 request.
    private val endpoint = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != ABORT && code != EXTRACT) return super.onTransact(code, data, reply, flags)
            val token = data.readStrongBinder() ?: return false
            if (code == ABORT) {
                abort(token)
                return true
            }
            val input = data.readFileDescriptor() ?: return false
            var pipe: ParcelFileDescriptor? = null
            var handedOff = false
            try {
                val target = data.readFileDescriptor() ?: return false
                pipe = target
                synchronized(gate) {
                    if (owner != null) return false
                    val death = IBinder.DeathRecipient { abort(token) }
                    token.linkToDeath(death, 0)
                    owner = token
                    try {
                        thread(name = "MOBI extraction") { extract(token, death, input, target) }
                        handedOff = true
                    } finally {
                        if (!handedOff) {
                            owner = null
                            runCatching { token.unlinkToDeath(death, 0) }
                        }
                    }
                }
                return true
            } finally {
                if (!handedOff) try { input.close() } finally { pipe?.close() }
            }
        }
    }

    private fun extract(token: IBinder, death: IBinder.DeathRecipient, input: ParcelFileDescriptor, pipe: ParcelFileDescriptor) {
        var stream: DataOutputStream? = null
        try {
            val output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(pipe).buffered())
            stream = output
            output.writeInt(Process.myUid())
            output.flush()
            val result = MobiNative.extract(input.fd, MobiSink(output))
            output.writeUTF("")
            output.writeInt(result)
            val peak = runCatching {
                java.io.File("/proc/self/status").useLines { lines ->
                    lines.first { it.startsWith("VmHWM:") }.filter(Char::isDigit).toInt()
                }
            }.getOrDefault(0)
            output.writeInt(peak)
            output.flush()
        } catch (_: IOException) {
            // Cancellation closes the reader, including during JNI callbacks.
        } finally {
            runCatching { input.close() }
            synchronized(gate) {
                runCatching { token.unlinkToDeath(death, 0) }
                runCatching { stream?.close() }
                runCatching { pipe.close() }
                if (owner === token) owner = null
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = endpoint

    private companion object {
        // libmobi allocation counters are process-global, even across Service instances.
        val gate = Any()
        var owner: IBinder? = null
        fun abort(token: IBinder) = synchronized(gate) {
            if (owner === token) Process.killProcess(Process.myPid())
        }
    }
}
