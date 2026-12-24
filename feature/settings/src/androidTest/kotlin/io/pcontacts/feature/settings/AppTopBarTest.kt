// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.feature.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test

class AppTopBarTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun the_sign_in_bar_offers_its_screenshot_switch_in_the_overflow_menu() {
        var allowed by mutableStateOf(false)
        composeRule.setContent {
            AppTopBar(screenshots = ScreenshotSwitch(allowed) { allowed = it })
        }

        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onNodeWithText("Allow screenshots", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("bug report", substring = true, useUnmergedTree = true).assertExists()

        val item = composeRule.onNodeWithText("Allow screenshots")
        item.assertIsOff()
        item.performClick()
        item.assertIsOn()
        item.performClick()
        item.assertIsOff()
    }

    @Test
    fun a_bar_without_the_switch_has_no_overflow_menu() {
        composeRule.setContent { AppTopBar() }

        composeRule.onNodeWithContentDescription("More options").assertDoesNotExist()
    }
}
