package app.strata.browser.adblock

import app.strata.browser.model.BlockingLevel

/**
 * A filter list the blocker can use.
 * @param trusted uBO's own lists may use scriptlets that require trust (e.g. YouTube fixes).
 * @param levels the blocking levels that include this list by default.
 */
data class FilterList(
    val id: String,
    val name: String,
    val url: String,
    val description: String,
    val trusted: Boolean = false,
    val levels: Set<BlockingLevel> = emptySet(),
    val bundled: Boolean = false,
    val category: String = "Ads",
)

object FilterLists {
    private const val GH = "https://raw.githubusercontent.com"
    // uBO's own lists come from uAssetsCDN, where every `!#include` is filled in: the source files in
    // uAssets are mostly an index of other files, which adblock-rust doesn't follow.
    private val both = setOf(BlockingLevel.BALANCED, BlockingLevel.STRICT)
    private val strict = setOf(BlockingLevel.STRICT)

    val all: List<FilterList> = listOf(
        FilterList("easylist", "EasyList", "$GH/easylist/easylist/gh-pages/easylist.txt", "The primary ad blocking list", levels = both, bundled = true),
        FilterList("easyprivacy", "EasyPrivacy", "$GH/easylist/easylist/gh-pages/easyprivacy.txt", "Blocks trackers and analytics", levels = both, bundled = true, category = "Privacy"),
        FilterList("ubo-filters", "uBlock filters", "$GH/uBlockOrigin/uAssetsCDN/main/filters/filters.min.txt", "uBlock Origin's own ad and video fixes", trusted = true, levels = both, bundled = true),
        FilterList("ubo-quick-fixes", "uBlock quick fixes", "$GH/uBlockOrigin/uAssetsCDN/main/filters/quick-fixes.min.txt", "Fast-moving fixes for popular sites", trusted = true, levels = both, bundled = true),
        FilterList("ubo-unbreak", "uBlock unbreak", "$GH/uBlockOrigin/uAssetsCDN/main/filters/unbreak.min.txt", "Exceptions that keep sites working", trusted = true, levels = both, bundled = true),
        FilterList("brave-unbreak", "Brave unbreak", "$GH/brave/adblock-lists/master/brave-unbreak.txt", "Brave's compatibility exceptions", levels = both, bundled = true),
        FilterList("ubo-privacy", "uBlock privacy", "$GH/uBlockOrigin/uAssetsCDN/main/filters/privacy.min.txt", "Extra tracker and fingerprinting protection", trusted = true, levels = both, bundled = true, category = "Privacy"),
        FilterList("ubo-badware", "uBlock badware risks", "$GH/uBlockOrigin/uAssetsCDN/main/filters/badware.min.txt", "Scam, malware and fake download sites", trusted = true, levels = both, bundled = true, category = "Security"),
        FilterList("ubo-cookies", "Cookie notices", "$GH/uBlockOrigin/uAssets/master/filters/annoyances-cookies.txt", "Hides cookie banners and consent popups", trusted = true, levels = strict, bundled = true, category = "Annoyances"),
        FilterList("peter-lowe", "Peter Lowe's list", "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0&mimetype=plaintext", "Ad and tracking servers", levels = strict, category = "Privacy"),
        FilterList("ubo-annoyances", "uBlock annoyances", "$GH/uBlockOrigin/uAssets/master/filters/annoyances-others.txt", "Newsletter popups, chat widgets and other nags", trusted = true, category = "Annoyances"),
        FilterList("fanboy-annoyance", "Fanboy's Annoyance", "$GH/easylist/easylist/gh-pages/fanboy-annoyance.txt", "Social widgets and in-page popups", category = "Annoyances"),
        FilterList("easylist-germany", "EasyList Germany", "https://easylist.to/easylistgermany/easylistgermany.txt", "German sites", category = "Regional"),
        FilterList("liste-fr", "Liste FR", "https://easylist-downloads.adblockplus.org/liste_fr.txt", "French sites", category = "Regional"),
        FilterList("easylist-italy", "EasyList Italy", "https://easylist-downloads.adblockplus.org/easylistitaly.txt", "Italian sites", category = "Regional"),
        FilterList("easylist-spanish", "EasyList Spanish", "https://easylist-downloads.adblockplus.org/easylistspanish.txt", "Spanish sites", category = "Regional"),
        FilterList("easylist-dutch", "EasyList Dutch", "https://easylist-downloads.adblockplus.org/easylistdutch.txt", "Dutch sites", category = "Regional"),
        FilterList("easylist-china", "EasyList China", "https://easylist-downloads.adblockplus.org/easylistchina.txt", "Chinese sites", category = "Regional"),
        FilterList("japanese", "Japanese filters", "$GH/tofukko/filter/master/Adblock_Plus_list.txt", "Japanese sites", category = "Regional"),
        FilterList("ru-adlist", "RU AdList", "https://easylist-downloads.adblockplus.org/advblock.txt", "Russian sites", category = "Regional"),
    )

    fun byId(id: String) = all.firstOrNull { it.id == id }

    fun forLevel(level: BlockingLevel, extras: Collection<String>): List<FilterList> {
        if (level == BlockingLevel.OFF) return emptyList()
        val base = all.filter { level in it.levels }
        val more = extras.mapNotNull { byId(it) }.filter { it !in base }
        return base + more
    }
}
