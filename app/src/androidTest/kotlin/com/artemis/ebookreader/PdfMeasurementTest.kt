package com.artemis.ebookreader

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock.elapsedRealtimeNanos
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.artemis.ebookreader.pdf.PdfiumDocumentOpener
import java.io.File
import android.graphics.pdf.PdfDocument
import android.graphics.Paint
import org.junit.Test

/** Same test APK and engine API on both builds. Timings end at bitmap availability, before UI presentation. */
class PdfMeasurementTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        runner.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun processes(): Map<Int, String> {
        val app = context.packageName
        return shell("ps -A -o PID,UID,ARGS").lineSequence().mapNotNull {
            val fields = it.trim().split(Regex("\\s+"), limit = 3)
            val name = fields.getOrNull(2)?.substringBefore(' ') ?: return@mapNotNull null
            if (name != app && !name.startsWith("$app:pdf_parser") && name != "${app}_zygote") return@mapNotNull null
            fields.first().toInt() to fields[1]
        }.toMap().also { check(Process.myPid() in it) }
    }

    internal fun memory(stage: String, readers: Int) {
        val isolated = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SERVICES)
            .services.orEmpty().any { it.name.endsWith(".PdfParsingService") }
        val before = processes()
        val pss = before.mapValues { (pid, _) ->
            val report = shell("dumpsys meminfo $pid")
            val details = report.lineSequence().map { it.trim() }
                .filter { it.startsWith("Java Heap:") || it.startsWith("Native Heap:") || it.startsWith("Graphics:") ||
                    it.startsWith("Code:") || it.startsWith("Private Other:") || it.startsWith("Stack:") }
                .joinToString(" ") { it.replace(Regex("\\s+"), " ") }
            Log.i("KanaMeasure", "memory=$stage pid=$pid $details")
            requireNotNull(Regex("TOTAL(?: PSS)?:\\s+(\\d+)").find(report)) { "PSS unavailable for $pid" }
                .groupValues[1].toLong()
        }
        Log.i("KanaMeasure", "isolated=$isolated stage=$stage uids=$before pssKiB=$pss totalKiB=${pss.values.sum()}")
        Log.i("KanaMeasure", "fd stage=$stage count=${File("/proc/self/fd").list()?.size}")
        check(before == processes()) { "Process set changed during sample" }
        val zygote = shell("ps -A -o PID,PPID,UID,ARGS").lines().filter { it.contains(context.packageName) }
        Log.i("KanaMeasure", "processes $stage $zygote")
        check(before.size == 1 + (if (isolated) readers else 0) + zygote.count { it.trim().endsWith("${context.packageName}_zygote") }) { "Unexpected process count $before" }
    }

    @Test fun matchedRenderAndResidency() {
        check(context.packageName == "com.artemis.ebookreader.debug")
        val file = File.createTempFile("measurement", ".pdf", context.cacheDir)
        try {
            runner.context.assets.open("text.pdf").use { input -> file.outputStream().use(input::copyTo) }
            val opener = PdfiumDocumentOpener()
            val uri = Uri.fromFile(file)
            memory("idle", 0)
            repeat(6) { run ->
                val start = elapsedRealtimeNanos()
                opener.open(context, uri).use { doc ->
                    val opened = elapsedRealtimeNanos()
                    check(doc.pageSizes().size == 2)
                    val geometry = elapsedRealtimeNanos()
                    val first = doc.renderPage(0, 1080)
                    val rendered = elapsedRealtimeNanos()
                    val next = doc.renderPage(1, 1080)
                    val second = elapsedRealtimeNanos()
                    val tile = doc.renderPageTile(1, 2160, 0, 0, 512, 512)
                    val end = elapsedRealtimeNanos()
                    Log.i("KanaMeasure", "run=$run pid=${Process.myPid()} openNs=${opened-start} " +
                        "geometryNs=${geometry-opened} firstNs=${rendered-start} nextNs=${second-rendered} tileNs=${end-second}")
                    check(first.width == 1080 && next.width == 1080 && tile.width == 512)
                    if (run == 5) {
                        memory("render", 1)
                        opener.open(context, uri).use { other ->
                            val page = other.renderPage(0, 1080)
                            memory("overlap", 2)
                            page.recycle()
                        }
                    }
                    tile.recycle()
                    next.recycle()
                    first.recycle()
                }
            }
            val deadline = elapsedRealtimeNanos() + 10_000_000_000L
            while (processes().values.any { it != Process.myUid().toString() } && elapsedRealtimeNanos() < deadline) Thread.sleep(100)
            memory("closed", 0)
        } finally {
            file.delete()
        }
    }

    @Test fun documentsAndCleanup() {
        val dir = File(context.cacheDir, "pdf-${java.util.UUID.randomUUID()}")
        check(dir.mkdir())
        try {
            val long = File(dir, "long.pdf")
            val doc = PdfDocument()
            try {
                val paint = Paint().apply { textSize = 12f }
                repeat(1001) { page ->
                    val current = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, page + 1).create())
                    repeat(42) { line ->
                        current.canvas.drawText("Kana PDF reader  ${page+1}  Line $line — Geometry, rendering and search across pages.",
                            20f, 36f + line * 17f, paint)
                    }
                    doc.finishPage(current)
                }
                long.outputStream().use(doc::writeTo)
            } finally { doc.close() }
            val scan = File(dir, "scan.pdf")
            runner.context.assets.open("scan-like-image.pdf").use { input -> scan.outputStream().use(input::copyTo) }
            val opener = PdfiumDocumentOpener()
            repeat(20) { run ->
                val file = if (run % 2 == 0) long else scan
                val start = elapsedRealtimeNanos()
                opener.open(context, Uri.fromFile(file)).use { doc ->
                    val t1 = elapsedRealtimeNanos()
                    val pages = doc.pageSizes()
                    val t2 = elapsedRealtimeNanos()
                    check(pages.size == if (file == long) 1001 else 1)
                    val bitmap = doc.renderPage(0, 1080)
                    val t3 = elapsedRealtimeNanos()
                    val tile = doc.renderPageTile(0, 2160, 0, 0, 512, 512)
                    val t4 = elapsedRealtimeNanos()
                    Log.i("KanaMeasure", "fixture=${file.name} run=$run openNs=${t1-start} geoNs=${t2-t1} renderNs=${t3-t2} tileNs=${t4-t3}")
                    tile.recycle()
                    bitmap.recycle()
                    if (run == 0 || run == 19) memory("active$run", 1)
                }
                if (run in listOf(1, 9, 19)) {
                    Thread.sleep(350)
                    memory("closed$run", 0)
                }
            }
        } finally { dir.deleteRecursively() }
    }
}
