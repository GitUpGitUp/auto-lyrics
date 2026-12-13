package com.autolyrics.lyrics

object MetadataCleaner {

    private val QUALITY_PATTERN = Regex(
        """\b(lossless|hi-?res|hires|flac|hi-?fi|hifi|dolby\s*atmos|spatial\s*audio|atmos|mqa)\b""",
        RegexOption.IGNORE_CASE
    )
    private val BITRATE_PATTERN = Regex("""\b\d{2,3}\s*kbps\b""", RegexOption.IGNORE_CASE)
    private val BIT_DEPTH_PATTERN = Regex("""\b\d{2}-?bit\b""", RegexOption.IGNORE_CASE)
    private val SAMPLE_RATE_PATTERN = Regex("""\b\d{2,3}(\.\d)?\s*khz\b""", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE = Regex("""\s{2,}""")

    fun cleanArtist(raw: String): String {
        val primary = raw.split(Regex("""\s*[•·|]\s*""")).first().trim()
        val noDash = primary.split(Regex("""\s+[-–—]\s+""")).first().trim()
        val cleaned = removeQualityTags(noDash)
        return cleaned.ifBlank { raw.split(Regex("""\s*[•·|]\s*""")).first().trim() }
    }

    fun cleanTitle(raw: String): String {
        var s = raw.trim()
        s = s.replace(
            Regex("""\s*[\(\[].*?\b(official|video|lyric|audio|visualizer|live|acoustic)\b.*?[\)\]]""", RegexOption.IGNORE_CASE),
            ""
        )
        s = removeQualityTags(s)
        return s.trim().ifBlank { raw.trim() }
    }

    fun cleanAlbum(raw: String): String {
        var s = raw.trim()
        s = removeQualityTags(s)
        s = s.replace(
            Regex("""\s*[\(\[].*?\b(deluxe|remaster|expanded|bonus|anniversary|edition|explicit)\b.*?[\)\]]""", RegexOption.IGNORE_CASE),
            ""
        )
        return s.trim().ifBlank { raw.trim() }
    }

    // Words that mark a version/credit suffix rather than part of the song's name,
    // e.g. "Song - Remastered 2011", "Song (feat. X)", "Song - From \"Movie\"".
    private const val VERSION_WORDS =
        """remaster(ed)?|re-?recorded|radio\s+edit|edit|single\s+version|album\s+version|""" +
        """version|mono|stereo|mix|remix|live|acoustic|demo|bonus\s+track|from|""" +
        """feat\.?|ft\.?|featuring|with|explicit|clean|sped\s+up|slowed"""

    private val DASH_SUFFIX = Regex(
        """\s+[-–—]\s+.*\b($VERSION_WORDS)\b.*$""",
        RegexOption.IGNORE_CASE
    )
    private val BRACKET_SUFFIX = Regex(
        """\s*[\(\[][^\)\]]*\b($VERSION_WORDS)\b[^\)\]]*[\)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val ANY_BRACKETS = Regex("""\s*[\(\[][^\)\]]*[\)\]]""")
    private val ANY_DASH_SUFFIX = Regex("""\s+[-–—]\s+.*$""")
    private val ARTIST_SEPARATOR = Regex(
        """\s*(,|;|/|&|\+|\s+x\s+|\s+and\s+|\s+feat\.?\s+|\s+ft\.?\s+|\s+featuring\s+|\s+with\s+)\s*""",
        RegexOption.IGNORE_CASE
    )

    /** Title with version/credit suffixes removed, e.g. "Song - Remastered 2011" -> "Song". */
    fun stripVersion(title: String): String {
        val s = title.replace(DASH_SUFFIX, "").replace(BRACKET_SUFFIX, "").replace(MULTI_SPACE, " ").trim()
        return s.ifBlank { title }
    }

    /** Most aggressive title: drop every bracketed part and anything after " - ". */
    fun stripAll(title: String): String {
        val s = title.replace(ANY_BRACKETS, "").replace(ANY_DASH_SUFFIX, "").replace(MULTI_SPACE, " ").trim()
        return s.ifBlank { title }
    }

    /** First credited artist, e.g. "Artist A, Artist B" or "A feat. B" -> "A". */
    fun primaryArtist(artist: String): String {
        val s = artist.split(ARTIST_SEPARATOR).first().trim()
        return s.ifBlank { artist }
    }

    /**
     * Title/artist pairs to try, most specific first. The original pair is always first,
     * so songs that already match keep matching exactly as before.
     */
    fun searchVariants(title: String, artist: String): List<Pair<String, String>> {
        val stripped = stripVersion(title)
        val primary = primaryArtist(artist)
        return listOf(
            title to artist,
            stripped to artist,
            stripped to primary,
            stripAll(title) to primary
        ).filter { it.first.isNotBlank() }.distinct()
    }

    private fun removeQualityTags(s: String): String {
        return s
            .replace(QUALITY_PATTERN, "")
            .replace(BITRATE_PATTERN, "")
            .replace(BIT_DEPTH_PATTERN, "")
            .replace(SAMPLE_RATE_PATTERN, "")
            .replace(MULTI_SPACE, " ")
            .trim()
            .trimEnd('-', '–', '—', ',', ';', ':', '•', '·', '(', '[')
            .trimStart('-', '–', '—', ',', ';', ':', '•', '·', ')', ']')
            .trim()
    }
}
