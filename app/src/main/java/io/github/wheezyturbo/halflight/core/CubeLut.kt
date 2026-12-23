package io.github.wheezyturbo.halflight.core

import java.util.Locale

/** A 3D LUT in memory. Values run red fastest, then green, then blue, as in a .cube file. */
class CubeLut(val title: String, val size: Int, val data: FloatArray) {
    init {
        require(data.size == size * size * size * 3) { "LUT data does not match its size" }
    }

    fun toCube(): String {
        val sb = StringBuilder(data.size * 9)
        sb.append("TITLE \"").append(title).append("\"\nLUT_3D_SIZE ").append(size)
            .append("\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n")
        var i = 0
        while (i < data.size) {
            sb.append(String.format(Locale.ROOT, "%.6f %.6f %.6f\n", data[i], data[i + 1], data[i + 2]))
            i += 3
        }
        return sb.toString()
    }

    fun sample(r: Float, g: Float, b: Float): FloatArray {
        fun split(v: Float): Pair<Int, Float> {
            val x = v.coerceIn(0f, 1f) * (size - 1)
            val i = x.toInt().coerceAtMost(size - 2)
            return i to x - i
        }
        val (ri, rf) = split(r)
        val (gi, gf) = split(g)
        val (bi, bf) = split(b)
        val out = FloatArray(3)
        for (c in 0..7) {
            val dr = c and 1
            val dg = (c shr 1) and 1
            val db = (c shr 2) and 1
            val w = (if (dr == 1) rf else 1 - rf) * (if (dg == 1) gf else 1 - gf) * (if (db == 1) bf else 1 - bf)
            val at = ((bi + db) * size * size + (gi + dg) * size + ri + dr) * 3
            for (k in 0..2) out[k] += w * data[at + k]
        }
        return out
    }

    companion object {
        /** Reads a .cube file. Throws IllegalArgumentException with a plain reason if it can't. */
        fun parse(text: String): CubeLut {
            var title = "Imported LUT"
            var size = 0
            var lo = floatArrayOf(0f, 0f, 0f)
            var hi = floatArrayOf(1f, 1f, 1f)
            var values = FloatArray(0)
            var n = 0
            for (raw in text.lineSequence()) {
                val line = raw.substringBefore('#').trim().trimStart('\uFEFF')
                if (line.isEmpty()) continue
                val key = line.substringBefore(' ').substringBefore('\t').uppercase(Locale.ROOT)
                when {
                    key == "TITLE" -> title = line.substring(5).trim().trim('"').take(60).ifEmpty { title }
                    key == "LUT_1D_SIZE" -> throw IllegalArgumentException("This is a 1D LUT. Halflight needs a 3D one.")
                    key == "LUT_3D_SIZE" -> {
                        size = line.split(WS).getOrNull(1)?.toIntOrNull() ?: 0
                        require(size in 2..65) { "This LUT's size isn't one Halflight can use (2 to 65)." }
                        values = FloatArray(size * size * size * 3)
                    }
                    key == "DOMAIN_MIN" -> lo = triple(line.substring(10))
                    key == "DOMAIN_MAX" -> hi = triple(line.substring(10))
                    key[0].isLetter() -> Unit
                    else -> {
                        require(size > 0) { "This file has no LUT size line, so it isn't a 3D LUT." }
                        val t = triple(line)
                        require(n + 3 <= values.size) { "This LUT has more rows than its size says." }
                        values[n++] = t[0]; values[n++] = t[1]; values[n++] = t[2]
                    }
                }
            }
            require(size > 0) { "This file isn't a 3D LUT." }
            require(n == values.size) { "This LUT is cut short." }
            require(lo.all { it == 0f } && hi.all { it == 1f }) { "This LUT uses an input range Halflight can't read." }
            return CubeLut(title, size, values)
        }

        private val WS = Regex("\\s+")
        private fun triple(s: String): FloatArray {
            val p = s.trim().split(WS)
            require(p.size >= 3) { "A line in this LUT can't be read." }
            return FloatArray(3) {
                val v = p[it].toFloatOrNull()
                require(v != null && v.isFinite()) { "A line in this LUT can't be read." }
                v
            }
        }
    }
}
