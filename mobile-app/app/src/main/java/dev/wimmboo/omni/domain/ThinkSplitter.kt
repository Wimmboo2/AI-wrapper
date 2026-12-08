package dev.wimmboo.omni.domain

/**
 * Exact 1:1 port of the incremental inline reasoning / Harmony channel splitter
 * from index.html (makeThinkSplitter, feedThinkSplitter, flushThinkSplitter).
 */
class ThinkSplitter(presumeOpen: Boolean = false) {
    var buf: String = ""
    var inThink: Boolean = presumeOpen
    var sawOpen: Boolean = false
    var reclaimed: Boolean = false
    val presumed: Boolean = presumeOpen
    var everClosed: Boolean = false
    var harmony: Boolean = false
    var hState: String = "idle"
    var hChannel: String = ""
    var hSpec: String = ""

    data class FeedResult(
        val text: String,
        val think: String,
        val closed: Boolean,
        val reclaim: Boolean,
    )

    data class FlushResult(
        val text: String,
        val think: String,
        val unpresume: Boolean,
    )

    private data class MatchedTag(val kind: Int, val idx: Int, val len: Int, val norm: String)

    fun isInThought(): Boolean =
        inThink ||
            (presumed && !everClosed) ||
            (harmony && hState == "message" && hChannel.isNotEmpty() && hChannel != "final")

    fun feed(chunk: String): FeedResult {
        if (chunk.isEmpty() && buf.isEmpty()) return EMPTY_FEED_RESULT

        // Fast path: 95%+ of streamed chunks contain no tag opener (<, [, ◁) and
        // have no buffered dangling prefix, so no tag match or holdback is possible.
        if (buf.isEmpty() && !hasOpener(chunk)) {
            if (harmony) {
                return when (hState) {
                    "message" -> if (hChannel == "final") {
                        FeedResult(text = chunk, think = "", closed = false, reclaim = false)
                    } else {
                        FeedResult(text = "", think = chunk, closed = false, reclaim = false)
                    }
                    "channel" -> {
                        hSpec += chunk
                        EMPTY_FEED_RESULT
                    }
                    else -> EMPTY_FEED_RESULT
                }
            }
            return if (!inThink) {
                FeedResult(text = chunk, think = "", closed = false, reclaim = false)
            } else {
                FeedResult(text = "", think = chunk, closed = false, reclaim = false)
            }
        }

        buf = if (buf.isEmpty()) chunk else buf + chunk
        val text = StringBuilder()
        val think = StringBuilder()
        var closed = false
        var reclaim = false

        while (buf.isNotEmpty()) {
            if (!hasOpener(buf)) {
                if (harmony) {
                    if (hState == "message") {
                        if (hChannel == "final") text.append(buf) else think.append(buf)
                    } else if (hState == "channel") {
                        hSpec += buf
                    }
                } else if (!inThink) {
                    text.append(buf)
                } else {
                    think.append(buf)
                }
                buf = ""
                break
            }

            if (harmony) {
                val hm = findHarmonyTag(buf)
                val upto = hm?.idx ?: (buf.length - danglingTagLen(buf, HARMONY_TAGS))
                if (upto > 0) {
                    if (hState == "message") {
                        if (hChannel == "final") text.append(buf, 0, upto) else think.append(buf, 0, upto)
                    } else if (hState == "channel") {
                        hSpec += buf.substring(0, upto)
                    }
                }
                buf = buf.substring(upto)
                if (hm == null) break
                buf = buf.substring(hm.len)
                when (hm.norm) {
                    "<|channel|>" -> {
                        hState = "channel"
                        hSpec = ""
                    }
                    "<|message|>" -> {
                        hChannel = hSpec.trimStart().split(HARMONY_CHANNEL_SPLIT_RE, limit = 2).firstOrNull().orEmpty().lowercase()
                        hState = "message"
                    }
                    "<|start|>" -> {
                        hState = "header"
                    }
                    "<|end|>", "<|return|>", "<|call|>" -> {
                        if (hState == "message" && hChannel != "final") {
                            everClosed = true
                            closed = true
                        }
                        hState = "idle"
                        hChannel = ""
                    }
                }
                continue
            }

            if (!inThink) {
                val checkOrphan = !sawOpen && !reclaimed
                val first = findEarliestOutsideThink(buf, checkOrphan)
                if (first != null) {
                    if (first.idx > 0) text.append(buf, 0, first.idx)
                    if (first.kind == KIND_HARMONY) {
                        buf = buf.substring(first.idx)
                        harmony = true
                        continue
                    }
                    buf = buf.substring(first.idx + first.len)
                    when (first.kind) {
                        KIND_DROP -> continue
                        KIND_OPEN -> {
                            inThink = true
                            sawOpen = true
                            continue
                        }
                        KIND_ORPHAN -> {
                            think.append(text)
                            text.setLength(0)
                            reclaimed = true
                            everClosed = true
                            reclaim = true
                            closed = true
                            continue
                        }
                    }
                }
                val candidates = if (checkOrphan) OPEN_CANDIDATES_WITH_ORPHAN else OPEN_CANDIDATES_NO_ORPHAN
                val holdOpen = danglingTagLen(buf, candidates)
                val emitLen = buf.length - holdOpen
                if (emitLen > 0) text.append(buf, 0, emitLen)
                buf = if (holdOpen == 0) "" else buf.substring(emitLen)
                break
            }

            val firstIn = findEarliestInsideThink(buf)
            if (firstIn != null) {
                if (firstIn.idx > 0) think.append(buf, 0, firstIn.idx)
                if (firstIn.kind == KIND_HARMONY) {
                    buf = buf.substring(firstIn.idx)
                    harmony = true
                    inThink = false
                    continue
                }
                buf = buf.substring(firstIn.idx + firstIn.len)
                if (firstIn.kind == KIND_DROP) continue
                inThink = false
                everClosed = true
                closed = true
                continue
            }
            val holdClose = danglingTagLen(buf, CLOSE_CANDIDATES)
            val emitLen = buf.length - holdClose
            if (emitLen > 0) think.append(buf, 0, emitLen)
            buf = if (holdClose == 0) "" else buf.substring(emitLen)
            break
        }

        return FeedResult(
            text = if (text.isEmpty()) "" else text.toString(),
            think = if (think.isEmpty()) "" else think.toString(),
            closed = closed,
            reclaim = reclaim,
        )
    }

    fun flush(): FlushResult {
        val rest = buf
        buf = ""
        if (harmony) {
            return if (hState == "message") {
                if (hChannel == "final") FlushResult(rest, "", false) else FlushResult("", rest, false)
            } else {
                FlushResult("", "", false)
            }
        }
        if (presumed && !everClosed) {
            return FlushResult(rest, "", true)
        }
        if (rest.isEmpty()) return FlushResult("", "", false)
        return if (inThink) FlushResult("", rest, false) else FlushResult(rest, "", false)
    }

    companion object {
        private const val KIND_HARMONY = 1
        private const val KIND_DROP = 2
        private const val KIND_OPEN = 3
        private const val KIND_ORPHAN = 4
        private const val KIND_CLOSE = 5

        private val EMPTY_FEED_RESULT = FeedResult(text = "", think = "", closed = false, reclaim = false)

        private val THINK_OPEN_TAGS = listOf(
            "<think>", "<thinking>", "<reason>", "<reasoning>", "<thought>",
            "<seed:think>", "[think]", "<|start_thinking|>", "\u25c1think\u25b7",
        )
        private val THINK_CLOSE_TAGS = listOf(
            "</think>", "</thinking>", "</reason>", "</reasoning>", "</thought>",
            "</seed:think>", "[/think]", "<|end_thinking|>", "\u25c1/think\u25b7",
        )
        private val THINK_DROP_TAGS = listOf(
            "<|start_response|>", "<|end_response|>",
            "<seed:cot_budget_reflect>", "</seed:cot_budget_reflect>",
        )
        private val HARMONY_TAGS = listOf(
            "<|channel|>", "<|message|>", "<|start|>", "<|end|>", "<|return|>",
            "<|call|>", "<|constrain|>",
        )

        private val THINK_OPEN_SET = THINK_OPEN_TAGS.toHashSet()
        private val THINK_CLOSE_SET = THINK_CLOSE_TAGS.toHashSet()
        private val THINK_DROP_SET = THINK_DROP_TAGS.toHashSet()
        private val HARMONY_SET = HARMONY_TAGS.toHashSet()

        private val OPEN_CANDIDATES_WITH_ORPHAN = THINK_OPEN_TAGS + THINK_CLOSE_TAGS + THINK_DROP_TAGS + HARMONY_TAGS
        private val OPEN_CANDIDATES_NO_ORPHAN = THINK_OPEN_TAGS + THINK_DROP_TAGS + HARMONY_TAGS
        private val CLOSE_CANDIDATES = THINK_CLOSE_TAGS + THINK_DROP_TAGS + HARMONY_TAGS

        private val TAG_SCAN_RE = Regex(
            "<\\|[a-zA-Z_]+\\|>|<\\s*/?\\s*[a-zA-Z][\\w:.-]*\\s*>|\\[\\s*/?\\s*[A-Za-z_]+\\s*\\]|\u25c1\\s*/?\\s*[a-zA-Z]+\\s*\u25b7",
        )
        private val HARMONY_CHANNEL_SPLIT_RE = Regex("[\\s<]")
        private val MARKER_OPENERS = charArrayOf('<', '[', '\u25c1')
        private val MARKER_CLOSERS = charArrayOf('>', ']', '\u25b7')

        private fun hasOpener(s: String): Boolean {
            for (i in 0 until s.length) {
                val c = s[i]
                if (c == '<' || c == '[' || c == '\u25c1') return true
            }
            return false
        }

        private fun normalizeTag(raw: String): String {
            var needsWork = false
            for (i in 0 until raw.length) {
                val c = raw[i]
                if (c.isWhitespace() || c in 'A'..'Z') {
                    needsWork = true
                    break
                }
            }
            if (!needsWork) return raw
            val sb = StringBuilder(raw.length)
            for (i in 0 until raw.length) {
                val c = raw[i]
                if (!c.isWhitespace()) {
                    sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
                }
            }
            return sb.toString()
        }

        private fun findHarmonyTag(hay: String): MatchedTag? {
            for (m in TAG_SCAN_RE.findAll(hay)) {
                val norm = normalizeTag(m.value)
                if (norm in HARMONY_SET) {
                    return MatchedTag(KIND_HARMONY, m.range.first, m.value.length, norm)
                }
            }
            return null
        }

        private fun findEarliestOutsideThink(hay: String, checkOrphan: Boolean): MatchedTag? {
            for (m in TAG_SCAN_RE.findAll(hay)) {
                val norm = normalizeTag(m.value)
                val kind = when {
                    norm in HARMONY_SET -> KIND_HARMONY
                    norm in THINK_DROP_SET -> KIND_DROP
                    norm in THINK_OPEN_SET -> KIND_OPEN
                    checkOrphan && norm in THINK_CLOSE_SET -> KIND_ORPHAN
                    else -> 0
                }
                if (kind != 0) {
                    return MatchedTag(kind, m.range.first, m.value.length, norm)
                }
            }
            return null
        }

        private fun findEarliestInsideThink(hay: String): MatchedTag? {
            for (m in TAG_SCAN_RE.findAll(hay)) {
                val norm = normalizeTag(m.value)
                val kind = when {
                    norm in HARMONY_SET -> KIND_HARMONY
                    norm in THINK_DROP_SET -> KIND_DROP
                    norm in THINK_CLOSE_SET -> KIND_CLOSE
                    else -> 0
                }
                if (kind != 0) {
                    return MatchedTag(kind, m.range.first, m.value.length, norm)
                }
            }
            return null
        }

        private fun danglingTagLen(s: String, tags: List<String>): Int {
            var start = -1
            for (opener in MARKER_OPENERS) {
                val p = s.lastIndexOf(opener)
                if (p > start) start = p
            }
            if (start == -1) return 0
            for (i in start until s.length) {
                val c = s[i]
                for (closer in MARKER_CLOSERS) {
                    if (c == closer) return 0
                }
            }
            val norm = normalizeTag(s.substring(start))
            for (tag in tags) {
                if (tag.startsWith(norm)) return s.length - start
            }
            return 0
        }
    }
}
