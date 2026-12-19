package com.ziribrowser.browser

/**
 * Keeps the list of downloadable videos about the page the person is on now.
 *
 * Many sites (anime and video sites especially) change episode without loading a new page: the address changes, the player swaps its
 * video. A list that is only emptied on a real page load then fills up with every earlier episode, with nothing to tell them apart.
 */
object MediaScope {
    /** A video requested up to this long before the address changed still belongs to the new page (the player may ask before the site updates the address). */
    const val GRACE_MS = 1500L

    /** True if [now] is still the same page as [before]: only a #fragment may differ. */
    fun samePage(before: String?, now: String): Boolean = before != null && before.substringBefore('#') == now.substringBefore('#')

    /** What to keep when the page changed at [now] without reloading: the videos found within [GRACE_MS] before it. */
    fun afterNavigation(items: List<DetectedMedia>, now: Long): List<DetectedMedia> = items.filter { it.foundAt >= now - GRACE_MS }

    private val episode = Regex("(?i)(?:^|[/?&_-])(?:ep|episode)[-_=/]?0*(\\d{1,4})(?![0-9])")

    /** The episode number named by a page address (`/ep-12`, `?ep=12`, `/episode/12`), or null. */
    fun episodeOf(pageUrl: String): String? = episode.find(pageUrl.substringBefore('#'))?.groupValues?.get(1)

    /** True if [title] already says which episode it is, so adding the number would only repeat it. */
    fun titleHasEpisode(title: String, ep: String): Boolean =
        Regex("(?i)(?:\\bep(?:isode)?\\.?\\s*0*$ep(?![0-9])|\\b0*$ep(?:st|nd|rd|th)?\\s*(?:episode|ep)\\b)").containsMatchIn(title)

    private val titleEpisode = Regex("(?i)\\b(episode|ep\\.?)(\\s*)0*(\\d{1,4})(?![0-9])")

    /**
     * A title that names the episode the address is on. Sites that change episode inside the page often leave the page title on the first
     * episode, so a title that names a different number gets the address's number, and one that names none gets [append] added.
     */
    fun titleFor(title: String, ep: String?, append: (String) -> String): String {
        if (ep == null || titleHasEpisode(title, ep)) return title
        val m = titleEpisode.find(title) ?: return "$title \u00b7 ${append(ep)}"
        return title.replaceRange(m.range, "${m.groupValues[1]}${m.groupValues[2]}$ep")
    }
}
