package io.github.odnwks.mimir.data

import io.github.odnwks.mimir.link.LinkApi
import io.github.odnwks.mimir.link.Vault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** A new task started while the PC is away waits on the phone and starts once, in order, when the link is back (QA8 H5). */
@RunWith(RobolectricTestRunner::class)
class LinkStationWaitingTaskTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Plain : Vault.Codec {
        override fun seal(text: String): ByteArray = text.toByteArray()
        override fun open(bytes: ByteArray) = String(bytes)
    }

    private class FakeLink : LinkApi {
        val events = LinkedBlockingQueue<String>()
        val calls = java.util.Collections.synchronizedList(ArrayList<Pair<Long, String>>())
        private val ids = AtomicLong(0)
        @Volatile var up = false
        @Volatile var dropped = false
        @Volatile var connects = 0
        /** The PC can be reached: false, connecting fails (the PC is away). */
        @Volatile var pcUp = false
        private val seq = AtomicLong(100)
        /** Calls the test answers itself (the rest get "{}" at once). */
        @Volatile var held = listOf("{\"Chat\"", "{\"Send\"", "{\"NewTask\"", "{\"NewIncognito\"")
        /** Runs at each call the station hands to the link, on the station's own thread, before the call returns. */
        @Volatile var onCall: ((String) -> Unit)? = null
        @Volatile var listed = """{"path":"/p/garden","name":"Garden planner"}"""
        override fun start(key: ByteArray, relays: Boolean) = 1L
        override fun stop(handle: Long) {}
        override fun addHint(handle: Long, addr: String) {}
        override fun pairStart(handle: Long, code: String, phoneName: String) = "{}"
        override fun pairFinish(handle: Long, code: String, timeoutMs: Long) = "{}"
        override fun connect(handle: Long, pcId: String): String { if (!pcUp) return "Couldn't connect."; connects++; up = true; return "" }
        override fun call(handle: Long, json: String): Long {
            if (dropped || !up) return -1L
            val id = ids.incrementAndGet()
            calls += id to json
            onCall?.invoke(json)
            when {
                json.startsWith("\"Projects\"") -> reply(id, """{"projects":[$listed],"last":null}""")
                json.startsWith("{\"NewProject\"") -> {
                    listed += "," + """{"path":"/p/shed","name":"Shed"}"""
                    reply(id, """{"path":"/p/shed","name":"Shed","made":true}""")
                }
                held.none { json.startsWith(it) } -> reply(id, "{}")
            }
            return id
        }
        override fun nextEvent(handle: Long, timeoutMs: Long): String? = events.poll(minOf(timeoutMs, 50), TimeUnit.MILLISECONDS)
        override fun connected(handle: Long) = up
        override fun networkChanged(handle: Long) {}
        override fun endedBecause(handle: Long) = ""
        fun reply(id: Long, ok: String) { events.add("""{"seq":${seq.incrementAndGet()},"event":{"Reply":{"call_id":$id,"result":{"Ok":$ok}}}}""") }
        fun refuse(id: Long, why: String) { events.add("""{"seq":${seq.incrementAndGet()},"event":{"Reply":{"call_id":$id,"result":{"Err":"$why"}}}}""") }
        fun ready() {
            pcUp = true
            events.add("""{"seq":1,"event":{"Welcome":{"proto":2,"pc_name":"Test PC","pc_version":"0.21","min_app":"","run_id":"r1","features":["talk","chat_sync","truth","chat_only","engines"]}}}""")
            events.add("""{"seq":2,"event":{"Snapshot":{"run_id":"r1"}}}""")
            events.add("""{"seq":3,"event":"Ready"}""")
        }
        fun callsOf(prefix: String) = synchronized(calls) { calls.filter { it.second.startsWith(prefix) } }
    }

    private fun until(ms: Long = 8_000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    private lateinit var vaultFile: File
    private var vaultName = "link.vault"
    private fun vault() = Vault(File(vaultFile.path), Plain(), { ByteArray(32) }, tries = 1, pause = {})

    private fun station(link: FakeLink, model: String = "auto", recordDir: File? = null): LinkStation {
        vaultFile = File(tmp.root, vaultName)
        val v = vault()
        v.save(v.load().copy(pcId = "pc-1", pcName = "Test PC"))
        return LinkStation(vault(), "0.21", relays = false, hints = emptyList(), secure = { true }, api = link,
            projectStore = ProjectStore.InMemory(listOf("/p/garden" to "Garden planner")), modelStore = ModelStore.InMemory(model), recordDir = recordDir)
    }

    /** Paired, never connected yet: the PC is away until [FakeLink.ready]. */
    private fun away(link: FakeLink, model: String = "auto", recordDir: File? = null): LinkStation {
        val st = station(link, model, recordDir)
        // The PC is away: connecting fails until ready() is called.
        assertTrue("shown away", until { st.state.value.pcAway || link.connects == 0 })
        return st
    }

    private fun waitingIds() = vault().load().newTasks.map { it.id }
    private fun newTaskCalls(link: FakeLink) = link.callsOf("{\"NewTask\"")
    private fun msgId(json: String) = org.json.JSONObject(json).getJSONObject("NewTask").getString("msg_id")
    private fun textOf(json: String) = org.json.JSONObject(json).getJSONObject("NewTask").getString("text")
    private fun notes(st: LinkStation) = st.state.value.chat.filterIsInstance<ChatEntry.Note>().map { it.text }

    @Test fun aNewTaskWhileAwayIsKeptShownAsWaitingAndStartsOnceWhenThePcIsBack() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("Say hello in five words", "Garden planner", incognito = false)
        assertTrue(id.startsWith("t-"))
        assertEquals(listOf(id), waitingIds())
        assertTrue("nothing sent yet", newTaskCalls(link).isEmpty())
        val t = st.state.value.task(id)!!
        assertEquals(WAITING_WORDS, t.stateWords)
        assertTrue(t.waitingToStart)
        assertEquals("Say hello in five words", t.messages.single().text)
        assertTrue(t.messages.single().waiting)
        val inProject = st.state.value.projects.first { it.name == "Garden planner" }.tasks
        assertEquals(listOf(id), inProject.map { it.taskId })
        assertEquals(WAITING_WORDS, inProject.single().meta)
        link.ready()
        assertTrue("started", until { newTaskCalls(link).size == 1 })
        assertEquals(id, msgId(newTaskCalls(link).single().second))
        link.reply(newTaskCalls(link).single().first, "\"real-1\"")
        assertTrue("answered, so no longer waiting", until { waitingIds().isEmpty() })
        // The vault is saved a moment before the state is published: wait for the state, not the file.
        assertTrue("published", until { st.state.value.startedTasks[id] == "real-1" })
        st.close()
    }

    private fun sendCalls(link: FakeLink) = link.callsOf("{\"Send\"")
    private fun sendOf(json: String) = org.json.JSONObject(json).getJSONObject("Send")

    /**
     * Owner, 2026-11-27 09:14: after the phone sat unused, the PC couldn't be reached for minutes and the task waiting
     * to start had only "Cancel this task" where the reply box is. The box stays: what is typed waits on this phone
     * with the task, shows under it, and goes once to the real task as soon as the PC has started it.
     */
    @Test fun aReplyToATaskStillWaitingWaitsWithItAndGoesOnceToTheRealTask() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        assertTrue("taken", st.reply(id, "and the pots too", typed = true))
        val t = st.state.value.task(id)!!
        assertEquals(listOf("Water the beds", "and the pots too"), t.messages.map { it.text })
        assertTrue(t.messages.all { it.waiting })
        link.ready()
        assertTrue("started", until { newTaskCalls(link).size == 1 })
        Thread.sleep(300)
        assertTrue("never sent before the PC made the task", sendCalls(link).isEmpty())
        link.reply(newTaskCalls(link).single().first, "\"real-1\"")
        assertTrue("sent to the real task", until { sendCalls(link).size == 1 })
        val sent = sendOf(sendCalls(link).single().second)
        assertEquals("real-1", sent.getString("task"))
        assertEquals("and the pots too", sent.getString("text"))
        assertEquals("kept for the real task until the PC has it", "real-1", vault().load().replies.single().second)
        link.reply(sendCalls(link).single().first, "null")
        assertTrue(until { vault().load().replies.isEmpty() })
        Thread.sleep(300)
        assertEquals("once", 1, sendCalls(link).size)
        st.close()
    }

    /** Removing a waiting task takes the replies typed under it too: nothing of it goes later. */
    @Test fun cancellingAWaitingTaskDropsItsReplies() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("never mind", "Garden planner", incognito = false)
        assertTrue(st.reply(id, "really", typed = true))
        st.cancelWaitingTask(id)
        assertTrue(vault().load().replies.isEmpty())
        link.ready()
        assertTrue(until { link.callsOf("\"Projects\"").isNotEmpty() })
        Thread.sleep(300)
        assertTrue(sendCalls(link).isEmpty())
        st.close()
    }

    @Test fun aWaitingTaskSurvivesARestart() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("Plan the beds", "Garden planner", incognito = false, plan = true)
        st.close()
        val again = vault().load().newTasks.single()
        assertEquals(id, again.id); assertEquals("Plan the beds", again.text); assertTrue(again.plan); assertEquals("/p/garden", again.project)
        val link2 = FakeLink()
        val st2 = LinkStation(vault(), "0.21", relays = false, hints = emptyList(), secure = { true }, api = link2,
            projectStore = ProjectStore.InMemory(listOf("/p/garden" to "Garden planner")))
        assertEquals(WAITING_WORDS, st2.state.value.task(id)?.stateWords)
        link2.ready()
        assertTrue(until { link2.connects >= 1 })
        assertTrue(until { newTaskCalls(link2).size == 1 })
        assertEquals(id, msgId(newTaskCalls(link2).single().second))
        assertTrue("sent as a plan", newTaskCalls(link2).single().second.contains("\"Plan\""))
        st2.close()
    }

    @Test fun twoWaitingTasksStartInTheOrderTheyWereMade() {
        val link = FakeLink(); val st = away(link)
        st.startTask("first", "Garden planner", incognito = false)
        st.startTask("second", "Garden planner", incognito = false)
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 2 })
        assertEquals(listOf("first", "second"), newTaskCalls(link).map { textOf(it.second) })
        st.close()
    }

    @Test fun aLinkDroppedMidSendResendsTheSameIdAndNeverMakesASecondTask() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("only once", "Garden planner", incognito = false)
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 })
        link.up = false
        assertTrue("reconnected", until { link.connects >= 2 })
        link.ready()
        assertTrue("sent again", until { newTaskCalls(link).size == 2 })
        assertEquals("same id, so the PC answers the first task", newTaskCalls(link).map { msgId(it.second) }, listOf(id, id))
        link.reply(newTaskCalls(link).last().first, "\"real-1\"")
        assertTrue(until { waitingIds().isEmpty() })
        Thread.sleep(300)
        assertEquals("not sent a third time", 2, newTaskCalls(link).size)
        st.close()
    }

    @Test fun cancellingAWaitingTaskSendsNothing() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("never mind", "Garden planner", incognito = false)
        st.cancelWaitingTask(id)
        assertTrue(waitingIds().isEmpty())
        assertEquals(null, st.state.value.task(id))
        assertTrue(st.state.value.projects.first { it.name == "Garden planner" }.tasks.isEmpty())
        link.ready()
        assertTrue(until { link.callsOf("\"Projects\"").isNotEmpty() })
        Thread.sleep(300)
        assertTrue(newTaskCalls(link).isEmpty())
        st.close()
    }

    @Test fun aWhisperTaskNeverWaits() {
        val link = FakeLink(); val st = away(link, "ollama:tiny")
        st.startTask("secret", "Garden planner", incognito = true)
        assertTrue(waitingIds().isEmpty())
        assertTrue(vault().load().newTasks.isEmpty())
        assertTrue("says why", until { notes(st).any { it.contains("can't wait") } })
        link.ready()
        Thread.sleep(300)
        assertTrue(link.callsOf("{\"NewIncognito\"").isEmpty())
        st.close()
    }

    @Test fun cancelCannotTakeBackATaskThatAlreadyWentToThePc() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("on its way", "Garden planner", incognito = false)
        // What the screen shows at the station's next call to the link after the hand-off: read at that exact moment, not by polling.
        val shownAfterHandOff = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
        link.onCall = { json ->
            if (shownAfterHandOff.get() == null && !json.startsWith("{\"NewTask\"") && newTaskCalls(link).isNotEmpty()) shownAfterHandOff.set(st.state.value.task(id)!!.canCancel)
        }
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 && shownAfterHandOff.get() != null })
        assertEquals("not offered once it was handed to the link", false, shownAfterHandOff.get())
        assertFalse("not offered while it is on its way", st.state.value.task(id)!!.canCancel)
        st.cancelWaitingTask(id)
        assertEquals("still kept", listOf(id), waitingIds())
        assertTrue(until { notes(st).any { it.contains("already went to your PC") } })
        link.reply(newTaskCalls(link).single().first, "\"real-1\"")
        assertTrue(until { waitingIds().isEmpty() })
        st.close()
    }

    @Test fun aTaskThePcRefusesStaysAsAFailedItemWithItsWordsAndCanBeTriedAgainOrRemoved() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("lost project", "Garden planner", incognito = false)
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 })
        link.refuse(newTaskCalls(link).single().first, "That project isn't on your PC.")
        assertTrue(until { st.state.value.task(id)?.failedWhy?.isNotEmpty() == true })
        assertEquals("That project isn't on your PC.", st.state.value.task(id)!!.failedWhy)
        assertEquals("words kept", "lost project", vault().load().newTasks.single().text)
        assertEquals("words kept on the screen", "lost project", st.state.value.task(id)!!.messages.single().text)
        st.retryWaitingTask(id)
        assertTrue("sent again", until { newTaskCalls(link).size == 2 })
        link.refuse(newTaskCalls(link).last().first, "That project isn't on your PC.")
        assertTrue(until { st.state.value.task(id)?.failedWhy?.isNotEmpty() == true })
        st.cancelWaitingTask(id)
        assertTrue(waitingIds().isEmpty())
        st.close()
    }

    @Test fun aTaskThatCouldNotBeHandedToTheLinkWhileConnectedCanStillBeCancelled() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("stuck", "Garden planner", incognito = false)
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 })
        link.reply(newTaskCalls(link).single().first, "\"x\"")
        val id2 = run { link.dropped = true; st.startTask("second", "Garden planner", incognito = false) }
        Thread.sleep(300)
        assertTrue("not in flight, so it can be cancelled", st.state.value.task(id2)!!.canCancel)
        st.cancelWaitingTask(id2)
        assertFalse(waitingIds().contains(id2))
        st.close()
    }

    @Test fun startTaskSaysWhyItCouldNotStart() {
        val link = FakeLink()
        vaultFile = File(tmp.root, "link.vault")
        val v = vault(); v.save(v.load().copy(pcId = "pc-1", pcName = "Test PC"))
        val st = LinkStation(vault(), "0.21", relays = false, hints = emptyList(), secure = { true }, api = link)
        assertEquals("", st.startTask("words", "", incognito = false))
        assertEquals("Pick a project first.", st.startProblem())
        st.close()
    }

    private fun projectOf(json: String) = org.json.JSONObject(json).getJSONObject("NewTask").getString("project")

    /** Bug found by the owner (2026-11-28): a project added while connected was on screen, and its task ran in the first project. */
    @Test fun aProjectAddedOnThePcWhileConnectedGetsItsOwnTasks() {
        val link = FakeLink(); val st = away(link)
        link.ready()
        assertTrue(until { link.callsOf("\"Projects\"").isNotEmpty() && st.state.value.projectChoices == listOf("Garden planner") })
        val read = link.callsOf("\"Projects\"").size
        link.events.add("""{"seq":900,"event":{"Truth":{"truth":{"run_id":"r1","rev":5,"projects":[{"path":"/p/garden","name":"Garden planner"},{"path":"/p/algiz","name":"AlgizOS"}]}}}}""")
        assertTrue("the list is read again", until { link.callsOf("\"Projects\"").size > read })
        st.startTask("for the new one", "AlgizOS", incognito = false)
        assertTrue(until { newTaskCalls(link).size == 1 })
        assertEquals("/p/algiz", projectOf(newTaskCalls(link).single().second))
        st.close()
    }

    @Test fun aProjectThatIsNotFoundSendsNothingAndSaysSo() {
        val link = FakeLink(); val st = away(link)
        link.ready()
        assertTrue(until { link.callsOf("\"Projects\"").isNotEmpty() })
        assertEquals("", st.startTask("words", "Nowhere", incognito = false))
        assertTrue(st.startProblem().startsWith("Nowhere isn't on this phone's project list"))
        assertTrue(waitingIds().isEmpty())
        Thread.sleep(300)
        assertTrue(newTaskCalls(link).isEmpty())
        st.close()
    }

    @Test fun aTaskStartedRightAfterMakingAProjectRunsInIt() {
        val link = FakeLink(); val st = away(link)
        link.ready()
        assertTrue(until { link.callsOf("\"Projects\"").isNotEmpty() })
        var made: String? = null
        st.newProject("Shed") { name, _ -> made = name }
        assertTrue(until { made == "Shed" })
        st.startTask("paint it", "Shed", incognito = false)
        assertTrue(until { newTaskCalls(link).size == 1 })
        assertEquals("/p/shed", projectOf(newTaskCalls(link).single().second))
        st.close()
    }

    @Test fun theLastProjectIsUsedOnlyWhenItIsOnTheList() {
        val st = away(FakeLink())
        val s = st.state.value.copy(projectChoices = listOf("Garden planner", "Shed"))
        assertEquals("Shed", s.copy(lastProject = "Shed").newTaskProject)
        assertEquals("Garden planner", s.copy(lastProject = "wt-x").newTaskProject)
        st.close()
    }

    @Test fun theStopLineGoesOnlyOnceTheStopWentOutAndAWhisperLineStays() {
        val link = FakeLink(); val st = away(link, "ollama:tiny")
        st.startTask("secret", "Garden planner", incognito = true)
        st.stopTask("t1")
        assertTrue(until { st.stopIsWaiting("t1") })
        link.ready()
        assertTrue(until { link.callsOf("{\"Stop\"").size == 1 })
        assertTrue("the Stop line goes", until { !st.stopIsWaiting("t1") })
        assertTrue("the Whisper line stays", notes(st).any { it.contains("can't wait") })
        st.close()
    }

    @Test fun aPcAwayLineGoesByItselfWhenTheLinkIsBack() {
        val link = FakeLink(); val st = away(link)
        st.stopTask("t1")
        assertTrue(until { st.stopIsWaiting("t1") })
        link.ready()
        assertTrue("the line is gone", until { !st.stopIsWaiting("t1") })
        st.close()
    }

    private fun listenCalls(link: FakeLink) = link.callsOf("{\"Listen\"")

    /**
     * QA verify-reliable-1 finding 1: a spoken reply on a task still waiting to start was refused with
     * "this Whisper can't wait" and dropped. It waits with the task like a typed reply and goes once to the real task.
     */
    @Test fun aRecordingOnATaskStillWaitingWaitsWithItAndGoesOnceToTheRealTask() {
        val link = FakeLink(); link.held = link.held + "{\"Listen\""
        val st = away(link, recordDir = tmp.newFolder("rec"))
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        st.keepRecording(id, ByteArray(64), 3)
        assertTrue("no Whisper words: ${notes(st)}", notes(st).none { "Whisper" in it })
        assertEquals("kept under the waiting task", listOf(id), vault().load().recordings.map { it.second })
        assertEquals("shown under the task", 2, st.state.value.task(id)!!.messages.size)
        link.ready()
        assertTrue("started and heard", until { newTaskCalls(link).size == 1 && listenCalls(link).size == 1 })
        // Heard before the PC made the task: the words wait with it.
        link.reply(listenCalls(link).single().first, "\"and the pots too\"")
        Thread.sleep(300)
        assertTrue("never sent before the PC made the task", sendCalls(link).isEmpty())
        link.reply(newTaskCalls(link).single().first, "\"real-1\"")
        assertTrue("sent to the real task", until { sendCalls(link).size == 1 })
        val sent = sendOf(sendCalls(link).single().second)
        assertEquals("real-1", sent.getString("task"))
        assertEquals("and the pots too", sent.getString("text"))
        link.reply(sendCalls(link).single().first, "null")
        Thread.sleep(300)
        assertEquals("once", 1, sendCalls(link).size)
        st.close()
    }

    /** The task starts while its recording is still being turned into words: the words go to the real task, not the phone's name for it. */
    @Test fun aRecordingHeardAfterItsTaskStartedGoesToTheRealTask() {
        val link = FakeLink(); link.held = link.held + "{\"Listen\""
        val st = away(link, recordDir = tmp.newFolder("rec"))
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        st.keepRecording(id, ByteArray(64), 3)
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 && listenCalls(link).size == 1 })
        link.reply(newTaskCalls(link).single().first, "\"real-1\"")
        assertTrue("moved to the real task", until { vault().load().recordings.singleOrNull()?.second == "real-1" })
        link.reply(listenCalls(link).single().first, "\"and the pots too\"")
        assertTrue(until { sendCalls(link).size == 1 })
        assertEquals("real-1", sendOf(sendCalls(link).single().second).getString("task"))
        st.close()
    }

    @Test fun cancellingAWaitingTaskDropsItsRecordings() {
        val link = FakeLink(); val rec = tmp.newFolder("rec")
        val st = away(link, recordDir = rec)
        val id = st.startTask("never mind", "Garden planner", incognito = false)
        st.keepRecording(id, ByteArray(64), 3)
        st.cancelWaitingTask(id)
        assertTrue(vault().load().recordings.isEmpty())
        assertTrue("its sound file is gone", rec.listFiles().orEmpty().isEmpty())
        link.ready()
        assertTrue(until { link.callsOf("\"Projects\"").isNotEmpty() })
        Thread.sleep(300)
        assertTrue(listenCalls(link).isEmpty())
        st.close()
    }

    /** QA verify-reliable-1 finding 2: the model chip on a waiting task changes what the task starts with. */
    @Test fun aModelPickedOnAWaitingTaskIsTheOneItStartsWith() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        st.setTaskModel(id, "opus")
        assertEquals("opus", vault().load().newTasks.single().model)
        assertTrue("no PC-away note: ${notes(st)}", notes(st).none { "away" in it })
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 })
        assertEquals("opus", org.json.JSONObject(newTaskCalls(link).single().second).getJSONObject("NewTask").getString("model"))
        assertTrue("never a SetModel for the phone's name", link.callsOf("{\"SetModel\"").isEmpty())
        st.close()
    }

    /**
     * QA verify-reliable-2 finding 1: the screen can still show the waiting task, under the phone's own name for it,
     * when the PC has already made the task. A reply typed then must go to the real task.
     */
    @Test fun aReplyTypedAsTheWaitingTaskStartsGoesToTheRealTask() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 })
        link.reply(newTaskCalls(link).single().first, "\"real-1\"")
        assertTrue("answered", until { waitingIds().isEmpty() })
        assertTrue("taken", st.reply(id, "and the pots too", typed = true))
        assertTrue("sent", until { sendCalls(link).size == 1 })
        Thread.sleep(300)
        assertEquals("once", 1, sendCalls(link).size)
        assertEquals("real-1", sendOf(sendCalls(link).single().second).getString("task"))
        assertEquals("kept until the PC has it", "real-1", vault().load().replies.single().second)
        st.close()
    }

    /** The same moment for a spoken reply. */
    @Test fun aRecordingMadeAsTheWaitingTaskStartsGoesToTheRealTask() {
        val link = FakeLink(); link.held = link.held + "{\"Listen\""
        val st = away(link, recordDir = tmp.newFolder("rec"))
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 })
        link.reply(newTaskCalls(link).single().first, "\"real-1\"")
        assertTrue("answered", until { waitingIds().isEmpty() })
        st.keepRecording(id, ByteArray(64), 3)
        assertTrue("no Whisper words: ${notes(st)}", notes(st).none { "Whisper" in it })
        assertEquals("real-1", vault().load().recordings.single().second)
        assertTrue(until { listenCalls(link).size == 1 })
        link.reply(listenCalls(link).single().first, "\"and the pots too\"")
        assertTrue(until { sendCalls(link).size == 1 })
        assertEquals("real-1", sendOf(sendCalls(link).single().second).getString("task"))
        st.close()
    }

    /** Replies typed on another thread while the PC's answer lands, 30 times over. */
    @Test fun repliesTypedWhileTheTaskStartsNeverGoToThePhonesOwnId() {
        var toPhoneId = 0
        var typed = 0
        val wrong = ArrayList<String>()
        repeat(30) { round ->
            vaultName = "link-$round.vault"
            val link = FakeLink(); val st = away(link)
            val id = st.startTask("Water the beds", "Garden planner", incognito = false)
            link.ready()
            assertTrue(until { newTaskCalls(link).size == 1 })
            val go = java.util.concurrent.CountDownLatch(1)
            val said = ArrayList<String>()
            val typer = Thread {
                go.await()
                val end = System.currentTimeMillis() + 2000
                // Only while the screen would still show the waiting task with its box (as the screen reads it).
                while (System.currentTimeMillis() < end && st.state.value.task(id)?.waitingToStart == true) {
                    val words = "r$round-${said.size}"
                    if (st.reply(id, words, typed = true)) said += words
                    Thread.sleep(1)
                }
            }
            typer.start(); go.countDown()
            Thread.sleep(15L + round % 12)
            link.reply(newTaskCalls(link).single().first, "\"real-1\"")
            typer.join()
            until(3_000) { sendCalls(link).size >= said.size }
            Thread.sleep(300)
            val sends = sendCalls(link).map { sendOf(it.second) }
            typed += said.size
            toPhoneId += sends.count { it.getString("task").startsWith("t-") }
            val went = sends.filter { it.getString("task") == "real-1" }.map { it.getString("text") }
            if (went.sorted() != said.sorted()) wrong += "round $round: typed ${said.size}, sent to the real task ${went.size} (${went.toSet().size} different)"
            st.close()
        }
        assertTrue("something was typed", typed > 0)
        assertEquals("Sends to the phone's own id, of $typed typed", 0, toPhoneId)
        assertEquals("every typed reply once to the real task", emptyList<String>(), wrong)
    }

    /** QA verify-reliable-2 finding 2: Ok with no task id. Nothing goes to the phone's own id; the words stay, as not sent. */
    @Test fun aTaskThePcAcceptedWithoutAnIdKeepsItsRepliesAsNotSent() {
        val link = FakeLink(); val st = away(link)
        val id = st.startTask("Water the beds", "Garden planner", incognito = false)
        assertTrue(st.reply(id, "and the pots too", typed = true))
        link.ready()
        assertTrue(until { newTaskCalls(link).size == 1 })
        link.reply(newTaskCalls(link).single().first, "null")
        assertTrue("shown as not started", until { st.state.value.task(id)?.failedWhy?.isNotEmpty() == true })
        assertTrue("a later reply is taken", st.reply(id, "and the shed", typed = true))
        Thread.sleep(300)
        assertTrue("nothing sent: ${sendCalls(link)}", sendCalls(link).isEmpty())
        val under = st.state.value.task(id)!!.messages.drop(1)
        assertEquals(listOf("and the pots too", "and the shed"), under.map { it.text })
        assertTrue("shown as not sent", under.all { it.failedWhy.isNotEmpty() })
        assertEquals("words kept", 2, vault().load().replies.size)
        assertEquals("not asked again by itself", 1, newTaskCalls(link).size)
        // Try again: the task and its replies go together.
        st.retryWaitingTask(id)
        assertTrue(until { newTaskCalls(link).size == 2 })
        link.reply(newTaskCalls(link).last().first, "\"real-1\"")
        assertTrue(until { sendCalls(link).size == 2 })
        assertTrue(sendCalls(link).all { sendOf(it.second).getString("task") == "real-1" })
        st.close()
    }
}
