package io.github.odnwks.mimir.devlog

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The developer log is ON while Mímir is in development (owner, 2026-11-28; back to OFF, PHD-07,
 * before it ends). "Include my normal chats" is OFF by default (PHW-13).
 */
class DevLogOffByDefaultTest {

    @Test
    fun `developer log preference is on by default while in development`() {
        assertTrue(
            "DEV_LOG_DEFAULT must be true until development ends",
            DevLogRunner.DEV_LOG_DEFAULT,
        )
    }

    @Test
    fun `include my normal chats preference is false by default`() {
        assertFalse(
            "CHATS_DEFAULT must be false (PHW-13)",
            DevLogRunner.CHATS_DEFAULT,
        )
    }
}
