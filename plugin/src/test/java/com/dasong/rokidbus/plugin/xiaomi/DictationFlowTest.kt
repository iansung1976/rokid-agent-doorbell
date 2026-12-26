package com.dasong.rokidbus.plugin.xiaomi

import com.anezium.rokidbus.client.plugin.NexusSdkResult
import com.anezium.rokidbus.client.plugin.NexusSpeechState
import com.anezium.rokidbus.client.plugin.NexusSpeechStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationFlowTest {
    private fun listening() = DictationFlow().apply { beginListening() }

    @Test
    fun listeningShowsThePromptAndPartials() {
        val flow = listening()
        assertEquals("小蜜聽著，說完自動停", flow.screen().header)
        assertTrue(flow.onPartial("明天"))
        assertFalse(flow.onPartial("明天"))
        assertEquals("明天", flow.screen().body)
        assertTrue(flow.onSpeechState(NexusSpeechState.PROCESSING))
        assertEquals(DictationEffect.NONE, flow.tap())
    }

    @Test
    fun finalThenCompletedConfirmsAndTapSends() {
        val flow = listening()
        assertTrue(flow.onFinal("  明天的行程  "))
        assertFalse(flow.onStopped(NexusSpeechStopReason.COMPLETED))
        assertEquals(DictationState.Confirm("明天的行程"), flow.state)
        assertEquals("明天的行程", flow.pendingText)
        assertEquals(DictationEffect.SEND, flow.tap())
        flow.onSent("11:43:30")
        assertEquals("已送出 11:43:30", flow.screen().header)
        assertEquals(DictationEffect.CLOSE, flow.tap())
    }

    @Test
    fun backOnConfirmCancelsThenTapRedictates() {
        val flow = listening()
        flow.onFinal("派工狀態")
        assertEquals(DictationEffect.RENDER, flow.back())
        assertEquals(DictationState.Cancelled, flow.state)
        assertEquals(null, flow.pendingText)
        assertEquals(DictationEffect.START_LISTENING, flow.tap())
        assertEquals(DictationEffect.CLOSE, flow.back())
    }

    @Test
    fun backWhileListeningCancelsAndCloses() {
        assertEquals(DictationEffect.CANCEL_AND_CLOSE, listening().back())
    }

    @Test
    fun completedWithoutTextIsNoSpeech() {
        val flow = listening()
        assertTrue(flow.onStopped(NexusSpeechStopReason.COMPLETED))
        assertEquals(DictationState.Failed(DictationProblem.NO_SPEECH), flow.state)
    }

    @Test
    fun stopReasonsMapToPlainProblems() {
        val expected = mapOf(
            NexusSpeechStopReason.NO_SPEECH to DictationProblem.NO_SPEECH,
            NexusSpeechStopReason.DENIED_BUSY to DictationProblem.BUSY,
            NexusSpeechStopReason.LINK_LOST to DictationProblem.LINK_LOST,
            NexusSpeechStopReason.DENIED_NO_LINK to DictationProblem.LINK_LOST,
            NexusSpeechStopReason.REVOKED to DictationProblem.NOT_GRANTED,
            NexusSpeechStopReason.DENIED_NOT_READY to DictationProblem.NOT_READY,
            NexusSpeechStopReason.ERROR to DictationProblem.ERROR,
            NexusSpeechStopReason.DENIED_START_FAILED to DictationProblem.ERROR,
            NexusSpeechStopReason.DENIED_INVALID to DictationProblem.ERROR,
        )
        expected.forEach { (reason, problem) ->
            val flow = listening()
            assertTrue(flow.onStopped(reason))
            assertEquals(reason.name, DictationState.Failed(problem), flow.state)
            // One retry per tap, never a loop.
            assertEquals(DictationEffect.START_LISTENING, flow.tap())
            assertEquals(DictationEffect.CLOSE, flow.back())
        }
    }

    @Test
    fun startDenialsMapToProblems() {
        val notGranted = listening()
        assertTrue(notGranted.onStartResult(NexusSdkResult.CAPABILITY_NOT_GRANTED))
        assertEquals(DictationState.Failed(DictationProblem.NOT_GRANTED), notGranted.state)

        val sent = listening()
        assertFalse(sent.onStartResult(NexusSdkResult.SENT))
        assertTrue(sent.state is DictationState.Listening)

        val noSession = listening()
        assertTrue(noSession.onStartResult(null))
        assertEquals(DictationState.Failed(DictationProblem.NOT_REGISTERED), noSession.state)
    }

    @Test
    fun lateCallbacksAfterConfirmAreIgnored() {
        val flow = listening()
        flow.onFinal("晨報重點")
        assertFalse(flow.onPartial("別的"))
        assertFalse(flow.onStopped(NexusSpeechStopReason.LINK_LOST))
        assertEquals(DictationState.Confirm("晨報重點"), flow.state)
    }

    @Test
    fun everyScreenFitsTheReaderLimits() {
        val flow = DictationFlow()
        val screens = buildList {
            add(flow.screen())
            flow.beginListening(); add(flow.screen())
            flow.onFinal("x".repeat(3000)); add(flow.screen())
            flow.back(); add(flow.screen())
            DictationProblem.values().forEach { flow.fail(it); add(flow.screen()) }
            flow.onSent("00:00:00"); add(flow.screen())
        }
        screens.forEach { screen ->
            assertTrue(screen.footer.length <= 240)
            assertTrue(("xiaomi-" + screen.key).length <= 128)
            assertTrue(screen.header.isNotBlank())
        }
    }
}
