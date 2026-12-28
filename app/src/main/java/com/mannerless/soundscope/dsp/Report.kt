package com.mannerless.soundscope.dsp

/** Ported from report.py's best_label(): the single gate every output
 * surface (notification, event log, future UI) must go through - a
 * low-confidence guess must never look like an identification. */
object Report {
    const val MIN_TAG_SCORE = 0.10

    @Suppress("UNCHECKED_CAST")
    fun bestLabel(tags: List<Map<String, Any>>?): Map<String, Any>? {
        if (tags.isNullOrEmpty()) return null
        val score = tags[0]["score"] as? Double ?: return null
        return if (score >= MIN_TAG_SCORE) tags[0] else null
    }
}
