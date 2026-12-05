package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.data.AppReleaseInfo
import com.example.data.VersionAxesBreakdown
import com.example.ui.components.AppVersionSheet
import com.example.ui.theme.QuantChatTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VersionGovernanceAndSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `AppReleaseInfo parses 4-segment version and aligns current changelog entry`() {
        assertEquals("2.15.4.1", AppReleaseInfo.versionName)
        assertEquals(21, AppReleaseInfo.versionCode)
        assertEquals(
            VersionAxesBreakdown(ui = 2, core = 15, diagnostics = 4, security = 1),
            AppReleaseInfo.versionAxes
        )

        // Handles optional v prefix and legacy 3-segment fallback cleanly
        assertEquals(
            VersionAxesBreakdown(ui = 3, core = 16, diagnostics = 2, security = 4),
            AppReleaseInfo.parseVersionAxes("v3.16.2.4")
        )
        assertEquals(
            VersionAxesBreakdown(ui = 1, core = 15, diagnostics = 0, security = 0),
            AppReleaseInfo.parseVersionAxes("1.15.0")
        )

        val current = AppReleaseInfo.changelog.first()
        assertEquals("v2.15.4.1", current.version)
        assertEquals(21, current.buildNumber)
        assertEquals("CURRENT", current.badge)
    }

    @Test
    fun `AppVersionSheet displays 4-axis breakdown card and dismisses on close`() {
        var dismissed = false

        composeRule.setContent {
            QuantChatTheme {
                AppVersionSheet(onDismiss = { dismissed = true })
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("app_version_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("Version 2.15.4.1 (Build 21)").assertIsDisplayed()
        composeRule.onNodeWithTag("version_axes_card").assertIsDisplayed()
        composeRule.onNodeWithTag("version_axis_ui").assertTextContains("UI")
        composeRule.onNodeWithTag("version_axis_ui").assertTextContains("2")
        composeRule.onNodeWithTag("version_axis_core").assertTextContains("15")
        composeRule.onNodeWithTag("version_axis_diagnostics").assertTextContains("4")
        composeRule.onNodeWithTag("version_axis_security").assertTextContains("1")

        composeRule.onNodeWithTag("close_version_sheet_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertTrue(dismissed)
    }
}
