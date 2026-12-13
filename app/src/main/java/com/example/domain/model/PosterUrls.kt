package com.example.domain.model

// fix230: Bolbol Jan index thumbs are relative
// (/wp-content/uploads/...) and the images live on
// majnoonbazar.ir — building them on the site host
// (uuploadi.ir) 404s and the card renders black
// (verified live: Dragon Ball Super card, uuploadi
// 404 vs majnoonbazar 200). Every poster URL that
// enters the app or is read back from storage goes
// through [repairStoredPosterUrl] so old stored
// rows heal without a migration.

/** Host that actually serves Bolbol Jan poster uploads. */
const val BOLBOL_POSTER_BASE = "https://majnoonbazar.ir"

private const val BOLBOL_UPLOAD_PATH = "/wp-content/uploads/"
private const val BOLBOL_SITE_HOST = "uuploadi.ir"

/**
 * Repairs a stored/seed poster URL:
 * - relative `/wp-content/uploads/...` -> [BOLBOL_POSTER_BASE] + path
 * - `http(s)://uuploadi.ir/wp-content/uploads/...` (also `www.`,
 *   protocol-relative) -> same path on [BOLBOL_POSTER_BASE]
 * - anything else is returned trimmed, unchanged.
 * Null/blank -> null.
 */
fun repairStoredPosterUrl(url: String?): String? {
  val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  if (trimmed.startsWith(BOLBOL_UPLOAD_PATH)) {
    return BOLBOL_POSTER_BASE + trimmed
  }
  val lower = trimmed.lowercase()
  val hostStart =
    when {
      lower.startsWith("https://") -> "https://".length
      lower.startsWith("http://") -> "http://".length
      lower.startsWith("//") -> "//".length
      else -> return trimmed
    }
  val pathStart = trimmed.indexOf('/', hostStart)
  if (pathStart < 0) return trimmed
  val host = lower.substring(hostStart, pathStart)
  val path = trimmed.substring(pathStart)
  val isBolbolSiteHost =
    host == BOLBOL_SITE_HOST || host == "www." + BOLBOL_SITE_HOST
  return if (isBolbolSiteHost && path.startsWith(BOLBOL_UPLOAD_PATH)) {
    BOLBOL_POSTER_BASE + path
  } else {
    trimmed
  }
}
