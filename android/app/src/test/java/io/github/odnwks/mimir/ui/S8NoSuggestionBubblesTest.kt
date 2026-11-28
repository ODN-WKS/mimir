package io.github.odnwks.mimir.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.data.LinkStation
import io.github.odnwks.mimir.data.Station
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.standalone.Catalog
import io.github.odnwks.mimir.standalone.LocalChat
import io.github.odnwks.mimir.standalone.Saved
import io.github.odnwks.mimir.standalone.Store
import io.github.odnwks.mimir.standalone.Turn
import io.github.odnwks.mimir.ui.theme.MimirTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** S8 (owner, 2026-11-28): no suggested-conversation bubbles on an empty chat, ever. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w384dp-h832dp-xxhdpi")
class S8NoSuggestionBubblesTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val words = listOf(
        "What's the weather?", "Today and tomorrow", "Explain it simply", "Anything, in plain words",
        "Help me write", "A message or a note", "Carry on from", "What's running?", "On your PC", "Read me my updates",
    )

    private fun open(station: Station, hasChatted: Boolean, earlier: Boolean) {
        androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("phone_chat", 0).edit().putBoolean("has_chatted", hasChatted).commit()
        val dir = tmp.newFolder()
        if (earlier) {
            val old = LocalChat("c1", Catalog.default.id, listOf(Turn(true, "Trip ideas", at = System.currentTimeMillis() - 86_400_000L), Turn(false, "Yes.")))
            Store(File(dir, "standalone.bin"), PlainCodec).save(Saved(Catalog.default.id, listOf(LocalChat("c2", Catalog.default.id, emptyList()), old)))
        }
        val engine = testEngine(dir, ready = true)
        compose.setContent { CompositionLocalProvider(LocalPhoneEngine provides engine) { MimirTheme(reduceMotion = true) { AppRoot(station, Navigator()) } } }
        compose.waitForIdle()
    }

    private fun unpaired() = FakeStation(LinkStation.empty("test").copy(paired = false))
    private fun paired() = FakeStation(ExampleData.awake().copy(pcTalks = true, chat = emptyList()))

    private fun noBubbles(greeting: String) {
        compose.onNodeWithText(greeting).assertIsDisplayed()
        compose.onNodeWithContentDescription("Send", useUnmergedTree = true).assertExists()
        for (w in words) {
            compose.onAllNodesWithText(w, substring = true, useUnmergedTree = true).assertCountEquals(0)
            // A bubble read out as one: "title. sub".
            compose.onAllNodesWithContentDescription("$w.", substring = true).assertCountEquals(0)
        }
    }

    @Test fun aNewInstallHasNoBubbles() { open(unpaired(), hasChatted = false, earlier = false); noBubbles(HELLO) }

    @Test fun aPairedNewInstallHasNoBubbles() { open(paired(), hasChatted = false, earlier = false); noBubbles(HELLO) }

    @Test fun withEarlierChatsThereAreNoBubbles() { open(unpaired(), hasChatted = true, earlier = true); noBubbles(EVERYDAY_LEAD) }

    @Test fun pairedWithEarlierChatsThereAreNoBubbles() { open(paired(), hasChatted = true, earlier = true); noBubbles(EVERYDAY_LEAD) }

    @Test fun theAppNoLongerHasTheWords() {
        val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val gone = listOf("Explain it simply", "Anything, in plain words", "Help me write", "A message or a note", "Today and tomorrow", "Carry on from \$", "Read me my updates", "startersFor", "StarterRow", "StarterAction")
        val found = main.walkTopDown().filter { it.extension in setOf("kt", "xml") }
            .flatMap { f -> val t = f.readText(); gone.filter { it in t }.map { "${f.name}: $it" }.asSequence() }.toList()
        assertEquals(emptyList<String>(), found)
    }
}
