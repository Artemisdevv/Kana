package com.artemis.ebookreader.app

import com.artemis.ebookreader.pdf.PdfCapability
import android.app.ActivityOptions
import android.content.ActivityNotFoundException
import android.content.ComponentName
import androidx.compose.foundation.layout.fillMaxSize
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.AnimatedContent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.artemis.ebookreader.feature.settings.UpdateComplete
import com.artemis.ebookreader.ui.Motion
import com.artemis.ebookreader.ui.transitionInput
import androidx.compose.runtime.getValue
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.artemis.ebookreader.R
import com.artemis.ebookreader.data.library.BookFormat
import com.artemis.ebookreader.feature.library.LibraryViewModel
import com.artemis.ebookreader.feature.reader.ReaderActivity
import com.artemis.ebookreader.feature.settings.InstallOutcome
import com.artemis.ebookreader.feature.settings.UpdatePresentation
import com.artemis.ebookreader.pdf.reader.ExternalPdfActivity
import com.artemis.ebookreader.pdf.reader.PdfReaderActivity
import com.artemis.ebookreader.ui.theme.EBookReaderTheme
import com.artemis.ebookreader.ui.theme.appColorScheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

class MainActivity : ComponentActivity() {
    private val app get() = application as EBookReaderApplication
    private val installPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        app.updates.permissionResult(canInstallUpdates(), returnedFromSettings = true)
    }
    private val installPackage = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (!canInstallUpdates()) {
            app.updates.installResult(InstallOutcome.Cancelled)
            app.updates.permissionResult(false, returnedFromSettings = true)
        } else {
            app.updates.installResult(when (result.resultCode) {
                RESULT_OK -> InstallOutcome.Succeeded
                RESULT_CANCELED -> InstallOutcome.Cancelled
                else -> InstallOutcome.Failed
            })
        }
    }
    private val library: LibraryViewModel by viewModels {
        viewModelFactory {
            initializer {
                val app = application as EBookReaderApplication
                LibraryViewModel(app.library, app.libraryLayout)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ArchiveService.OPEN) app.archives.open.value = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == ArchiveService.OPEN) app.archives.open.value = true
        enableEdgeToEdge()
        setContent {
            val appearance by app.appAppearance.appearance.collectAsStateWithLifecycle()
            val activityState by lifecycle.currentStateFlow.collectAsStateWithLifecycle()
            val readerActive by app.readerActive.collectAsStateWithLifecycle()
            val dark = appearance.mode.isDark(isSystemInDarkTheme())
            val colors = appColorScheme(appearance.colorTheme, dark, appearance.amoledBlack)
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            EBookReaderTheme(colorScheme = colors) {
                val ready by app.ready.collectAsStateWithLifecycle()
                if (ready != true) {
                    androidx.compose.material3.Surface(modifier = androidx.compose.ui.Modifier.fillMaxSize()) {
                        androidx.compose.foundation.layout.Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                            androidx.compose.material3.Text(if (ready == null) "Checking library and recovering changes..."
                            else "Library locked for recovery. Free space and restart Kana. If this continues, preserve app data and contact support. Do not clear storage.")
                        }
                    }
                    return@EBookReaderTheme
                }
                val setup by app.archives.onboarding.step.collectAsStateWithLifecycle()
                if (setup != SetupStep.Done) {
                    Onboarding(app, app.folders, setup)
                    return@EBookReaderTheme
                }
                val completion by app.installedReleases.pending.collectAsStateWithLifecycle()
                val tap by app.updateAlerts.tap.collectAsStateWithLifecycle()
                val foreground = activityState == Lifecycle.State.RESUMED && !readerActive
                LaunchedEffect(tap, foreground, completion) {
                    val request = tap ?: return@LaunchedEffect
                    if (foreground && completion == null) {
                        val install = app.updates.openNotification(request.code, request.install)
                        if (app.updateAlerts.tap.compareAndSet(request, null) && install) requestUpdateInstall()
                    }
                }
                val offset = with(LocalDensity.current) { 96.dp.roundToPx() }
                val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
                AnimatedContent(completion, transitionSpec = { Motion.sharedAxis(ltr, offset).using(null) },
                    label = "Installed release") { pending ->
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()
                        .transitionInput(pending == completion)) {
                        if (pending != null) {
                            if (foreground) UpdateComplete(pending, app.installedReleases)
                        } else UpdatePresentation(
                            app.updates, foreground, ::requestUpdateInstall, ::openInstallPermission,
                        ) { onShowUpdate ->
                            ReaderShell(
                                library, app.readerAppearance, app.appAppearance, app.updates, onShowUpdate,
                                onOpenExternalPdf = {
                                    if (PdfCapability.available) startActivity(ExternalPdfActivity.historyIntent(this@MainActivity, it))
                                    else showPdfUnavailable()
                                },
                                onRemoveExternalPdf = app::removeExternalPdfReading,
                                onOpen = ::openLibraryBook,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun showPdfUnavailable() {
        Toast.makeText(this, com.artemis.ebookreader.pdf.R.string.pdf_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun openLibraryBook(bookId: String) {
        lifecycleScope.launch {
            try {
                if (app.library.formatOf(bookId) == BookFormat.Pdf) {
                    if (!PdfCapability.available) return@launch showPdfUnavailable()
                    val (uri, title) = app.library.importedPdf(bookId)
                    startActivity(PdfReaderActivity.libraryIntent(this@MainActivity, bookId, uri, title))
                } else {
                    val legacyTransition = if (Build.VERSION.SDK_INT < 34) {
                        ActivityOptions.makeCustomAnimation(
                            this@MainActivity, R.anim.reader_fade_in, R.anim.reader_hold,
                        ).toBundle()
                    } else null
                    startActivity(ReaderActivity.intent(this@MainActivity, bookId), legacyTransition)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("MainActivity", "Could not open library book", error)
                Toast.makeText(this@MainActivity, R.string.book_missing, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun canInstallUpdates(): Boolean =
        Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

    private fun openInstallPermission() {
        if (Build.VERSION.SDK_INT < 26 || canInstallUpdates()) {
            app.updates.permissionResult(true)
            return
        }
        try {
            installPermission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null)))
        } catch (_: ActivityNotFoundException) {
            app.updates.permissionResult(false, returnedFromSettings = true)
        } catch (_: SecurityException) {
            app.updates.permissionResult(false, returnedFromSettings = true)
        }
    }

    @Suppress("DEPRECATION") // The system installer returns cancellation and failure via EXTRA_RETURN_RESULT.
    private fun requestUpdateInstall() {
        if (!canInstallUpdates()) {
            app.updates.permissionResult(false)
            return
        }
        lifecycleScope.launch {
            val apk = app.updates.prepareInstall() ?: return@launch
            if (lifecycle.currentState != Lifecycle.State.RESUMED) {
                app.updates.installResult(InstallOutcome.Cancelled)
                return@launch
            }
            if (!canInstallUpdates()) {
                app.updates.installResult(InstallOutcome.Cancelled)
                app.updates.permissionResult(false)
                return@launch
            }
            try {
                val contentUri = FileProvider.getUriForFile(this@MainActivity, "$packageName.update-apk", apk)
                val intent = Intent(Intent.ACTION_INSTALL_PACKAGE)
                    .setDataAndType(contentUri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                val systemInstaller = packageManager.queryIntentActivities(
                    intent, PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY,
                ).firstOrNull()?.activityInfo ?: throw ActivityNotFoundException()
                intent.component = ComponentName(systemInstaller.packageName, systemInstaller.name)
                installPackage.launch(intent)
            } catch (_: ActivityNotFoundException) {
                app.updates.installResult(InstallOutcome.Failed)
            } catch (_: SecurityException) {
                app.updates.installResult(InstallOutcome.Failed)
            } catch (_: IllegalArgumentException) {
                app.updates.installResult(InstallOutcome.Failed)
            }
        }
    }
}

