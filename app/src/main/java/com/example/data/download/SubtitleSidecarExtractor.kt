package com.example.data.download

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale

/**
 * 1.0.70: Persian subtitle sidecar for downloads.
 *
 * The problem (Amin, 2026-12-05, with screenshots): a downloaded animex
 * .mkv carries dozens of embedded subtitle tracks — 38 in the Fool
 * Night S01E01 file that was probed live — ALL titled "Animex", with no
 * language tag on any of them except the last one. MX Player lists them
 * all as "Animex", so the Persian track cannot be found among them.
 *
 * The fix is a sidecar, not a remux: the Persian track is read out of
 * the finished file and written next to it as "<video stem>.srt" — the
 * SAME stem as the video, only the extension differs, so every player
 * (MX Player included) attaches it automatically when the file is
 * opened from a file manager. No ffmpeg, no new native dependency: the
 * reading is done with android.media.MediaExtractor (minSdk 24) and
 * the writing is plain SRT text.
 *
 * How the Persian track is found (in order):
 * 1. Language tag: a track tagged "per" / "fas" / "fa" wins at once.
 *    (The Fool Night file's Persian track, stream 40, is tagged "per".)
 * 2. Content scoring: the first cues of each untagged track are scored
 *    for Persian — Persian-only letters (pe, che, zhe, gaf), Persian
 *    marker words, and the "Animex" intro card. The scorer was validated
 *    against the real Fool Night file: the Persian track scores 37, all
 *    37 other tracks score 0 — including the Arabic track, which shares
 *    the Arabic script but has no Persian-only letter and no Persian
 *    marker word.
 *
 * Extraction never fails a download: every public function here returns
 * null on any failure and the caller keeps the finished file as-is.
 * HLS outputs are never extracted (their subtitles live inside the
 * segments); a separate subtitle URL is downloaded instead, when the
 * download carries one.
 *
 * No backslash literal appears anywhere in this file on purpose: the
 * backslash character is spelled as a numeric char (0x5C) so the file
 * cannot be mangled by an editor that doubles backslashes.
 */

/** One subtitle cue: start/end in ms and the plain display text. */
data class SubtitleCue(
  val startMs: Long,
  val endMs: Long,
  val text: String,
)

/** Score of one track's sampled cues for "is this Persian". */
data class PersianScore(
  val score: Int,
  val specificLetters: Int,
  val markerWords: Int,
  val hasAnimexMarker: Boolean,
)

/** Backslash, spelled numerically so the source holds no backslash byte. */
private val BACKSLASH: Char = 0x5C.toChar()

/** Newline, spelled numerically for the same reason. */
private val NEWLINE_CHAR: Char = 0x0A.toChar()

/** Persian-only letters: they do not exist in Arabic. */
private val PERSIAN_SPECIFIC_LETTERS = setOf('پ', 'چ', 'ژ', 'گ')

/**
 * Whole-word Persian markers. Tokenised on non-letters, so a marker only
 * counts as a word of its own — "است" inside an Arabic word does not
 * count, and "می" as a substring of an Arabic word does not count.
 */
private val PERSIAN_MARKER_WORDS =
  setOf(
    "این", "است", "برای", "چیه", "چرا", "چطور", "دیگه", "اگه", "بگو",
    "باشه", "یعنی", "خیلی", "همین", "همون", "اینجا", "اونجا", "دارم",
    "میخوام", "میشه", "نمی", "میگم", "میکنم", "نمیخوام", "چطوری",
    "کجاست", "داریم", "میخوای", "بگیر", "میشم", "میگی", "میگه", "میخواد",
  )

/** A track is Persian when it scores at least this much. */
private const val PERSIAN_SCORE_THRESHOLD = 15

/** Points per Persian-only letter (capped at 10 letters). */
private const val POINTS_PER_SPECIFIC_LETTER = 5

/** Points per Persian marker word (capped at 10 words). */
private const val POINTS_PER_MARKER_WORD = 4

/** Points for the "Animex" intro card. */
private const val POINTS_ANIMEX_MARKER = 15

/** How many first cues of a track are sampled for scoring. */
private const val MAX_SAMPLE_CUES = 8

/** Sampling stops at this much media time (2 minutes). */
private const val SAMPLE_WINDOW_US = 120_000_000L

/** Upper bound on cues read out of one track (an episode rarely tops 1500). */
private const val MAX_TOTAL_CUES = 5000

/** Display length of the last cue, which has no following cue to end it. */
private const val LAST_CUE_DURATION_MS = 4000L

/**
 * fix257: longest a cue may stay on screen. A cue ends at the
 * next cue's start, but across a long pause (scene change,
 * opening, silence) that left one line stuck for tens of
 * seconds; the end is now min(next start, start + this cap).
 * 7s keeps genuinely long dialogue lines whole while cutting
 * the stuck-across-a-pause case.
 */
private const val MAX_CUE_DURATION_MS = 7000L

/** Track MIME types whose samples are plain subtitle text. */
private val SUBTITLE_MIME_TYPES =
  setOf("text/x-subrip", "text/x-ssa", "text/vtt", "application/x-subrip")

/** The sidecar for [video]: same stem, only the extension differs. */
fun sidecarFileFor(video: File, extension: String): File {
  val parent = video.parentFile ?: File(".")
  return File(parent, "${video.nameWithoutExtension}.$extension")
}

/** The Persian sidecar for [video]: "<stem>.srt" next to the video. */
fun persianSidecarFileFor(video: File): File = sidecarFileFor(video, "srt")

/**
 * Strips subtitle styling from one cue's text, in a single pass:
 * ASS overrides "{...}", HTML tags "<...>", the ASS hard-space
 * (backslash followed by h, a space) and ASS line breaks (backslash
 * followed by N or n, a newline). Anything else is kept as-is.
 * Never throws.
 */
fun stripSubtitleTags(text: String): String {
  val out = StringBuilder(text.length)
  var i = 0
  while (i < text.length) {
    val c = text[i]
    when {
      c == '{' -> {
        val end = text.indexOf('}', i)
        i = if (end == -1) text.length else end + 1
      }
      c == '<' -> {
        val end = text.indexOf('>', i)
        i = if (end == -1) text.length else end + 1
      }
      c == BACKSLASH && i + 1 < text.length &&
        (text[i + 1] == 'N' || text[i + 1] == 'n') -> {
        out.append(NEWLINE_CHAR)
        i += 2
      }
      c == BACKSLASH && i + 1 < text.length && text[i + 1] == 'h' -> {
        out.append(' ')
        i += 2
      }
      else -> {
        out.append(c)
        i++
      }
    }
  }
  return out.toString().trim()
}

/** Splits text into letter/digit tokens for marker-word matching. */
private fun tokenize(text: String): List<String> {
  val tokens = ArrayList<String>()
  val current = StringBuilder()
  for (ch in text) {
    if (ch.isLetterOrDigit()) {
      current.append(ch)
    } else if (current.isNotEmpty()) {
      tokens.add(current.toString())
      current.clear()
    }
  }
  if (current.isNotEmpty()) tokens.add(current.toString())
  return tokens
}

/**
 * Scores sampled cue texts for Persian, exactly as validated against
 * the real Fool Night file (Persian track 37, every other track 0).
 * Pure function: no I/O, no Android framework — unit-testable.
 */
fun scorePersianText(sampleTexts: List<String>): PersianScore {
  val sampled = sampleTexts.take(MAX_SAMPLE_CUES)
  val cleaned = sampled.joinToString(NEWLINE_CHAR.toString()) { stripSubtitleTags(it) }
  var specific = 0
  for (ch in cleaned) {
    if (ch in PERSIAN_SPECIFIC_LETTERS) specific++
  }
  var markers = 0
  for (token in tokenize(cleaned)) {
    if (token in PERSIAN_MARKER_WORDS) markers++
  }
  val hasAnimex = cleaned.contains("انیمکس")
  val score =
    POINTS_PER_SPECIFIC_LETTER * minOf(specific, 10) +
      POINTS_PER_MARKER_WORD * minOf(markers, 10) +
      if (hasAnimex) POINTS_ANIMEX_MARKER else 0
  return PersianScore(
    score = score,
    specificLetters = specific,
    markerWords = markers,
    hasAnimexMarker = hasAnimex,
  )
}

/** True for a Persian language tag ("per" / "fas" / "fa", with suffixes). */
fun isPersianLanguageTag(language: String?): Boolean {
  val lang = language?.lowercase().orEmpty()
  return lang == "per" || lang == "fas" || lang == "fa" ||
    lang.startsWith("per-") || lang.startsWith("fas-") || lang.startsWith("fa-")
}

/**
 * True when sampled cue texts are Persian: a Persian language tag wins
 * at once, otherwise the content score must clear the threshold with
 * at least one Persian-only letter, or at least two Persian marker
 * words (markers alone can carry a dialogue with no pe/che/zhe/gaf
 * in the sampled cues).
 */
fun isPersianSubtitleSample(language: String?, sampleTexts: List<String>): Boolean {
  if (isPersianLanguageTag(language)) return true
  val result = scorePersianText(sampleTexts)
  return result.score >= PERSIAN_SCORE_THRESHOLD &&
    (result.specificLetters >= 1 || result.markerWords >= 2)
}

/**
 * SRT timestamp "HH:MM:SS,mmm" (Locale.US so digits stay ASCII in any
 * locale). Never throws.
 */
fun formatSrtTimestamp(ms: Long): String {
  val total = ms.coerceAtLeast(0L)
  val hours = total / 3_600_000
  val minutes = (total % 3_600_000) / 60_000
  val seconds = (total % 60_000) / 1_000
  val millis = total % 1_000
  return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
}

/** Writes [cues] as a numbered SRT file. Never throws. */
fun writeSrtFile(file: File, cues: List<SubtitleCue>) {
  file.parentFile?.mkdirs()
  file.bufferedWriter(Charsets.UTF_8).use { out ->
    for ((index, cue) in cues.withIndex()) {
      if (index > 0) out.append(NEWLINE_CHAR)
      out.append((index + 1).toString())
      out.append(NEWLINE_CHAR)
      out.append(formatSrtTimestamp(cue.startMs))
      out.append(" --> ")
      out.append(formatSrtTimestamp(cue.endMs))
      out.append(NEWLINE_CHAR)
      out.append(cue.text)
      out.append(NEWLINE_CHAR)
    }
  }
}

/**
 * The "Dialogue:" prefix of a raw ASS sample: "Dialogue: layer,start,
 * end,style,name,marginL,marginR,marginV,effect,text" — the text is
 * everything after the 9th comma. A plain (non-ASS) sample is returned
 * as-is. Never throws.
 */
private fun stripDialoguePrefix(raw: String): String {
  if (!raw.startsWith("Dialogue:")) return raw
  val parts = raw.split(',')
  if (parts.size < 10) return raw
  return parts.subList(9, parts.size).joinToString(",")
}

/**
 * Reads up to [maxSamples] subtitle samples of one track, starting at
 * time 0 and stopping at [maxTimeUs] of media time. Returns
 * (startUs, raw text) pairs; empty when the track has no readable
 * samples. The track is unselected again before returning.
 */
private fun readTrackSamples(
  extractor: MediaExtractor,
  trackIndex: Int,
  maxSamples: Int,
  maxTimeUs: Long,
): List<Pair<Long, String>> {
  val out = ArrayList<Pair<Long, String>>()
  val buffer = ByteBuffer.allocate(256 * 1024)
  extractor.selectTrack(trackIndex)
  try {
    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
    while (out.size < maxSamples) {
      val timeUs = extractor.sampleTime
      if (timeUs < 0 || timeUs > maxTimeUs) break
      buffer.clear()
      val size = extractor.readSampleData(buffer, 0)
      if (size <= 0 || size > buffer.capacity()) break
      val bytes = buffer.array().copyOf(size)
      val raw = stripDialoguePrefix(String(bytes, Charsets.UTF_8))
      if (stripSubtitleTags(raw).isNotBlank()) {
        out.add(timeUs to raw)
      }
      if (!extractor.advance()) break
    }
  } finally {
    runCatching { extractor.unselectTrack(trackIndex) }
  }
  return out
}

/**
 * The index of the Persian subtitle track of [video], or null when the
 * file has none (or cannot be read). Two passes: first the language
 * tags (cheap — no sampling), then content scoring of the untagged
 * tracks. Never throws.
 */
fun findPersianSubtitleTrack(video: File): Int? {
  if (!video.exists() || !video.isFile) return null
  return runCatching {
    val extractor = MediaExtractor()
    try {
      extractor.setDataSource(video.absolutePath)
      val candidates = ArrayList<Int>()
      for (i in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(i)
        val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
        if (mime !in SUBTITLE_MIME_TYPES) continue
        candidates.add(i)
        if (isPersianLanguageTag(format.getString(MediaFormat.KEY_LANGUAGE))) {
          return i
        }
      }
      for (i in candidates) {
        val format = extractor.getTrackFormat(i)
        val language = format.getString(MediaFormat.KEY_LANGUAGE)
        val samples =
          readTrackSamples(extractor, i, MAX_SAMPLE_CUES, SAMPLE_WINDOW_US)
            .map { it.second }
        if (samples.isNotEmpty() && isPersianSubtitleSample(language, samples)) {
          return i
        }
      }
      null
    } finally {
      runCatching { extractor.release() }
    }
  }.getOrNull()
}

/**
 * Extracts the Persian subtitle track of [video] to "<stem>.srt" next
 * to it and returns the sidecar file — or null when the file has no
 * Persian track, has no readable cues, or anything fails. A cue ends
 * where the next one starts, capped at [MAX_CUE_DURATION_MS] so a
 * line never sticks across a long pause; the last cue runs
 * 4 seconds. Never throws.
 */
fun extractPersianSidecar(video: File): File? {
  if (!video.exists() || !video.isFile) return null
  return runCatching {
    val trackIndex = findPersianSubtitleTrack(video) ?: return null
    val extractor = MediaExtractor()
    try {
      extractor.setDataSource(video.absolutePath)
      val samples =
        readTrackSamples(extractor, trackIndex, MAX_TOTAL_CUES, Long.MAX_VALUE)
      if (samples.isEmpty()) return null
      val sorted = samples.sortedBy { it.first }
      val cues = ArrayList<SubtitleCue>(sorted.size)
      for ((index, sample) in sorted.withIndex()) {
        val startMs = sample.first / 1_000
        val endMs =
          if (index + 1 < sorted.size) {
            minOf(
              sorted[index + 1].first / 1_000,
              startMs + MAX_CUE_DURATION_MS,
            )
          } else {
            startMs + LAST_CUE_DURATION_MS
          }
        val text = stripSubtitleTags(stripDialoguePrefix(sample.second))
        if (text.isBlank()) continue
        if (endMs <= startMs) continue
        cues.add(SubtitleCue(startMs = startMs, endMs = endMs, text = text))
      }
      if (cues.isEmpty()) return null
      val sidecar = persianSidecarFileFor(video)
      writeSrtFile(sidecar, cues)
      sidecar.takeIf { it.exists() && it.length() > 0 }
    } finally {
      runCatching { extractor.release() }
    }
  }.getOrNull()
}
