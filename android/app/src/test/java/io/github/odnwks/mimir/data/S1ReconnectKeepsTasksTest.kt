package io.github.odnwks.mimir.data

import io.github.odnwks.mimir.link.LinkApi
import io.github.odnwks.mimir.link.Vault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * S1 (owner, 2026-11-28: "when the project task comes back/reconnects, the keyboard is up and it's halfway up
 * the conversation"): when the PC sends everything again after a reconnect, the open task stays on the phone
 * with its messages the whole time; only what the PC no longer has goes, once the new picture is whole.
 */
@RunWith(RobolectricTestRunner::class)
class S1ReconnectKeepsTasksTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Plain : Vault.Codec {
        override fun seal(text: String): ByteArray = text.toByteArray()
        override fun open(bytes: ByteArray) = String(bytes)
    }

    private class FakeLink : LinkApi {
        val events = LinkedBlockingQueue<String>()
        private val ids = AtomicLong(0)
        private val seq = AtomicLong(0)
        @Volatile var up = false
        @Volatile var wokenAt = 0L
        override fun start(key: ByteArray, relays: Boolean) = 1L
        override fun stop(handle: Long) {}
        override fun addHint(handle: Long, addr: String) {}
        override fun pairStart(handle: Long, code: String, phoneName: String) = "{}"
        override fun pairFinish(handle: Long, code: String, timeoutMs: Long) = "{}"
        override fun connect(handle: Long, pcId: String): String { up = true; return "" }
        override fun call(handle: Long, json: String): Long {
            if (!up) return -1L
            val id = ids.incrementAndGet()
            send("""{"Reply":{"call_id":$id,"result":{"Ok":${if (json.startsWith("\"Projects\"")) """{"projects":[],"last":null}""" else "{}"}}}}""")
            return id
        }
        override fun nextEvent(handle: Long, timeoutMs: Long): String? = events.poll(minOf(timeoutMs, 50), TimeUnit.MILLISECONDS)
        override fun connected(handle: Long) = up
        override fun networkChanged(handle: Long) { wokenAt = System.currentTimeMillis() }
        override fun endedBecause(handle: Long) = ""
        fun send(event: String) { events.add("""{"seq":${seq.incrementAndGet()},"event":$event}""") }
        fun welcome() = send("""{"Welcome":{"proto":2,"pc_name":"Test PC","pc_version":"0.21","min_app":"","run_id":"r1","features":["talk"]}}""")
        fun snapshot() = send("""{"Snapshot":{"run_id":"r1"}}""")
        fun task(id: String, vararg words: String) {
            send("""{"Task":{"header":{"id":"$id","title":"Garden","project":"/p/garden","status":"Done","busy":false,"created_unix":1}}}""")
            send("""{"Entries":{"task":"$id","from":0,"entries":[${words.joinToString(",") { """{"You":"$it"}""" }}]}}""")
        }
        fun ready() = send("\"Ready\"")
    }

    private fun until(ms: Long = 8_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    private fun station(link: FakeLink, onScreen: () -> Boolean = { true }): LinkStation {
        val file = File(tmp.root, "link.vault")
        fun vault() = Vault(file, Plain(), { ByteArray(32) }, tries = 1, pause = {})
        vault().let { it.save(it.load().copy(pcId = "pc-1", pcName = "Test PC")) }
        return LinkStation(vault(), "0.21", relays = false, hints = emptyList(), secure = { true }, onScreen = onScreen, api = link)
    }

    private fun words(st: LinkStation, id: String) = st.state.value.task(id)?.messages?.map { it.text }

    @Test fun theOpenTaskStaysWithItsMessagesWhileThePcSendsEverythingAgain() {
        val link = FakeLink(); val st = station(link)
        link.welcome(); link.snapshot(); link.task("t1", "first", "second"); link.task("t2", "other"); link.ready()
        assertTrue(until { words(st, "t1") == listOf("first", "second") && words(st, "t2") == listOf("other") })

        // A reconnect: the PC starts over. Until its picture is whole, nothing on the phone goes.
        link.snapshot()
        link.task("mark") // once this shows, the snapshot before it has been taken
        assertTrue(until { st.state.value.task("mark") != null })
        assertEquals("the open task is still there, with its messages", listOf("first", "second"), words(st, "t1"))
        assertEquals(listOf("other"), words(st, "t2"))

        // It comes again with one more message; the other task is gone from the PC.
        link.task("t1", "first", "second", "third"); link.ready()
        assertTrue(until { words(st, "t1") == listOf("first", "second", "third") && st.state.value.task("t2") == null })
        assertNull("a task the PC no longer has goes once the picture is whole", st.state.value.task("t2"))
        st.close()
    }

    @Test fun aTaskNeverGoesMissingAtAnyMomentOfAReconnect() {
        val link = FakeLink(); val st = station(link)
        link.welcome(); link.snapshot(); link.task("t1", "first", "second"); link.ready()
        assertTrue(until { words(st, "t1") == listOf("first", "second") })
        // Every state the screen is given during three reconnects in a row has the task and both messages.
        val seen = java.util.Collections.synchronizedList(ArrayList<List<String>?>())
        val watch = Thread { while (!Thread.currentThread().isInterrupted) { seen += words(st, "t1"); try { Thread.sleep(1) } catch (_: InterruptedException) { return@Thread } } }
        watch.start()
        repeat(3) { link.snapshot(); Thread.sleep(60); link.task("t1", "first", "second"); link.ready(); Thread.sleep(60) }
        link.task("mark")
        assertTrue(until { st.state.value.task("mark") != null })
        watch.interrupt(); watch.join()
        assertTrue("looked often enough (${seen.size})", seen.size > 50)
        assertTrue("never missing, never without its messages: ${seen.distinct()}", seen.all { it == listOf("first", "second") })
        st.close()
    }

    @Test fun comingBackToTheFrontTriesTheLinkAtOnce() {
        var front = true
        val link = FakeLink(); val st = station(link) { front }
        link.welcome(); link.snapshot(); link.ready()
        assertTrue(until { st.isConnected() })
        // Off screen the link goes away and is not tried: the loop sits in its 5 s wait.
        front = false
        link.up = false
        assertTrue(until { !st.isConnected() })
        Thread.sleep(700)
        assertTrue("not tried off screen", !st.isConnected())
        // Back in front, it is made again at once, not when that wait runs out.
        val t = System.currentTimeMillis()
        front = true
        st.networkChanged("app in front")
        assertTrue(until(6_000) { st.isConnected() })
        assertTrue("at once (${System.currentTimeMillis() - t} ms)", System.currentTimeMillis() - t < 1_500)
        st.close()
    }
}
