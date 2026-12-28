package com.skylocal.s24

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkyLocalLogicTest {

    @Test
    fun speculativeStopsImmediatelyMidSentence() {
        val runner = SpeculativeRunner { it == "youtube" }
        val dec = runner.evaluatePartial("stop", nowMs = 1000L)
        assertTrue(dec is SpeculativeDecision.InstantStop)
    }

    @Test
    fun speculativeBlocksUnsafePrefixes() {
        val runner = SpeculativeRunner { it == "youtube" }
        listOf(
            "call mom",
            "whatsapp rahul saying hi",
            "write an email to hr@company.com",
            "merge resume and marksheet pdfs",
            "type secret password",
            "remember my wifi code"
        ).forEach { phrase ->
            assertTrue("Expected None for '$phrase'", runner.evaluatePartial(phrase, 1000L) is SpeculativeDecision.None)
            assertTrue("Expected None (2nd hit) for '$phrase'", runner.evaluatePartial(phrase, 1500L) is SpeculativeDecision.None)
        }
    }

    @Test
    fun speculativeRequiresStabilityAndDeduplicatesTail() {
        val runner = SpeculativeRunner { it == "youtube" }
        // First hit should wait for stability
        assertTrue(runner.evaluatePartial("open youtube", 1000L) is SpeculativeDecision.None)
        // Second identical hit fires early before end of speech!
        val fired = runner.evaluatePartial("open youtube", 1180L)
        assertTrue(fired is SpeculativeDecision.ExecuteSafe)
        assertEquals("open youtube", (fired as SpeculativeDecision.ExecuteSafe).command)

        // Exact final transcript must be skipped (no double-open!)
        assertNull(runner.resolveFinalAfterSpeculative("open youtube", 1900L))

        // Extended sentence must return ONLY the remaining tail!
        assertTrue(runner.evaluatePartial("open youtube", 6000L) is SpeculativeDecision.None)
        assertTrue(runner.evaluatePartial("open youtube", 6200L) is SpeculativeDecision.ExecuteSafe)
        val tail = runner.resolveFinalAfterSpeculative("open youtube and search lofi", 6900L)
        assertEquals("search lofi", tail)
    }

    @Test
    fun speculativeIgnoresIncompleteTrailingWords() {
        val runner = SpeculativeRunner { it == "youtube" }
        assertTrue(runner.evaluatePartial("open youtube and", 1000L) is SpeculativeDecision.None)
        assertTrue(runner.evaluatePartial("open youtube and", 1400L) is SpeculativeDecision.None)
    }

    @Test
    fun taskChainSplitsCompoundSafely() {
        val steps1 = TaskChain.splitCompoundTasks("merge resume and marksheet pdfs and email them to hr@company.com")
        assertEquals(listOf("merge resume and marksheet pdfs", "email them to hr@company.com"), steps1)

        val steps2 = TaskChain.splitCompoundTasks("set alarm 7 am, then flashlight off and close all apps")
        assertEquals(listOf("set alarm 7 am", "flashlight off", "close all apps"), steps2)

        val steps3 = TaskChain.splitCompoundTasks("remember mom birthday and anniversary")
        assertEquals(listOf("remember mom birthday and anniversary"), steps3)

        val steps4 = TaskChain.splitCompoundTasks("write email to boss@co.com saying I am sick and will rest")
        assertEquals(listOf("write email to boss@co.com saying I am sick and will rest"), steps4)
    }

    @Test
    fun safeCalcEvaluatesAccuratelyAndRejectsCode() {
        assertEquals("441", PhoneTools.safeCalc("18% of 2450"))
        assertEquals("387", PhoneTools.safeCalc("(45*8)+27"))
        assertEquals("5.5", PhoneTools.safeCalc("11 / 2"))
        assertNull(PhoneTools.safeCalc("Runtime.exec('ls')"))
    }
}
