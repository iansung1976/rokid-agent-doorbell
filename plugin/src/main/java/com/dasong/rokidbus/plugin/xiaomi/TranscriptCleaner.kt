package com.dasong.rokidbus.plugin.xiaomi

/**
 * Collapses cumulative-partial chains such as "小蜜 小蜜測試 小蜜測試台北今天會不會下雨"
 * into the last, most complete piece ("小蜜測試台北今天會不會下雨").
 *
 * Why: the Nexus hub's on-device recognizer merges partial windows by whitespace words.
 * Chinese has no spaces, so each growing partial looks like a new "word" and the hub joins
 * them with spaces, and that joined string can come back as the final transcript.
 *
 * Rule: split on whitespace; drop a piece when the next piece starts with it, or starts
 * with it minus its last character (recognizers often revise the newest character).
 * Pieces that are not prefixes of their neighbour (normal English words, real phrases)
 * are kept, so ordinary multi-word text passes through unchanged.
 */
internal object TranscriptCleaner {
    private val WHITESPACE = Regex("\\s+")

    fun clean(text: String): String {
        val pieces = text.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        if (pieces.size < 2) return text.trim()
        val kept = ArrayList<String>(pieces.size)
        for (i in pieces.indices) {
            val current = pieces[i]
            val next = pieces.getOrNull(i + 1)
            if (next != null && supersedes(next, current)) continue
            kept.add(current)
        }
        // A later piece can also repeat an already kept piece verbatim; drop exact repeats
        // that directly follow each other.
        val deduped = ArrayList<String>(kept.size)
        for (piece in kept) if (deduped.lastOrNull() != piece) deduped.add(piece)
        return deduped.joinToString(" ")
    }

    private fun supersedes(next: String, current: String): Boolean {
        if (next.length <= current.length) return false
        if (next.startsWith(current)) return true
        val cps = current.codePointCount(0, current.length)
        if (cps >= 2) {
            val cut = current.offsetByCodePoints(0, cps - 1)
            if (next.startsWith(current.substring(0, cut))) return true
        }
        return false
    }
}
