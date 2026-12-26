package com.dasong.rokidbus.plugin.xiaomi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Glasses flow: sending, send errors, the 1,000 code point limit. */
class SendFlowTest {
    private fun confirming(text: String = "給我今天的晨報重點") = DictationFlow().apply {
        beginListening()
        onFinal(text)
    }

    @Test
    fun sendingThenSentShowsTheClock() {
        val flow = confirming()
        assertTrue(flow.onSending())
        assertEquals(DictationState.Sending("給我今天的晨報重點"), flow.state)
        assertEquals("送出中…", flow.screen().header)
        assertEquals(DictationEffect.NONE, flow.tap())
        flow.onSent("11:43:31")
        assertEquals("已送出 11:43:31", flow.screen().header)
        assertEquals(DictationEffect.CLOSE, flow.tap())
    }

    @Test
    fun mockSendSaysSoInTheAside() {
        val flow = confirming()
        flow.onSending()
        flow.onSent("11:43:31", "本機假佇列（未連網）")
        assertEquals("已送出 11:43:31", flow.screen().header)
        assertTrue(flow.screen().aside!!.startsWith("本機假佇列"))
    }

    @Test
    fun networkErrorsOfferOneResendOfTheSameText() {
        listOf(
            DictationProblem.NO_NETWORK,
            DictationProblem.TIMEOUT,
            DictationProblem.REJECTED,
            DictationProblem.CLOCK,
            DictationProblem.SERVER_ERROR,
        ).forEach { problem ->
            val flow = confirming("派工狀態")
            flow.onSending()
            assertTrue(flow.onSendFailed(problem))
            assertEquals(problem.message, flow.screen().body)
            assertEquals("點一下＝重試送出 · BACK＝離開", flow.screen().footer)
            assertEquals("派工狀態", flow.textToSend)
            assertEquals(problem.name, DictationEffect.RETRY_SEND, flow.tap())
            // The retry is the wearer's tap, never automatic; BACK leaves.
            assertTrue(flow.onSending())
            assertEquals(DictationState.Sending("派工狀態"), flow.state)
            flow.onSendFailed(problem)
            assertEquals(DictationEffect.CLOSE, flow.back())
        }
    }

    @Test
    fun rejectedReadsAsTheKeyHint() {
        val flow = confirming()
        flow.onSending()
        flow.onSendFailed(DictationProblem.REJECTED)
        assertEquals("送出被拒，請檢查密鑰設定", flow.screen().body)
    }

    @Test
    fun overTheLimitNeverReachesConfirm() {
        val flow = DictationFlow().apply { beginListening() }
        assertTrue(flow.onFinal("字".repeat(1_001)))
        assertEquals(DictationState.Failed(DictationProblem.TOO_LONG), flow.state)
        assertEquals("超過 1,000 字，請重說", flow.screen().body)
        assertEquals("點一下＝重說 · BACK＝離開", flow.screen().footer)
        assertNull(flow.textToSend)
        assertFalse(flow.onSending())
        assertEquals(DictationEffect.START_LISTENING, flow.tap())
    }

    @Test
    fun exactlyTheLimitInCodePointsIsSendable() {
        val emoji = "🙂".repeat(1_000) // 2,000 UTF-16 units, 1,000 code points
        val flow = confirming(emoji)
        assertEquals(DictationState.Confirm(emoji), flow.state)
        assertTrue(flow.onSending())
    }

    @Test
    fun serverTooLongDropsTheTextAndAsksToRedictate() {
        val flow = confirming()
        flow.onSending()
        flow.onSendFailed(DictationProblem.TOO_LONG)
        assertEquals(DictationState.Failed(DictationProblem.TOO_LONG, null), flow.state)
        assertEquals(DictationEffect.START_LISTENING, flow.tap())
    }

    @Test
    fun lateResultsAreIgnoredOutsideSending() {
        val flow = confirming()
        assertFalse(flow.onSendFailed(DictationProblem.TIMEOUT))
        assertEquals(DictationState.Confirm("給我今天的晨報重點"), flow.state)
    }

    @Test
    fun backWhileSendingLeaves() {
        val flow = confirming()
        flow.onSending()
        assertEquals(DictationEffect.CLOSE, flow.back())
    }

    @Test
    fun sendScreensFitTheReaderLimits() {
        DictationProblem.values().forEach { problem ->
            val flow = confirming()
            flow.onSending()
            flow.onSendFailed(problem)
            val screen = flow.screen()
            assertTrue(screen.footer.length <= 240)
            assertTrue(("xiaomi-" + screen.key).length <= 128)
            assertTrue(screen.header.isNotBlank())
        }
    }
}
