package com.shushino.voicediary

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test

/** Run on the isolated, empty debug installation. No microphone access needed. */
class EditorDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun awaitNode(matcher: SemanticsMatcher) {
        compose.waitUntil(timeoutMillis = 15_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun recreationKeepsTextAndBackRequiresConfirmation() {
        check(compose.activity.packageName.endsWith(".debug"))
        awaitNode(hasContentDescription("Add Entry"))
        compose.onNodeWithContentDescription("Add Entry").performClick()
        awaitNode(hasText("Title"))
        compose.onNodeWithText("Title").assert(hasText("")).performTextInput("Synthetic rotation check")
        compose.activityRule.scenario.recreate()
        awaitNode(hasText("Synthetic rotation check"))
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("Synthetic rotation check").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Discard").performClick()
        awaitNode(hasContentDescription("Add Entry"))
        compose.onNodeWithText("Synthetic rotation check").assertDoesNotExist()
    }
}
