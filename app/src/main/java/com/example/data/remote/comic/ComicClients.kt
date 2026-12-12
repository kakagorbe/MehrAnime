package com.example.data.remote.comic

import okhttp3.OkHttpClient

/**
 * fix220: the one comic client list, shared by MainShell (the
 * catalogue repository) and ComicDownloadWorker (chapter page
 * resolution in the background, where no composition exists to
 * build the list). List order is merge priority: title-dedupe
 * keeps the first copy, so the originals rank above the mirrors.
 * Adding a source is one new client class plus one line here —
 * downloads then support it with no further wiring.
 */
object ComicClients {

  fun create(okHttpClient: OkHttpClient): List<ComicSourceClient> =
    listOf(
      NhentaiComicClient(okHttpClient),
      Manhwa18ComicClient(okHttpClient),
      EhentaiComicClient(okHttpClient),
      ThreeHentaiComicClient(okHttpClient),
      HentaiFoxComicClient(okHttpClient),
      MangaDistrictComicClient(okHttpClient),
      DoujinsComicClient(okHttpClient),
      ImhentaiComicClient(okHttpClient),
      NhentaiToComicClient(okHttpClient),
      NhentaiXxxComicClient(okHttpClient),
      HentaiEraComicClient(okHttpClient),
      MultpornComicClient(okHttpClient),
      HentaiReadComicClient(okHttpClient),
      ThreeHentaiToComicClient(okHttpClient),
      HdPornComicsComicClient(okHttpClient),
    )
}
