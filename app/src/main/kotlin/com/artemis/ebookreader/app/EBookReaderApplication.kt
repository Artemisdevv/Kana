package com.artemis.ebookreader.app

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import com.artemis.ebookreader.data.dictionary.OfflineDictionary
import com.artemis.ebookreader.data.library.LibraryDatabase
import com.artemis.ebookreader.data.library.LibraryDatabaseName
import com.artemis.ebookreader.data.library.LibraryRepository
import com.artemis.ebookreader.data.library.PdfLibraryIntegration
import com.artemis.ebookreader.pdf.reader.PdfReaderHost
import com.artemis.ebookreader.pdf.reader.PdfReaderThemeHost
import com.artemis.ebookreader.pdf.reader.PdfReadingPosition
import com.artemis.ebookreader.data.preferences.ApplicationThemeSettings
import com.artemis.ebookreader.data.preferences.DictionarySettings
import com.artemis.ebookreader.data.preferences.LibraryLayoutSettings
import com.artemis.ebookreader.data.preferences.PaginationWorkerSettings
import com.artemis.ebookreader.data.preferences.ReaderAppearanceSettings
import com.artemis.ebookreader.data.preferences.paginationWorkerStore
import com.artemis.ebookreader.data.preferences.UpdateSettings
import com.artemis.ebookreader.data.preferences.readerAppearanceStore
import com.artemis.ebookreader.data.update.AndroidUpdatePackageInfo
import com.artemis.ebookreader.data.update.GithubReleases
import com.artemis.ebookreader.data.update.GithubUpdateHttp
import com.artemis.ebookreader.data.update.UpdateFiles
import com.artemis.ebookreader.feature.reader.ReaderActivity
import com.artemis.ebookreader.feature.settings.UpdateController
import com.artemis.ebookreader.ui.theme.EBookReaderTheme
import com.artemis.ebookreader.ui.theme.appColorScheme
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class EBookReaderApplication : Application(), PdfReaderHost, PdfReaderThemeHost,
    com.artemis.ebookreader.pdf.reader.PdfPreferenceWriteHost {
    override fun editPdfPreferences(action: () -> Unit) = library.mutations.pdfEdit(action)

    // Recovery alone uses the underlying preferences store directly.
    private val settingsStore by lazy { library.mutations.protect(readerAppearanceStore) }
    val folders by lazy { com.artemis.ebookreader.feature.library.FolderSession(this) }
    val archives by lazy { Archives(this) }
    val ready = MutableStateFlow<Boolean?>(null)
    suspend fun awaitLibrary() {
        check(ready.first { it != null } == true)
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val readerAppearance by lazy { ReaderAppearanceSettings(settingsStore, scope) }
    val appAppearance by lazy { ApplicationThemeSettings(settingsStore, scope) }
    val libraryLayout by lazy { LibraryLayoutSettings(settingsStore, scope) }
    val paginationWorkerSettings by lazy { PaginationWorkerSettings(paginationWorkerStore, scope) }
    val offlineDictionary by lazy { OfflineDictionary(this) }
    val dictionarySettings by lazy { DictionarySettings(settingsStore, scope) }
    private val startedReaders = mutableSetOf<ReaderActivity>()
    private val mutableReaderActive = MutableStateFlow(false)
    val readerActive = mutableReaderActive.asStateFlow()
    val installedReleases by lazy { com.artemis.ebookreader.data.update.InstalledReleases(this) }
    val installedNotes by lazy {
        val http = GithubUpdateHttp()
        com.artemis.ebookreader.data.update.InstalledReleaseNotes(
            GithubReleases(http), UpdateFiles(File(filesDir, UpdateFiles.directoryName), AndroidUpdatePackageInfo(this), http),
        )
    }
    val updateAlerts by lazy { UpdateNotifications(this) }
    val updates by lazy {
        val packages = AndroidUpdatePackageInfo(this)
        val http = GithubUpdateHttp()
        val files = UpdateFiles(File(filesDir, UpdateFiles.directoryName), packages, http)
        UpdateController(UpdateSettings(settingsStore), packages, GithubReleases(http), files, scope) { error ->
            Log.w("KanaUpdater", "Release check failed", error)
        }
    }
    private val database by lazy {
        Room.databaseBuilder(this, LibraryDatabase::class.java, LibraryDatabaseName).build()
    }
    val library by lazy { LibraryRepository(this, database.libraryDao(), database = database) }
    val paginationCache by lazy { database.paginationCacheDao() }
    private val pdfLibrary by lazy { PdfLibraryIntegration(this, library, database.libraryDao(), scope) }

    @Composable
    override fun PdfReaderTheme(content: @Composable (dark: Boolean) -> Unit) {
        val appearance by appAppearance.appearance.collectAsStateWithLifecycle()
        val dark = appearance.mode.isDark(isSystemInDarkTheme())
        EBookReaderTheme(appColorScheme(appearance.colorTheme, dark, appearance.amoledBlack)) {
            content(dark)
        }
    }

    override suspend fun pdfReadingSession(bookId: String?, uri: Uri) = if (ready.first { it != null } == true) pdfLibrary.pdfReadingSession(bookId, uri) else null
    override suspend fun isPdfInLibrary(uri: Uri) = ready.first { it != null } == true && pdfLibrary.isPdfInLibrary(uri)
    override suspend fun addPdfToLibrary(uri: Uri, position: PdfReadingPosition, pageCount: Int, openedDigest: String?) =
        run { awaitLibrary(); pdfLibrary.addPdfToLibrary(uri, position, pageCount, openedDigest) }
    override suspend fun pdfShareUri(uri: Uri, title: String) = pdfLibrary.pdfShareUri(uri, title)
    suspend fun relinkExternalPdf(key: String, uri: Uri): String {
        awaitLibrary()
        return pdfLibrary.relink(key, uri).message
    }
    suspend fun removeExternalPdfReading(uri: Uri) = pdfLibrary.removeExternalReading(uri)

    override fun onCreate() {
        super.onCreate()
        // Isolated service processes have a different UID, including API 24-28.
        if (android.os.Process.myUid() != applicationInfo.uid) return
        val process = if (android.os.Build.VERSION.SDK_INT >= 28) Application.getProcessName() else {
            // Android 7 and 8 have no public Application.getProcessName().
            runCatching {
                java.io.FileInputStream("/proc/self/cmdline").use { input ->
                    val buffer = ByteArray(256)
                    String(buffer, 0, input.read(buffer), Charsets.UTF_8).substringBefore('\u0000')
                }
            }.getOrNull()
        }
        if (process != null && process != packageName) return
        readerAppearance

        scope.launch {
            try {
                archives.startup()
                // Finish local initialization before setup can start a restore or import.
                // Keep the potentially expensive audit off the ordinary launch path.
                val settingUp = archives.onboarding.step.value != SetupStep.Done
                if (settingUp) library.recover()
                installedReleases.startup(settingUp)
                folders.recover()
                updateAlerts.observe()
                ready.value = true
                scope.launch { updates.startAutomaticCheck() }
                if (!settingUp) try {
                    library.recover()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e("EBookReader", "Library audit failed", error)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ready.value = false
                Log.e("EBookReader", "Library recovery failed", error)
            }
        }
    }

    fun setReaderStarted(reader: ReaderActivity, started: Boolean) {
        if (started) startedReaders.add(reader) else startedReaders.remove(reader)
        mutableReaderActive.value = startedReaders.isNotEmpty()
    }
}
