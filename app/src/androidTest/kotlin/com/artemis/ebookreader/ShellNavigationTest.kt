package com.artemis.ebookreader

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.artemis.ebookreader.app.EBookReaderApplication
import com.artemis.ebookreader.app.MainActivity
import com.artemis.ebookreader.feature.settings.UpdateStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellNavigationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val appName get() = instrumentation.targetContext.getString(R.string.app_name)
    private val epubPreferences get() = instrumentation.targetContext.getString(R.string.settings_epub_preferences)
    private var automaticChecksBeforeTest: Boolean? = null

    @Before
    fun disableAutomaticUpdaterPromptsDuringNavigationTests() {
        val app = instrumentation.targetContext.applicationContext as EBookReaderApplication
        val updates = app.updates
        runBlocking {
            withTimeout(15_000) { app.awaitLibrary() }
            automaticChecksBeforeTest = updates.automatic.first()
            instrumentation.runOnMainSync { updates.setAutomatic(false) }
            withTimeout(10_000) { updates.automatic.first { !it } }
            withTimeout(20_000) { updates.awaitAutomaticCheckSettled() }
        }
    }

    @After
    fun restoreAutomaticUpdaterPreference() {
        val previous = automaticChecksBeforeTest ?: return
        val updates = (instrumentation.targetContext.applicationContext as EBookReaderApplication).updates
        runBlocking {
            instrumentation.runOnMainSync { updates.setAutomatic(previous) }
            withTimeout(10_000) { updates.automatic.first { it == previous } }
        }
    }

    @Test
    fun folderScanFromLibraryAndSettings() {
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        fun click(label: String) {
            assertTrue(awaitNode(label) { it.isClickable && it.hasLabel(label) }
                .performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            clickTab("Library")
            click("Add books")
            awaitNode { it.hasLabel("Add books") }
            awaitNode { it.hasLabel("Import files") }
            awaitNode { it.hasLabel("Select one or more book files") }
            awaitNode { it.hasLabel("Discover books in a folder and its subfolders") }
            automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
            click("Add books")
            click("Scan folder")
            awaitNode { it.hasLabel("Choose folder") }
            instrumentation.runOnMainSync { activity.recreate() }
            automation.waitForIdle(500, 5000)
            awaitNode { it.hasLabel("Choose folder") }
            click("Go back")
            clickTab("Settings")
            clickSettingsRow("Scan for books", "Data & storage", "Preferences")
            awaitNode { it.hasLabel("Choose folder") }
            click("Go back")
            awaitNode { it.hasLabel("Backup & restore") }
        } finally {
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().forEach { it.finish() }
            }
        }
    }

    @Test
    fun rapidPrimaryNavigationReturnsToSettingsLandingPage() {
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        try {
            clickTab("Settings")
            val preferences = awaitNode { it.isClickable && it.hasLabel(epubPreferences) }
            assertTrue(preferences.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            openEbookCategory("Typography")
            val fontFamily = awaitNode { it.isClickable && it.hasLabel("Font family") }
            assertTrue(fontFamily.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            awaitNode { it.text?.toString() == "The quick brown fox jumps over the lazy dog." }
            awaitNode { it.text?.toString() == "Publisher default" }
            automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
            awaitNode { it.text?.toString() == "Font size" }

            val tabs = listOf("Home", "Library", "History", "Settings").map { label ->
                val tab = awaitNode("tab $label") { (it.isClickable || it.isSelected) && it.hasLabel(label) }
                Rect().also(tab::getBoundsInScreen)
            }
            tabs.forEach(::tap)
            awaitNode { it.isSelected && it.hasLabel("Settings") }
            awaitNode { it.text?.toString() == appName }
            automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
            awaitNode("History selected after Back") { it.isSelected && it.hasLabel("History") }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test
    fun recreationRetainsSettingsAndBackReturnsToHistory() {
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        clickTab("History")
        awaitNode { it.isSelected && it.hasLabel("History") }
        clickTab("Settings")
        awaitNode { it.isSelected && it.hasLabel("Settings") }
        awaitNode { it.text?.toString() == appName }
        val readingPreferences = awaitNode { it.isClickable && it.hasLabel(epubPreferences) }
        assertNull(automation.rootInActiveWindow?.find { it.text?.toString() == "Fullscreen Reading" })
        assertTrue(readingPreferences.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        automation.waitForIdle(350, 5000)
        awaitNode { it.text?.toString() == "Typography" }
        openEbookCategory("Appearance")
        awaitNode { it.text?.toString() == "Reader Theme" }
        awaitNode { it.text?.toString() == "Fullscreen Reading" }
        assertNull(automation.rootInActiveWindow?.find { it.isClickable && it.hasLabel("Text") })

        instrumentation.runOnMainSync { activity.recreate() }
        awaitNode { it.isSelected && it.hasLabel("Settings") }
        awaitNode { it.text?.toString() == "Reader Theme" }

        automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
        awaitNode { it.text?.toString() == "Spacing & layout" }
        openEbookCategory("Spacing & layout")
        awaitNode { it.text?.toString() == "Reading mode" }
        clickSettingsBack()
        openEbookCategory("Reading behavior")
        awaitNode { it.text?.toString() == "Keep screen awake" }
        awaitNode { it.text?.toString() == "Show page numbers" }
        awaitNode { it.text?.toString() == "Show battery indicator" }
        clickSettingsBack()
        awaitNode { it.text?.toString() == "Typography" }
        clickSettingsBack()
        awaitNode { it.isClickable && it.hasLabel(epubPreferences) }
        val libraryPreferences = awaitNode { it.isClickable && it.hasLabel("Library preferences") }
        assertTrue(libraryPreferences.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val sortHeading = instrumentation.targetContext.getString(R.string.settings_library_sort)
        awaitNode { it.text?.toString() == sortHeading }
        automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
        awaitNode { it.text?.toString() == appName }
        automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
        awaitNode { it.isSelected && it.hasLabel("History") }
    }

    @Test
    fun updatesAndAboutAreSubpagesAndLicensesReturnToAbout() {
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        try {
            clickTab("Settings")
            awaitNode { it.text?.toString() == "Preferences" }
            val landing = automation.rootInActiveWindow
            for (label in listOf("Check for updates", "Automatic update checks", "GitHub", "Report an issue", "Open-source licenses")) {
                assertNull(landing?.find { it.text?.toString() == label })
            }

            clickSettingsRow("Updates", "Preferences", "Data & storage", "General")
            awaitNode { it.text?.toString() == "Installed version" }
            val expectedStatus = expectedStatusLabel(
                (instrumentation.targetContext.applicationContext as EBookReaderApplication).updates.status.value,
            )
            awaitNode {
                it.isClickable && it.hasLabel(expectedStatus)
            }
            awaitNode { it.isCheckable && it.hasLabel("Automatically check for updates") }
            clickSettingsBack()

            clickSettingsRow(instrumentation.targetContext.getString(R.string.settings_about), "Preferences", "Data & storage", "General")
            awaitNode { it.text?.toString() == instrumentation.targetContext.getString(R.string.settings_about_description) }
            val versionLabel = instrumentation.targetContext.getString(R.string.settings_brand_version, BuildConfig.VERSION_NAME)
            awaitNode { it.text?.toString() == versionLabel }
            clickSettingsRow("Open-source licenses", "Application information", "Links")
            awaitNode { it.text?.toString() == "Core libraries" }
            automation.executeShellCommand("input keyevent KEYCODE_BACK").close()
            awaitNode { it.text?.toString() == versionLabel }
            clickSettingsRow("Open-source licenses", "Application information", "Links")
            awaitNode { it.text?.toString() == "Core libraries" }
            clickSettingsBack()
            awaitNode { it.isClickable && it.hasLabel("Open-source licenses") }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun openEbookCategory(label: String) {
        awaitNode { it.text?.toString() == "Typography" }
        automation.waitForIdle(350, 5000)
        if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
        val row = awaitNode(label) { it.isVisibleToUser && it.isClickable && it.hasLabel(label) }
        tap(Rect().also(row::getBoundsInScreen))
        automation.waitForIdle(350, 5000)
    }

    private fun clickSettingsBack() {
        automation.waitForIdle(350, 5000)
        if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
        val back = instrumentation.targetContext.getString(R.string.navigate_back)
        val button = awaitNode { it.isClickable && it.hasLabel(back) }
        assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        automation.waitForIdle(350, 5000)
        if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
    }

    private fun expectedStatusLabel(status: UpdateStatus): String = when (status) {
        UpdateStatus.Idle -> instrumentation.targetContext.getString(R.string.update_status_idle)
        UpdateStatus.Checking -> instrumentation.targetContext.getString(R.string.update_checking)
        UpdateStatus.Current -> "$appName is up to date"
        is UpdateStatus.Available -> instrumentation.targetContext.getString(R.string.update_available)
        is UpdateStatus.Downloading -> instrumentation.targetContext.getString(R.string.update_downloading)
        is UpdateStatus.Ready -> instrumentation.targetContext.getString(R.string.update_status_ready)
        is UpdateStatus.PreparingInstall -> instrumentation.targetContext.getString(R.string.update_verifying)
        is UpdateStatus.Installing -> instrumentation.targetContext.getString(R.string.update_installing)
        is UpdateStatus.Failed -> instrumentation.targetContext.getString(R.string.update_failed)
    }

    private fun clickSettingsRow(label: String, vararg groups: String) {
        val deadline = SystemClock.uptimeMillis() + 6000
        while (SystemClock.uptimeMillis() < deadline) {
            if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
            val root = automation.rootInActiveWindow
            val row = root?.find { it.isVisibleToUser && it.isClickable && it.hasLabel(label) }
            if (row != null && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                automation.waitForIdle(350, 5000)
                if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
                return
            }
            val scroll = root?.find { node -> node.isScrollable && groups.any { node.hasLabel(it) } }
                ?: root?.find { it.isVisibleToUser && it.isScrollable }
            scroll?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            SystemClock.sleep(350)
        }
        throw AssertionError("Settings row $label was not reachable")
    }

    private fun clickTab(label: String) {
        val tab = awaitNode { it.isClickable && it.hasLabel(label) }
        val bounds = Rect().also(tab::getBoundsInScreen)
        tap(bounds)
    }

    private fun tap(bounds: Rect) {
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), action,
                bounds.exactCenterX(), bounds.exactCenterY(), 0,
            ).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try {
                assertTrue(automation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
    }

    private fun awaitNode(
        description: String = "navigation state",
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 6000
        while (SystemClock.uptimeMillis() < deadline) {
            if (android.os.Build.VERSION.SDK_INT >= 33) automation.clearCache()
            automation.rootInActiveWindow?.find(predicate)?.let { return it }
            SystemClock.sleep(100)
        }
        val selected = automation.rootInActiveWindow?.find(AccessibilityNodeInfo::isSelected)
        val selectedLabel = selected?.find { it.text != null }?.text
        val visibleNodes = buildList {
            fun collect(node: AccessibilityNodeInfo?) {
                if (node == null) return
                val label = node.text?.toString() ?: node.contentDescription?.toString()
                if (!label.isNullOrBlank()) add("$label [clickable=${node.isClickable}, selected=${node.isSelected}]")
                for (index in 0 until node.childCount) collect(node.getChild(index))
            }
            collect(automation.rootInActiveWindow)
        }
        throw AssertionError("Expected $description was not visible. Selected label: $selectedLabel. UI: ${visibleNodes.joinToString(" | ")}")
    }

    private fun AccessibilityNodeInfo.hasLabel(label: String): Boolean =
        find { it.text?.toString() == label || it.contentDescription?.toString() == label } != null

    private fun AccessibilityNodeInfo.find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(this)) return this
        for (index in 0 until childCount) {
            getChild(index)?.find(predicate)?.let { return it }
        }
        return null
    }
}
