package dev.kifranei.spotifyplus.lyrics

import dev.kifranei.spotifyplus.util.SpotifyPlusLog

/**
 * Simplified/Traditional Chinese conversion via the system ICU transliterator (android.icu, zero bundled size).
 *
 * color-lyrics serves a single generic "zh" translation block regardless of which Chinese script the user picked;
 * Spotify's own client converts script locally — this mirrors that for the Lyricon bridge. ICU transliteration is
 * idempotent for text already in the target script, so no source-script detection is needed.
 */
object HanScript {
    enum class Target { SIMPLIFIED, TRADITIONAL }

    private var simp: android.icu.text.Transliterator? = null
    private var trad: android.icu.text.Transliterator? = null
    @Volatile private var probed = false
    @Volatile var available = false
        private set

    /** Lazily probes the transliterator ids (canonical Hans/Hant plus the long alias some ICU builds use). */
    private fun probe() {
        if (probed) return
        synchronized(this) {
            if (probed) return
            fun firstOf(ids: List<String>) = ids.firstNotNullOfOrNull { id ->
                runCatching { android.icu.text.Transliterator.getInstance(id) }.getOrNull()
            }
            simp = firstOf(listOf("Hant-Hans", "Traditional-Simplified"))
            trad = firstOf(listOf("Hans-Hant", "Simplified-Traditional"))
            available = simp != null && trad != null
            probed = true
            SpotifyPlusLog.i("HanScript: icu transliterator available=$available")
        }
    }

    /** Converts [text] toward the target script; returns the input unchanged when ICU is unavailable. */
    fun convert(text: String, target: Target): String {
        if (text.isEmpty()) return text
        probe()
        val t = (if (target == Target.SIMPLIFIED) simp else trad) ?: return text
        return runCatching { t.transliterate(text) }.getOrDefault(text)
    }
}
