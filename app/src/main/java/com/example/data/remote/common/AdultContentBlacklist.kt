package com.example.data.remote.common

/**
 * Shared hard blacklist for every adults vocabulary, list card,
 * detail page and playback path (comics and animation alike).
 * Childlike/underage-looking and borderline age tags,
 * non-consensual content, leaked/private material, animal
 * content, guro/extreme content and scat/urine content are
 * refused before anything is displayed or played. Adult genres
 * between adults are not filtered here.
 *
 * Matching is normalised exact-phrase plus whole-token stems,
 * with elongated spellings collapsed, so innocent words that
 * merely contain a stem as a substring survive.
 */
internal object AdultContentBlacklist {
  internal val exactPhrases: Set<String> =
    setOf(
      "13 year old", "13 years old", "13yo", "14 year old",
      "14 years old", "14yo", "15 year old", "15 years old",
      "15yo", "16 year old", "16 years old", "16yo",
      "17 year old", "17 years old", "17yo", "abduction",
      "age regression", "ageplay", "animal", "animal sex",
      "animals", "asphyxiation", "baby", "barely legal",
      "beastiality", "bestiality", "blackmail", "blood",
      "brainwashing", "candid", "cannibalism", "child",
      "children", "choking", "coerced", "coercion",
      "compulsion", "corpse", "cow", "death",
      "diaper", "dismemberment", "dog", "donkey",
      "downblouse", "drugged", "drunk", "faeces",
      "feces", "force", "forced", "forced sex",
      "goat", "gore", "guro", "hidden camera",
      "horse", "hypnosis", "hypnotic", "infant",
      "injury", "intoxicated", "jail bait", "jailbait",
      "kid", "kidnapping", "kids", "killing",
      "leaked", "little boy", "little girl", "loli",
      "lolicon", "mind break", "mind control", "mindbreak",
      "mindcontrol", "minor", "minors", "molest",
      "molestation", "murder", "mutilation", "necrophilia",
      "non consensual", "nonconsensual", "nonconsent", "omorashi",
      "pacifier", "peeping", "pig", "piss",
      "preteen", "rape", "raped", "raping",
      "rapist", "revenge porn", "scat", "school boy",
      "school girl", "school uniform", "schoolboy", "schoolgirl",
      "sexual assault", "sheep", "shit", "shota",
      "shotacon", "sleep", "sleep sex", "sleeping",
      "snuff", "somnophilia", "spy cam", "spy camera",
      "strangulation", "teen", "teens", "teenager", "toddler",
      "torture", "unconscious", "underage", "upskirt",
      "urination", "urine", "voyeur", "voyeurism",
      "watersports", "wound", "young", "young adult",
      "young boy", "young girl", "youth", "zoophilia",
    )

  internal val stems: Set<String> =
    setOf(
      "beastiality", "bestiality", "child", "children",
      "faeces", "feces", "gore", "guro",
      "jailbait", "leaked", "loli", "lolicon",
      "minor", "minors", "molestation", "necrophilia",
      "nonconsensual", "peeping", "preteen", "rape",
      "raped", "raping", "scat", "shota",
      "shotacon", "snuff", "somnophilia", "toddler",
      "underage", "upskirt", "voyeur", "voyeurism",
      "young", "youth", "zoophilia",
    )

  fun normalize(value: String): String {
    val out = StringBuilder(value.length)
    var lastWasSpace = true
    for (ch in value.lowercase()) {
      if (ch.isLetterOrDigit()) {
        out.append(ch)
        lastWasSpace = false
      } else if (!lastWasSpace) {
        out.append(' ')
        lastWasSpace = true
      }
    }
    return out.toString().trim()
  }

  private fun collapseRuns(value: String, minRun: Int): String {
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
      var j = i + 1
      while (j < value.length && value[j] == value[i]) j++
      val run = j - i
      if (run >= minRun && value[i].isLetter()) out.append(value[i])
      else out.append(value.substring(i, j))
      i = j
    }
    return out.toString()
  }

  private fun collapseLongRunsToTwo(value: String): String {
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
      var j = i + 1
      while (j < value.length && value[j] == value[i]) j++
      val run = j - i
      if (run >= 3 && value[i].isLetter()) {
        out.append(value[i])
        out.append(value[i])
      } else {
        out.append(value.substring(i, j))
      }
      i = j
    }
    return out.toString()
  }

  fun isBlockedText(value: String): Boolean {
    val normalized = normalize(value)
    if (normalized.isBlank()) return false
    val candidates =
      setOf(
        normalized,
        collapseRuns(normalized, 3),
        collapseRuns(normalized, 2),
        collapseLongRunsToTwo(normalized),
      )
    return candidates.any { candidate ->
      val padded = " $candidate "
      exactPhrases.any { phrase -> " $phrase " in padded } ||
        candidate.split(' ').any { it in stems }
    }
  }

  fun isBlockedTags(tags: List<String>): Boolean =
    tags.any { isBlockedText(it) }
}
