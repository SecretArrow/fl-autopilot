package com.secretarrow.flap

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented smoke test (API 35 emulator in CI): launches the real MainActivity through
 * ActivityScenario and asserts that a real bottom-nav label from nav/FlRoot.kt
 * ("Dashboard" — label of the first destination in FlRoot's NavigationBar) is on screen.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityScenarioTest {
    @Test
    fun launch_showsBottomNavAirdropLabel() {
        // Pre-grant POST_NOTIFICATIONS so the deferred first-run permission
        // request (3 s after the first frame) never opens a system dialog over
        // the content this smoke test inspects. Locale-independent and
        // deterministic; on real devices the dialog still appears.
        runCatching {
            InstrumentationRegistry
                .getInstrumentation()
                .uiAutomation
                .executeShellCommand(
                    "pm grant com.secretarrow.flap android.permission.POST_NOTIFICATIONS",
                )
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals("com.secretarrow.flap", activity.packageName)
            }

            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            val dashboardLabel = device.findObject(UiSelector().text("Dashboard"))
            assertTrue(
                "Bottom-nav label 'Dashboard' from nav/FlRoot.kt should be displayed after launch",
                dashboardLabel.waitForExists(10_000),
            )
        }
    }
}
