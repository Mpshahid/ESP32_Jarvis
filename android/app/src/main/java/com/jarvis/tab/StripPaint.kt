package com.jarvis.tab

/**
 * Painting the sections of an RGBIC strip ("paint_colour_data", Tuya's dreamcolour strips), byte for byte as Tuya's
 * own panel builds it (tuya-panel-demo, lampLightString SmearFormater):
 *   version 00 | mode 01 colour | effect 00 | number of sections | how: 00 all, 01 these sections, 02 clear these |
 *   hue (2 bytes, 0..360) | saturation (2, 0..1000) | value (2, 0..1000) |
 *   for "these"/"clear": one byte = 0x80 + how many, then each section number (1 = first) as one byte.
 */
object StripPaint {
    fun all(count: Int, hue: Int, sat: Int, value: Int): ByteArray = head(count, 0) + hsv(hue, sat, value)

    fun sections(count: Int, which: Collection<Int>, hue: Int, sat: Int, value: Int): ByteArray =
        head(count, 1) + hsv(hue, sat, value) + list(which)

    /**
     * Many colours at once, spread evenly along the strip left to right ("combination": mode 03, type 00, then hue,
     * saturation, value for each). This strip takes up to 16 in one message (20 were refused).
     */
    fun combo(count: Int, colours: List<Triple<Int, Int, Int>>): ByteArray =
        byteArrayOf(0, 3, 0, count.coerceIn(1, 255).toByte(), 0) + colours.take(16).fold(ByteArray(0)) { a, (h, s, v) -> a + hsv(h, s, v) }

    fun clear(count: Int, which: Collection<Int>): ByteArray = head(count, 2) + hsv(0, 0, 0) + list(which)

    /** How many sections the strip says it has (from its current paint data), or null. */
    fun count(current: ByteArray?): Int? = current?.takeIf { it.size >= 4 }?.let { it[3].toInt() and 0xff }?.takeIf { it in 1..255 }

    /** "1-5, 8, 12-14" | "all" | "first half" | "second half" | "left/right half" | "middle" | "first third" ... -> section numbers. */
    fun parse(text: String, count: Int): List<Int> {
        val t = text.lowercase().trim()
        val n = count
        fun range(a: Int, b: Int) = (a.coerceIn(1, n)..b.coerceIn(1, n)).toList()
        return when {
            t.isEmpty() || t == "all" || t == "whole" || t == "everything" -> range(1, n)
            Regex("(first|left|start|beginning).*half").containsMatchIn(t) -> range(1, n / 2)
            Regex("(second|right|end|last).*half").containsMatchIn(t) -> range(n / 2 + 1, n)
            Regex("middle|centre|center").containsMatchIn(t) -> range(n / 3 + 1, n - n / 3)
            Regex("(first|left|start).*third").containsMatchIn(t) -> range(1, n / 3)
            Regex("(last|right|end).*third").containsMatchIn(t) -> range(n - n / 3 + 1, n)
            Regex("(first|left|start).*quarter").containsMatchIn(t) -> range(1, n / 4)
            Regex("(last|right|end).*quarter").containsMatchIn(t) -> range(n - n / 4 + 1, n)
            Regex("odd").containsMatchIn(t) -> (1..n step 2).toList()
            Regex("even|alternate").containsMatchIn(t) -> (2..n step 2).toList()
            else -> t.split(Regex("""[,;]|\band\b""")).flatMap { part ->
                val m = Regex("""(\d+)\s*(?:-|to|\.\.)\s*(\d+)""").find(part)
                if (m != null) range(minOf(m.groupValues[1].toInt(), m.groupValues[2].toInt()), maxOf(m.groupValues[1].toInt(), m.groupValues[2].toInt()))
                else Regex("""\d+""").findAll(part).map { it.value.toInt() }.filter { it in 1..n }.toList()
            }
        }.distinct().sorted()
    }

    private fun head(count: Int, how: Int) = byteArrayOf(0, 1, 0, count.coerceIn(1, 255).toByte(), how.toByte())
    private fun hsv(h: Int, s: Int, v: Int) = u16(h.coerceIn(0, 360)) + u16(s.coerceIn(0, 1000)) + u16(v.coerceIn(0, 1000))
    private fun u16(n: Int) = byteArrayOf((n shr 8).toByte(), n.toByte())
    private fun list(which: Collection<Int>): ByteArray {
        val w = which.distinct().take(127)
        return byteArrayOf((0x80 or w.size).toByte()) + ByteArray(w.size) { w[it].toByte() }
    }
}
