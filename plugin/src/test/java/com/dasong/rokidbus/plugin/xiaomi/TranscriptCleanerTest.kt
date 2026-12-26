package com.dasong.rokidbus.plugin.xiaomi

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptCleanerTest {
    @Test
    fun collapsesCumulativeChineseChain() {
        assertEquals(
            "小蜜測試台北今天會不會下雨",
            TranscriptCleaner.clean("小蜜 小蜜測試 小蜜測試台北 小蜜測試台北今天會不會下雨"),
        )
    }

    @Test
    fun collapsesChainWithRevisedLastCharacter() {
        assertEquals("明天的行程安排", TranscriptCleaner.clean("明天的形 明天的行程 明天的行程安排"))
    }

    @Test
    fun keepsOrdinaryTextAndSingleText() {
        assertEquals("提醒我 下午三點開會", TranscriptCleaner.clean("提醒我 下午三點開會"))
        assertEquals("check my calendar today", TranscriptCleaner.clean("check my calendar today"))
        assertEquals("晨報重點", TranscriptCleaner.clean("  晨報重點  "))
        assertEquals("", TranscriptCleaner.clean("   "))
    }

    @Test
    fun dropsAdjacentExactRepeats() {
        assertEquals("派工狀態", TranscriptCleaner.clean("派工狀態 派工狀態"))
    }

    @Test
    fun flowUsesCleanedFinalAndPartial() {
        val flow = DictationFlow().apply { beginListening() }
        flow.onPartial("小蜜 小蜜測試")
        assertEquals(DictationState.Listening("小蜜測試"), flow.state)
        flow.onFinal("小蜜 小蜜測試 小蜜測試台北今天會不會下雨")
        assertEquals(DictationState.Confirm("小蜜測試台北今天會不會下雨"), flow.state)
    }
}
