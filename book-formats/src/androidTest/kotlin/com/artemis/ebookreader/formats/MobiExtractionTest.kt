package com.artemis.ebookreader.formats

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class MobiExtractionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val testAssets = InstrumentationRegistry.getInstrumentation().context.assets
    private val context = instrumentation.targetContext

    private fun <T> fixture(name: String, block: (File) -> T): T {
        assumeTrue("Stage tools/mobi-fixtures samples first", name in testAssets.list("").orEmpty())
        val file = File.createTempFile("mobi", ".part", context.cacheDir)
        try {
            testAssets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
            return block(file)
        } finally {
            file.delete()
        }
    }

    @Test fun nativeMatrix() {
        val expected = mapOf(
            "frankenstein.mobi" to 0, "peter.mobi" to 0, "sample-textread.mobi" to 0,
            "sample-cp1252.mobi" to 0, "sample-ncx.mobi" to 1,
            "sample-unicode-huffdic.mobi" to 1, "sample-unicode-uncompressed.mobi" to 1,
            "alice.azw3" to 2,
        )
        val errors = mutableListOf<String>()
        for ((name, variant) in expected) fixture(name) { file ->
            val start = System.nanoTime()
            val book = try { extractMobi(context, file) {} } catch (e: ConversionFailure) {
                errors += "$name ${e.problem} ${e.cause}"
                return@fixture
            }
            val millis = (System.nanoTime() - start) / 1000000
            val counts = book.parts.groupingBy { it.kind }.eachCount()
            val html = book.parts.filter { it.kind == "html" }
            val title = book.metadata["title"]?.firstOrNull()
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putString("stream", "\n$name ${book.variant} ${millis}ms HWM=${book.peakKiB}KiB $counts htmlBytes=${html.sumOf { it.bytes.size }} uid=${book.isolatedUid} title=$title\n")
            })
            assertNotEquals(Process.myUid(), book.isolatedUid)
            if (variant != book.variant || html.isEmpty()) errors += name
            if (name == "peter.mobi") assertTrue((counts["jpg"] ?: 0) >= 20)
            if (name == "frankenstein.mobi") assertTrue(title.orEmpty().contains("Frankenstein"))
        }
        assertTrue(errors.joinToString(), errors.isEmpty())
    }

    @Test fun protectedAndInvalid() {
        fixture("sample-drm-v1.mobi") { file ->
            assertEquals(ConversionProblem.Protected,
                assertThrows(ConversionFailure::class.java) { extractMobi(context, file) {} }.problem)
            file.writeBytes(ByteArray(512).also { "BOOKMOBI".toByteArray().copyInto(it, 60) })
            assertEquals(ConversionProblem.Invalid,
                assertThrows(ConversionFailure::class.java) { extractMobi(context, file) {} }.problem)
        }
    }

    @Test fun parserProcessDeathDuringOutputIsRecoverable() {
        // Deliberately hold the pipe full, terminate the isolated worker, then rebind.
        val file = File.createTempFile("death", ".mobi", context.cacheDir)
        try {
            file.writeBytes(NativeFixtures.legacy(16000))
            val connected = CountDownLatch(1)
            val died = CountDownLatch(1)
            lateinit var remote: IBinder
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    remote = binder
                    binder.linkToDeath({ died.countDown() }, 0)
                    connected.countDown()
                }
                override fun onServiceDisconnected(name: ComponentName) = Unit
            }
            assertTrue(context.bindService(Intent(context, MobiExtractionService::class.java), connection, Context.BIND_AUTO_CREATE))
            try {
                assertTrue(connected.await(10, TimeUnit.SECONDS))
                val (read, write) = ParcelFileDescriptor.createPipe()
                read.use {
                    write.use {
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
                            val parcel = Parcel.obtain()
                            try {
                                val token = android.os.Binder()
                                parcel.writeStrongBinder(token)
                                parcel.writeFileDescriptor(input.fileDescriptor)
                                parcel.writeFileDescriptor(write.fileDescriptor)
                                remote.transact(EXTRACT, parcel, null, IBinder.FLAG_ONEWAY)
                                fun abort(request: IBinder) {
                                    val message = Parcel.obtain()
                                    try {
                                        message.writeStrongBinder(request)
                                        assertTrue(remote.transact(ABORT, message, null, IBinder.FLAG_ONEWAY))
                                    } finally { message.recycle() }
                                }
                                abort(android.os.Binder())
                                assertFalse(died.await(300, TimeUnit.MILLISECONDS))
                                assertTrue(remote.isBinderAlive)
                                abort(token)
                                assertTrue(died.await(10, TimeUnit.SECONDS))
                            } finally { parcel.recycle() }
                        }
                    }
                }
            } finally { context.unbindService(connection) }
            assertEquals(0, extractMobi(context, file) {}.variant)
        } finally {
            file.delete()
        }
    }
}
