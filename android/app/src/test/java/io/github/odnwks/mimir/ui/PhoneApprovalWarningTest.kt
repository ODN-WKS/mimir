package io.github.odnwks.mimir.ui

import io.github.odnwks.mimir.data.Mapping
import org.junit.Assert.assertEquals
import org.junit.Test

/** PCS-10: the PC's leaves_pc flag reaches the phone's needs-you item. */
class PhoneApprovalWarningTest {

    @Test
    fun mapping_needs_passes_leaves_pc_through() {
        val lItem = io.github.odnwks.mimir.link.LItem(
            askId = "a1",
            kind = "Permission",
            project = "/home/x/app",
            task = "t1",
            title = "Push",
            text = "git push origin main",
            preview = emptyList(),
            choices = listOf("Allow", "Don't Allow"),
            serious = true,
            created = 1000L,
            link = null,
            leavesPC = true,
        )
        val name = { p: String -> p.substringAfterLast('/') }
        val mapped = Mapping.needs(listOf(lItem), name, 1060L)
        assertEquals(1, mapped.size)
        assertEquals(true, mapped[0].leavesPC)
    }
}
