package io.github.wheezyturbo.halflight.core

/** What a newer version says about itself, in the update.txt that sits beside it. */
data class UpdateNote(val code: Long, val name: String, val file: String, val size: Long, val sha256: String, val minSdk: Int, val notes: String) {
    companion object {
        const val MOST_TEXT = 8_000
        private const val MOST_BYTES = 80_000_000L

        /** Reads "key=value" lines and refuses anything odd. Unknown keys are left alone, for later versions. */
        fun parse(text: String): UpdateNote {
            require(text.length <= MOST_TEXT) { "The update note is too long." }
            val v = text.lines().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.take(it).trim() to l.substring(it + 1).trim() } }.toMap()
            fun need(k: String, shape: String) = requireNotNull(v[k]?.takeIf { Regex(shape).matches(it) }) { "The update note has no usable $k." }
            val n = UpdateNote(
                need("code", "[0-9]{1,9}").toLong(), need("name", "[0-9A-Za-z][0-9A-Za-z.-]{0,30}"),
                // A plain file name, so a note can never point anywhere but its own release.
                need("file", "[0-9A-Za-z][0-9A-Za-z._-]{0,80}\\.apk"), need("size", "[0-9]{1,9}").toLong(),
                need("sha256", "[0-9a-f]{64}"), need("min", "[0-9]{1,3}").toInt(),
                v["notes"].orEmpty().filter { !it.isISOControl() }.take(400),
            )
            require(".." !in n.file && ".." !in n.name) { "The update note has no usable file." }
            require(n.size in 1..MOST_BYTES) { "The update note has no usable size." }
            return n
        }
    }
}
