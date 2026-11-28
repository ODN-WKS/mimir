package io.github.odnwks.mimir.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Owner, 2026-11-28: "whenever a revision / testing change happens to my phone application, can I get a asterix and
 * change number next to the version number in the about? that way I know something has been changed".
 */
@RunWith(RobolectricTestRunner::class)
class VersionShownTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aReleasedVersionShowsAlone() = assertEquals("0.11", versionShown("0.11", 0))

    @Test fun aBuildBetweenReleasesShowsAnAsteriskAndItsChangeNumber() {
        assertEquals("0.11 *1", versionShown("0.11", 1))
        assertEquals("0.11 *12", versionShown("0.11", 12))
    }

    @Test fun theAboutPageShowsIt() {
        val state = ExampleData.awake().copy(appVersion = "0.11")
        compose.setContent { MimirTheme(reduceMotion = true) { AboutScreen(state, Navigator()) } }
        compose.waitForIdle()
        compose.onNodeWithText("$AI_NAME ${versionShown("0.11")}").assertExists()
    }

    @Test fun theFootOfSettingsShowsIt() {
        compose.setContent { MimirTheme(reduceMotion = true) { SettingsFooter("0.11") } }
        compose.waitForIdle()
        compose.onNodeWithText("version ${versionShown("0.11")}").assertExists()
    }
}
