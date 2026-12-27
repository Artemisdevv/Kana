package com.artemis.ebookreader.pdf.isolation

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.pdf.PdfiumDocumentOpener
import com.artemis.ebookreader.pdf.debug.PdfMappingCheck
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

private object PdfSymbols {
    init { System.loadLibrary("kana_probe") }
    external fun snapshot(): String
}

// Some Android images preload a platform PDFium before any application work.
// Require identical platform mappings across the operation and reject any
// additional platform modules or pre-existing app engine.
private class BeforeOpen(context: Context) {
    val system = if (Process.is64Bit()) "/system/lib64/libpdfium.so" else "/system/lib/libpdfium.so"
    fun rows() = File("/proc/self/maps").readLines().filter { it.endsWith(" $system") }
    val inherited = rows()
    init {
        check(PdfMappingCheck.loaded(context).all { it == system })
        check(PdfSymbols.snapshot().lineSequence().filter { it.isNotBlank() }.all { it.startsWith("$system|module|") })
    }
}

private fun evidence(context: Context, before: BeforeOpen): Bundle = Bundle().apply {
    putInt("pid", Process.myPid())
    putInt("uid", Process.myUid())
    putInt("caller", Binder.getCallingUid())
    putBoolean("isolated", Process.isIsolated())
    val apk = context.applicationInfo.sourceDir
    val modules = PdfSymbols.snapshot().lines().filter(String::isNotBlank)
    val maps = File("/proc/self/maps").readLines()
    check(maps.isNotEmpty())
    val named = PdfMappingCheck.loaded(context)
    val prefix = "pid=${Process.myPid()} uid=${Process.myUid()} caller=${Binder.getCallingUid()} " +
        "process=${File("/proc/self/cmdline").readText().substringBefore('\u0000')} " +
        "abi=${Build.SUPPORTED_ABIS.first()} page=${Os.sysconf(OsConstants._SC_PAGESIZE)}"
    val platform = modules.filter { it.startsWith("${before.system}|module|") }
    val unchanged = before.inherited == before.rows() &&
        platform.size == (if (before.inherited.isEmpty()) 0 else 1) &&
        named.filter { it.startsWith("/system/") }.all { it == before.system }
    putBoolean("platformUnchanged", unchanged)
    putInt("inheritedRows", before.inherited.size)
    val active = modules - platform.toSet()
    active.forEachIndexed { index, row ->
        val (path, symbol, address, owner) = row.split('|')
        if (symbol == "module") {
            val bundledPath = "$apk!/lib/${Build.SUPPORTED_ABIS.first()}/libpdfium.so"
            putBoolean("engineMapped", path == bundledPath || path == "${context.applicationInfo.nativeLibraryDir}/libpdfium.so")
            return@forEachIndexed
        }
        // x86_64 can map the vsyscall page above Long.MAX_VALUE.
        val pc = address.removePrefix("0x").toULongOrNull(16)
        val segment = maps.singleOrNull { line ->
            val (low, high) = line.substringBefore(' ').split('-')
            pc != null && pc in low.toULong(16) until high.toULong(16)
        }?.trim()?.split(Regex("\\s+"), limit = 6)
        val name = path.substringAfterLast('/')
        val entry = "lib/${Build.SUPPORTED_ABIS.first()}/$name"
        val extracted = "${context.applicationInfo.nativeLibraryDir}/$name"
        val bundled = (path == "$apk!/$entry" && segment?.getOrNull(5) == apk) ||
            (path == extracted && segment?.getOrNull(5) == extracted)
        val ok = bundled && owner == path && segment[1].contains('x')
        putBoolean(symbol, ok && name == if (symbol == "JNI_OnLoad") "libpdfiumandroid.so" else "libpdfium.so")
        putString("module$index", "$name symbol=$symbol owner=${owner.replace(apk, "base.apk")} map=" +
            segment?.drop(1)?.joinToString(" ")?.replace(apk, "base.apk"))
    }
    putString("processInfo", prefix)
    putString("legacy", named.take(8).joinToString().take(800))
    putBoolean("empty", unchanged && active.isEmpty() && named.all { it == before.system })
    putInt("modules", active.size)
}

@Suppress("DEPRECATION") // Diagnostic dump includes both primitive and string values.
private fun Bundle.describe() = keySet().sorted().joinToString { "$it=${get(it)}" }

private const val PROBE = 101
private const val FAIL = 102


// Only in the self-targeting androidTest APK. All ordinary transactions go to
// the real endpoint. No probe codes or failure mechanism in the shipped service.
class ParserProbeService : PdfParsingService() {
    override fun onBind(intent: Intent): IBinder {
        val before = BeforeOpen(this)
        val parser = super.onBind(intent)
        return object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == PROBE) {
                    val result = requireNotNull(reply)
                    result.writeInt(Process.myUid())
                    result.writeInt(checkSelfPermission(android.Manifest.permission.INTERNET))
                    result.writeBundle(runCatching { evidence(this@ParserProbeService, before) }
                        .getOrElse { Bundle().apply { putString("error", it.toString()) } })
                    for (name in listOf("files/parser-sentinel", "cache/parser-unrelated")) {
                        val secret = File(applicationInfo.dataDir, name)
                        check(secret.absolutePath == data.readString())
                        val errno = try {
                            val fd = Os.open(secret.path, OsConstants.O_RDONLY, 0)
                            Os.close(fd)
                            0
                        } catch (failure: ErrnoException) {
                            failure.errno
                        }
                        result.writeInt(errno)
                    }
                    return true
                }
                if (code == FAIL) {
                    check(Process.myUid() != applicationInfo.uid && Binder.getCallingUid() == applicationInfo.uid)
                    kotlin.system.exitProcess(1)
                }
                return parser.transact(code, data, reply, flags)
            }
        }
    }
}

class PdfIsolationTest {
    private val registry = InstrumentationRegistry.getInstrumentation()
    private val context = registry.targetContext

    private class ProbeContext(base: Context) : ContextWrapper(base) {
        lateinit var endpoint: IBinder
        lateinit var bridge: ServiceConnection
        override fun getApplicationContext() = this

        override fun bindIsolatedService(
            service: Intent, flags: Int, instanceName: String, executor: Executor, conn: ServiceConnection,
        ) = bindService(service, conn, flags)

        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            bridge = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    endpoint = binder
                    conn.onServiceConnected(name, binder)
                }
                override fun onServiceDisconnected(name: ComponentName) = conn.onServiceDisconnected(name)
            }
            return baseContext.bindService(Intent(baseContext, ParserProbeService::class.java), bridge, flags)
        }

        override fun unbindService(conn: ServiceConnection) = baseContext.unbindService(bridge)
    }

    @Test fun rejectsHostilePageHeightBeforeAllocation() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 29)
        val file = File.createTempFile("geometry", ".pdf", context.cacheDir)
        registry.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
        val host = object : ContextWrapper(context) {
            override fun getApplicationContext() = this

            override fun bindIsolatedService(
                service: Intent, flags: Int, instanceName: String, executor: Executor, conn: ServiceConnection,
            ): Boolean {
                val endpoint = object : Binder() {
                    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                        check(data.readInt() == Wire.VERSION)
                        data.readStrongBinder()
                        val sequence = data.readLong()
                        repeat(6) { data.readInt() }
                        data.readString()
                        val pipe = requireNotNull(data.readFileDescriptor())
                        java.io.DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(pipe)).use { out ->
                            out.writeInt(Wire.VERSION)
                            out.writeInt(code)
                            out.writeLong(sequence)
                            out.writeInt(Wire.OK)
                            when (code) {
                                Wire.OPEN -> { out.writeInt(Process.myUid() + 1); out.writeInt(2) }
                                Wire.SIZE -> { out.writeFloat(612f); out.writeFloat(792f) }
                                Wire.PAGE -> {
                                    out.writeInt(306)
                                    out.writeInt(32768)
                                    out.writeInt(306 * 32768 * 4)
                                    out.writeInt(0)
                                }
                                else -> error("Unexpected operation")
                            }
                            out.writeInt(Wire.END)
                        }
                        return true
                    }
                }
                conn.onServiceConnected(requireNotNull(service.component), endpoint)
                return true
            }

            override fun unbindService(conn: ServiceConnection) = Unit
        }
        try {
            PdfiumDocumentOpener().open(host, Uri.fromFile(file)).use { doc ->
                val error = assertThrows(ParserLost::class.java) { doc.renderPage(0, 306) }
                assertTrue(error.cause is IllegalArgumentException)
                assertThrows(ParserLost::class.java) { doc.pageSizes() }
            }
        } finally { file.delete() }
    }

    @Test fun legacyTimeoutQuarantinesServiceUntilDeath() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT in 26..28)
        val unbound = CountDownLatch(1)
        val host = object : ContextWrapper(context) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                val endpoint = object : Binder() {
                    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                        Thread.sleep(400)
                        return true
                    }
                }
                conn.onServiceConnected(requireNotNull(service.component), endpoint)
                return true
            }

            override fun unbindService(conn: ServiceConnection) { unbound.countDown() }
        }
        val stalled = PdfParserConnection(host, CancellationSignal())
        val others = List(3) { PdfParserConnection(context, CancellationSignal()) }
        val next = PdfParserConnection(context, CancellationSignal())
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            stalled.connect()
            assertThrows(ParserLost::class.java) { stalled.deadline(100) { stalled.send(Wire.OPEN) {} } }
            assertTrue(unbound.await(2, TimeUnit.SECONDS))
            others.forEach { it.connect() }
            val blocked = pool.submit { next.connect() }
            Thread.sleep(350)
            assertFalse(blocked.isDone)
            stalled.binderDied()
            blocked.get(5, TimeUnit.SECONDS)
            assertFalse(next.stopped)
        } finally {
            stalled.binderDied()
            others.forEach { it.close() }
            next.close()
            pool.shutdownNow()
        }
    }

    @Test fun blockedSubmissionInvalidatesAndUnbindsWithoutClose() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 29)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val lost = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                calls.incrementAndGet()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return true
            }
        }
        val host = object : ContextWrapper(context) {
            override fun bindIsolatedService(
                service: Intent, flags: Int, instanceName: String, executor: Executor, conn: ServiceConnection,
            ): Boolean {
                conn.onServiceConnected(requireNotNull(service.component), binder)
                return true
            }

            override fun unbindService(conn: ServiceConnection) {
                disconnected.countDown()
            }
        }
        val connection = PdfParserConnection(host, CancellationSignal())
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            connection.lifetime.watch { lost.countDown() }
            val result = worker.submit {
                connection.connect()
                assertThrows(ParserLost::class.java) {
                    connection.deadline(500) { connection.send(Wire.OPEN) {} }
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(disconnected.await(2, TimeUnit.SECONDS))
            assertTrue(lost.await(2, TimeUnit.SECONDS))
            assertTrue(connection.stopped)
            assertFalse(result.isDone)
            assertEquals(1, calls.get())
            release.countDown()
            result.get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            connection.close()
            worker.shutdownNow()
        }
    }

    @Test fun isolatedCapabilitiesDeathAndReopen() {
        val file = File.createTempFile("probe", ".pdf", context.cacheDir)
        val secrets = listOf(File(context.filesDir, "parser-sentinel"), File(context.cacheDir, "parser-unrelated"))
        val owned = mutableListOf(file)
        try {
            for (secret in secrets) {
                check(secret.createNewFile())
                owned.add(secret)
                secret.writeText("private")
                check(secret.readText() == "private")
            }
            registry.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
            val writable = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
            assertThrows(IllegalArgumentException::class.java) {
                RemotePdfSession.open(context, writable, CancellationSignal())
            }
            android.util.Log.i("KanaIsolation", "sentinelsReadable=true writableRejected=true")
            val before = BeforeOpen(context)
            val probe = ProbeContext(context)
            val uri = Uri.fromFile(file)
            val opener = PdfiumDocumentOpener()
            val lastPage = 1
            opener.open(probe, uri).use { doc ->
                val session = doc as RemotePdfSession
                session.renderPage(lastPage, 306).recycle()
                assertNotEquals(Process.myUid(), session.parserUid)
                val died = CountDownLatch(1)
                session.watch { died.countDown() }
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    secrets.forEach { data.writeString(it.absolutePath) }
                    assertTrue(probe.endpoint.transact(PROBE, data, reply, 0))
                    val uid = reply.readInt()
                    val permission = reply.readInt()
                    val parser = requireNotNull(reply.readBundle())
                    val files = reply.readInt()
                    val cache = reply.readInt()
                    val client = evidence(context, before)
                    android.util.Log.i("KanaIsolation", "parser ${parser.describe()}")
                    android.util.Log.i("KanaIsolation", "client ${client.describe()}")
                    // Android's isolated mount namespace can hide the entire data subtree.
                    // Confirm these same paths still exist and are readable from the owner.
                    check(secrets.all { it.readText() == "private" })
                    val denied = setOf(OsConstants.EACCES, OsConstants.EPERM, OsConstants.ENOENT)
                    android.util.Log.i("KanaIsolation", "filesErrno=$files cacheErrno=$cache internet=$permission")
                    val checks = mapOf(
                        "uid" to (session.parserUid == uid && uid != Process.myUid()),
                        "pid" to (parser.getInt("pid") > 0 && parser.getInt("pid") != Process.myPid()),
                        "caller" to (parser.getInt("caller") == Process.myUid()),
                        "isolated" to (parser.getBoolean("isolated") && parser.getInt("uid") == uid),
                        "internetDenied" to (permission == PackageManager.PERMISSION_DENIED),
                        "filesDenied" to (files in denied),
                        "cacheDenied" to (cache in denied),
                        "engineMapped" to parser.getBoolean("engineMapped"),
                        "open" to parser.getBoolean("FPDF_LoadCustomDocument"),
                        "render" to parser.getBoolean("FPDF_RenderPageBitmap"),
                        "matrix" to parser.getBoolean("FPDF_RenderPageBitmapWithMatrix"),
                        "bridge" to parser.getBoolean("JNI_OnLoad"),
                        "noNewSystem" to (parser.getBoolean("platformUnchanged") && parser.getInt("modules") == 5),
                        "clientClean" to client.getBoolean("empty"),
                    )
                    android.util.Log.i("KanaIsolation", checks.toString())
                    assertTrue("$checks parser=${parser.describe()} client=${client.describe()}", checks.values.all { it })
                    probe.endpoint.transact(FAIL, data, null, IBinder.FLAG_ONEWAY)
                    assertTrue(died.await(10, TimeUnit.SECONDS))
                    assertThrows(ParserLost::class.java) { session.pageSizes() }
                    android.util.Log.i("KanaIsolation", "deathObserved=true staleRejected=true")
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }
            opener.open(context, uri).use { reopened ->
                assertNotEquals(Process.myUid(), (reopened as RemotePdfSession).parserUid)
                reopened.renderPage(lastPage, 306).recycle()
                opener.inspect(context, file) { assertEquals(512, maxOf(it.width, it.height)) }
                assertEquals(2, reopened.pageSizes().size)
                val client = evidence(context, before)
                android.util.Log.i("KanaIsolation", "reopened=true uid=${reopened.parserUid} page=2 concurrentInspect=true client=${client.describe()}")
                assertTrue(client.describe(), client.getBoolean("empty"))
            }
        } finally {
            owned.forEach { it.delete() }
        }
    }
}
