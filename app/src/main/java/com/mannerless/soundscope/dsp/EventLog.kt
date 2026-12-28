package com.mannerless.soundscope.dsp

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Append-only JSONL history of detected events, ported from eventlog.py.
 * One line per event, written by the watch service (what the room actually
 * did) - matches the Python version's event_record()/append().
 *
 * Records store analysis results only. They must never include personal or
 * device-specific identifiers (emails, local paths, MAC addresses, SSIDs,
 * private IPs, device models/serials). Clip paths, when present, should be
 * relative names resolved under the app's runtime files directory. */
object EventLog {
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

    fun eventRecord(source: String, ev: Event, index: Int, clipPath: String? = null): JSONObject {
        @Suppress("UNCHECKED_CAST")
        val tags = ev.metrics["tags"] as? List<Map<String, Any>>
        val best = Report.bestLabel(tags)
        val m = ev.metrics
        val o = JSONObject()
        o.put("ts", timestampFormat.format(Date()))
        o.put("source", sanitizeSource(source))
        o.put("index", index)
        o.put("start", round3(ev.start))
        o.put("end", round3(ev.end))
        o.put("duration", round3(ev.duration))
        o.put("z", round2(ev.z))
        o.put("snr_db", round2(ev.snrDb))
        o.put("band_hz", JSONArray(listOf(ev.band.first, ev.band.second)))
        o.put("label", best?.get("label"))
        o.put("confidence", tags?.firstOrNull()?.get("score")?.let { round4(it as Double) })
        o.put("distance_verdict", m["distance_verdict"])
        o.put("distance_score", m["distance_score"])
        o.put("clip", sanitizeClipPath(clipPath))
        return o
    }

    /** Keep only a relative fixture/clip name if a caller passes a filesystem path. */
    internal fun sanitizeSource(source: String): String {
        val trimmed = source.trim()
        if (trimmed.isEmpty()) return "live"
        return if (looksLikeFilesystemPath(trimmed)) File(trimmed).name.ifBlank { "live" } else trimmed
    }

    internal fun sanitizeClipPath(clipPath: String?): String? {
        if (clipPath.isNullOrBlank()) return clipPath
        return File(clipPath).name.ifBlank { null }
    }

    private fun looksLikeFilesystemPath(value: String): Boolean =
        value.startsWith("/") || value.startsWith("\\") || value.contains(":\\")

    /** Appends one JSONL line per event. Returns the number written. */
    fun append(logFile: File, source: String, events: List<Event>, clipPaths: Map<Int, String> = emptyMap()): Int {
        if (events.isEmpty()) return 0
        logFile.parentFile?.mkdirs()
        logFile.appendText(
            events.mapIndexed { i, ev -> eventRecord(source, ev, i, clipPaths[i]).toString() + "\n" }.joinToString(""),
        )
        return events.size
    }

    private fun round2(v: Double) = Math.round(v * 100.0) / 100.0
    private fun round3(v: Double) = Math.round(v * 1000.0) / 1000.0
    private fun round4(v: Double) = Math.round(v * 10000.0) / 10000.0
}
