package com.example.data

import java.util.Locale

object SubtitleFormatter {

    private val ARABIC_REGEX = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")
    private val TIME_RANGE_REGEX = Regex(
        "(\\d{1,2}:\\d{2}(?::\\d{2})?[.,]\\d{1,3})\\s*-->\\s*(\\d{1,2}:\\d{2}(?::\\d{2})?[.,]\\d{1,3})"
    )

    fun formatSrtTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }

    fun formatVttTimestamp(ms: Long): String = formatSrtTimestamp(ms).replace(',', '.')

    fun formatShortTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalMinutes = safe / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        return String.format(Locale.US, "%02d:%02d", totalMinutes, seconds)
    }

    fun formatTimeRangeDisplay(startMs: Long, endMs: Long): String =
        "${formatShortTimestamp(startMs)} — ${formatShortTimestamp(endMs)}"

    fun parseTimestampMs(raw: String): Long? {
        val cleaned = raw.trim().replace(',', '.')
        if (cleaned.isEmpty()) return null
        val mainAndMillis = cleaned.split('.')
        val timeParts = mainAndMillis[0].split(':')
        val millis = if (mainAndMillis.size == 2) {
            mainAndMillis[1].padEnd(3, '0').take(3).toLongOrNull() ?: return null
        } else 0L

        return when (timeParts.size) {
            2 -> {
                val min = timeParts[0].toLongOrNull() ?: return null
                val sec = timeParts[1].toLongOrNull() ?: return null
                if (sec >= 60) return null
                (min * 60_000L) + (sec * 1_000L) + millis
            }
            3 -> {
                val hr = timeParts[0].toLongOrNull() ?: return null
                val min = timeParts[1].toLongOrNull() ?: return null
                val sec = timeParts[2].toLongOrNull() ?: return null
                if (min >= 60 || sec >= 60) return null
                (hr * 3_600_000L) + (min * 60_000L) + (sec * 1_000L) + millis
            }
            else -> null
        }
    }

    fun buildExportContent(
        cues: List<SubtitleCueEntity>,
        format: ExportFormat,
        filter: LanguageFilter,
    ): String {
        val body = cues.mapIndexed { idx, cue ->
            val textLines = when (filter) {
                LanguageFilter.UZ -> cue.uzText.trim()
                LanguageFilter.AR -> cue.arText.trim()
                LanguageFilter.BOTH -> {
                    val parts = listOf(cue.uzText.trim(), cue.arText.trim()).filter { it.isNotEmpty() }
                    parts.joinToString("\n")
                }
            }
            when (format) {
                ExportFormat.SRT -> {
                    "${idx + 1}\n${formatSrtTimestamp(cue.startMs)} --> ${formatSrtTimestamp(cue.endMs)}\n$textLines"
                }
                ExportFormat.VTT -> {
                    "${formatVttTimestamp(cue.startMs)} --> ${formatVttTimestamp(cue.endMs)}\n$textLines"
                }
                ExportFormat.TXT -> {
                    "[${formatShortTimestamp(cue.startMs)}] $textLines"
                }
            }
        }.joinToString("\n\n")

        return if (format == ExportFormat.VTT) {
            if (body.isEmpty()) "WEBVTT" else "WEBVTT\n\n$body"
        } else {
            body
        }
    }

    fun containsArabic(text: String): Boolean = ARABIC_REGEX.containsMatchIn(text)

    data class ParsedCue(
        val startMs: Long,
        val endMs: Long,
        val uzText: String,
        val arText: String,
    )

    fun parseImportedText(rawContent: String): List<ParsedCue> {
        val normalized = rawContent
            .replace("\uFEFF", "")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (normalized.isEmpty()) return emptyList()

        // Try SRT / VTT block parsing first
        val blocks = normalized
            .removePrefix("WEBVTT")
            .trim()
            .split(Regex("\\n\\s*\\n+"))

        val parsedTimed = mutableListOf<ParsedCue>()
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val timeLineIndex = lines.indexOfFirst { TIME_RANGE_REGEX.containsMatchIn(it) }
            if (timeLineIndex >= 0) {
                val match = TIME_RANGE_REGEX.find(lines[timeLineIndex]) ?: continue
                val startMs = parseTimestampMs(match.groupValues[1]) ?: continue
                val endMs = parseTimestampMs(match.groupValues[2]) ?: (startMs + 5_000L)
                val textLines = lines.drop(timeLineIndex + 1)
                val (uzLines, arLines) = textLines.partition { !containsArabic(it) }
                parsedTimed.add(
                    ParsedCue(
                        startMs = startMs,
                        endMs = if (endMs > startMs) endMs else startMs + 3_000L,
                        uzText = uzLines.joinToString(" ").trim(),
                        arText = arLines.joinToString(" ").trim(),
                    )
                )
            }
        }
        if (parsedTimed.isNotEmpty()) return parsedTimed

        // Fallback: plain TXT lines -> create sequential 8-second cues
        val textLines = normalized.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return textLines.mapIndexed { idx, line ->
            val stripped = line.replace(Regex("^\\[\\d{1,2}:\\d{2}(?::\\d{2})?]\\s*"), "")
            val start = idx * 8_000L
            val end = start + 7_500L
            if (containsArabic(stripped)) {
                ParsedCue(startMs = start, endMs = end, uzText = "", arText = stripped)
            } else {
                ParsedCue(startMs = start, endMs = end, uzText = stripped, arText = "")
            }
        }
    }

    fun sanitizeFileName(title: String, format: ExportFormat): String {
        val base = title
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(40)
            .ifEmpty { "subtube_subtitles" }
        return "${base}.${format.extension}"
    }
}
