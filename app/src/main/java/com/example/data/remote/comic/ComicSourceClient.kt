package com.example.data.remote.comic

import com.example.data.remote.common.NetworkResult
import com.example.domain.model.ComicChapterContent
import com.example.domain.model.ComicDetails
import com.example.domain.model.ComicFilters
import com.example.domain.model.ComicGenreOption
import com.example.domain.model.ComicListPage
import com.example.domain.model.ComicSourceKind
import com.example.domain.model.ComicTagRef

/**
 * 1.0.71: one comics source. Adding a later source (the other 13
 * healthy ones from the research) is one new implementation of
 * this interface plus one line of wiring in MainShell and its
 * hosts in AdultProxyHosts — nothing else changes. 1.0.72 added
 * e-hentai, 3hentai, hentaifox and mangadistrict exactly that way;
 * 1.0.73 added doujins, imhentai.to, nhentai.to, nhentai.xxx and
 * hentaiera the same way; 1.0.74 adds multporn, hentairead.moe
 * and 3hentai.to (fourteen sources; the paheal booru was
 * probed and dropped — it forbids content tags, so the
 * mandatory tag blacklist cannot filter it); 1.0.76 adds
 * hdporncomics.com as the fifteenth.
 *
 * Every call rides the shared streaming OkHttp client, so the
 * adult-proxy selector routes it exactly like the other adult
 * traffic (proxy chain, or DIRECT while the VPN bypass is on).
 * Normal anime stays direct; comic hosts are registered in
 * AdultProxyHosts.
 */
interface ComicSourceClient {

  val kind: ComicSourceKind

  /**
   * True when this source can honestly serve [filters]. A source
   * that cannot (wrong type/country/status/language, or a genre
   * from the other side's vocabulary) is skipped by the merge —
   * its results are never faked into the filter.
   */
  fun supports(filters: ComicFilters): Boolean

  /**
   * fix215: the typed evidence refs a comic from this source
   * must carry to prove it matches EVERY picked genre, in this
   * source's own vocabulary (dimension + native key). The
   * repository checks card/details [ComicTagRef] evidence
   * against these on multi-genre searches, because several
   * native multi-genre routes cannot be trusted to AND every
   * dimension server-side. Null (the default) = this source
   * cannot state its expectation, so on a multi-genre search
   * the repository demotes it to the archive intersection
   * (which proves AND by construction) or leaves it out —
   * its unchecked results never enter a multi-genre page.
   * Sources whose AND is already proven another way (archive
   * intersection, manhwa18's internal check) keep the default.
   */
  fun expectedTagRefs(
    genres: Collection<ComicGenreOption>,
  ): List<ComicTagRef>? = null

  /** One page (1-based) of this source's results for [filters]. */
  suspend fun search(filters: ComicFilters, page: Int): NetworkResult<ComicListPage>

  /** This source's live genre/tag vocabulary for the filter sheet. */
  suspend fun genreOptions(): NetworkResult<List<ComicGenreOption>>

  /**
   * Live vocabulary suggestions for a typed fragment (the comic
   * twin of the animation live suggestions): the long tail no
   * cached index page carries — a parody with a hundred
   * galleries is on no popular page, but autocomplete finds it.
   * Sources without an autocomplete keep the empty default; the
   * repository merges what answers and completes the slug fields
   * of the mirrors from the label.
   */
  suspend fun suggestVocabulary(
    query: String,
  ): NetworkResult<List<ComicGenreOption>> =
    NetworkResult.Success(emptyList())

  suspend fun details(sourceKey: String): NetworkResult<ComicDetails>

  suspend fun chapter(
    sourceKey: String,
    chapterId: String,
  ): NetworkResult<ComicChapterContent>
}

/** "nhentai:123" / "manhwa18:slug" — the one comic id shape. */
fun comicIdOf(kind: ComicSourceKind, sourceKey: String): String =
  when (kind) {
    ComicSourceKind.NHENTAI -> "nhentai:$sourceKey"
    ComicSourceKind.MANHWA18 -> "manhwa18:$sourceKey"
    ComicSourceKind.EHENTAI -> "ehentai:$sourceKey"
    ComicSourceKind.THREEHENTAI -> "3hentai:$sourceKey"
    ComicSourceKind.HENTAIFOX -> "hentaifox:$sourceKey"
    ComicSourceKind.MANGADISTRICT -> "mangadistrict:$sourceKey"
    ComicSourceKind.DOUJINS -> "doujins:$sourceKey"
    ComicSourceKind.IMHENTAI -> "imhentai:$sourceKey"
    ComicSourceKind.NHENTAI_TO -> "nhentai-to:$sourceKey"
    ComicSourceKind.NHENTAI_XXX -> "nhentai-xxx:$sourceKey"
    ComicSourceKind.HENTAIERA -> "hentaiera:$sourceKey"
    ComicSourceKind.MULTPORN -> "multporn:$sourceKey"
    ComicSourceKind.HENTAIREAD -> "hentairead:$sourceKey"
    ComicSourceKind.THREEHENTAI_TO -> "3hentai-to:$sourceKey"
    ComicSourceKind.HDPORNCOMICS -> "hdporncomics:$sourceKey"
  }

/** Splits a comic id back into (kind, sourceKey); null when foreign. */
fun parseComicId(comicId: String): Pair<ComicSourceKind, String>? {
  val sep = comicId.indexOf(':')
  if (sep <= 0 || sep == comicId.length - 1) return null
  val kind =
    when (comicId.substring(0, sep)) {
      "nhentai" -> ComicSourceKind.NHENTAI
      "manhwa18" -> ComicSourceKind.MANHWA18
      "ehentai" -> ComicSourceKind.EHENTAI
      "3hentai" -> ComicSourceKind.THREEHENTAI
      "hentaifox" -> ComicSourceKind.HENTAIFOX
      "mangadistrict" -> ComicSourceKind.MANGADISTRICT
      "doujins" -> ComicSourceKind.DOUJINS
      "imhentai" -> ComicSourceKind.IMHENTAI
      "nhentai-to" -> ComicSourceKind.NHENTAI_TO
      "nhentai-xxx" -> ComicSourceKind.NHENTAI_XXX
      "hentaiera" -> ComicSourceKind.HENTAIERA
      "multporn" -> ComicSourceKind.MULTPORN
      "hentairead" -> ComicSourceKind.HENTAIREAD
      "3hentai-to" -> ComicSourceKind.THREEHENTAI_TO
      "hdporncomics" -> ComicSourceKind.HDPORNCOMICS
      else -> return null
    }
  return kind to comicId.substring(sep + 1)
}
