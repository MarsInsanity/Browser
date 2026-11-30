package app.strata.browser.tidy

import app.strata.browser.util.Urls
import kotlin.math.sqrt

/**
 * Tidy: a Space's loose open tabs filed into folders by topic, on the device (Settings > Tabs).
 *
 * Each tab is described by its title (minus a trailing site name such as "| Kotlin Documentation"),
 * the words of its site and path, and the page's own description when it was loaded. TidyModel turns
 * the descriptions into vectors; the part every tab shares is taken out (what's left tells tabs apart),
 * and average-linkage clustering joins tabs while their groups stay similar enough ([THRESHOLD]). It is
 * tuned to leave a tab loose rather than file it wrongly.
 *
 * A group is named by a word its titles share ("Kotlin", "Sourdough") or else the nearest of a list of
 * topics ("Machine Learning", "Travel"). Folders Tidy made before are reused: a group (or a single
 * tab) close enough to one, or a group with its name, goes into it. Folders the user made are never
 * filled, and a new folder never takes their names.
 */
object Tidy {
    /** Tidy is offered from this many loose open tabs. */
    const val MIN_TABS = 6

    /** Average similarity (after centering) two groups need to be joined. */
    const val THRESHOLD = 0.25f

    data class Item(val id: String, val title: String, val url: String, val description: String? = null)

    /** A folder Tidy made earlier, with the tabs in it. */
    data class Existing(val folderId: String, val name: String, val members: List<Item>)

    /** Tabs to file: into [folderId] (a folder Tidy made) or a new folder called [name]. */
    data class Group(val name: String, val tabIds: List<String>, val folderId: String? = null)

    /**
     * What Tidy would do with [loose] tabs: groups of two or more, plus single tabs that fit a
     * folder Tidy made before. [taken] holds folder names a new group must not use (user folders).
     */
    fun plan(embed: (String) -> FloatArray, loose: List<Item>, existing: List<Existing> = emptyList(), taken: Set<String> = emptySet()): List<Group> {
        if (loose.isEmpty()) return emptyList()
        val members = existing.flatMap { it.members }
        val raw = (loose + members).map { embed(text(it)) }
        val centered = center(raw, background(embed))
        val looseV = centered.subList(0, loose.size)
        var k = loose.size
        val folderV = existing.map { e -> centered.subList(k, k + e.members.size).also { k += e.members.size } }

        val clusters = averageLinkage(looseV, THRESHOLD)
        val used = (taken.map { it.lowercase() } + existing.map { it.name.lowercase() }).toMutableSet()
        val out = LinkedHashMap<String, MutableList<String>>() // folder id or "new:<name>" -> tabs
        val newNames = LinkedHashMap<String, String>()
        for (cluster in clusters) {
            val ids = cluster.map { loose[it].id }
            // Close to a folder Tidy made: it goes there (a single tab too). The yes/no question
            // "does this tab fit that folder?" is this similarity against the threshold.
            val best = existing.indices.maxByOrNull { e -> average(cluster.map { looseV[it] }, folderV[e]) }
            val bestSim = best?.let { average(cluster.map { looseV[it] }, folderV[it]) } ?: -1f
            if (best != null && bestSim >= THRESHOLD) {
                out.getOrPut(existing[best].folderId) { mutableListOf() } += ids
                continue
            }
            if (cluster.size < 2) continue
            val items = cluster.map { loose[it] }
            val candidates = names(embed, items)
            // A group with the name of a folder Tidy made goes into it.
            existing.firstOrNull { e -> candidates.firstOrNull()?.equals(e.name, ignoreCase = true) == true }?.let { e ->
                out.getOrPut(e.folderId) { mutableListOf() } += ids
                continue
            }
            val name = candidates.firstOrNull { it.lowercase() !in used } ?: continue
            used += name.lowercase()
            val key = "new:$name"
            newNames[key] = name
            out.getOrPut(key) { mutableListOf() } += ids
        }
        return out.map { (key, ids) ->
            newNames[key]?.let { Group(it, ids) } ?: Group(existing.first { it.folderId == key }.name, ids, key)
        }
    }

    // ---- Describing a tab -----------------------------------------------------------------------

    private val SEPARATOR = Regex("\\s+[|\\-–—·•:]\\s+")

    /**
     * The title without trailing parts that name the site itself ("Sourdough starter - YouTube",
     * "… - Stack Overflow", "Hotels in Osaka - Booking.com"). A part that says more than the
     * address ("Flow | Kotlin Documentation" on kotlinlang.org) stays: it is often the topic.
     */
    fun stripSiteName(title: String, url: String): String {
        var parts = title.split(SEPARATOR)
        val labels = hostOf(url)?.split('.').orEmpty().filter { it !in HOST_SKIP }.map(::letters).filter { it.length >= 4 }
        while (parts.size > 1) {
            val last = letters(parts.last())
            if (last.length >= 3 && labels.any { it in last || last in it }) parts = parts.dropLast(1) else break
        }
        return parts.joinToString(" ")
    }

    private fun letters(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    private fun hostOf(url: String): String? = HOST.find(url)?.groupValues?.get(1)?.lowercase()

    private val HOST = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^@/?#]*@)?([^/:?#]+)")
    private val HOST_SKIP = setOf("www", "m", "mobile", "amp", "en", "mail", "docs", "app")
    private val PATH_SKIP = setOf(
        "html", "htm", "php", "aspx", "jsp", "www", "watch", "docs", "doc", "recipe", "recipes", "questions", "reviews",
        "review", "best", "picks", "city", "develop", "index", "article", "articles", "post", "posts", "comments", "wiki",
        "item", "items", "status", "the", "and", "for", "with", "news", "blog", "page", "pages", "search", "results",
    )

    /** The site's own words: the host's labels without the public suffix ("developer.android.com" -> "developer android"). */
    fun siteWords(url: String): String {
        val host = hostOf(url) ?: return ""
        val base = Urls.baseDomain(host) ?: host
        val labels = host.removeSuffix(base).split('.') + base.substringBefore('.')
        return labels.filter { it.isNotBlank() && it !in HOST_SKIP }.joinToString(" ")
    }

    /** Words in the address's path ("/develop/ui/compose/layouts/basics" -> "compose layouts basics"). */
    fun pathWords(url: String): String {
        val path = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://[^/?#]*([^?#]*)").find(url)?.groupValues?.get(1) ?: return ""
        return path.split(Regex("[/\\-_.+]+"))
            .filter { w -> w.length > 2 && w.all { it.isLetter() } && w.lowercase() !in PATH_SKIP }
            .joinToString(" ")
    }

    fun text(item: Item): String = buildString {
        append(stripSiteName(item.title, item.url))
        append(' ').append(siteWords(item.url))
        append(' ').append(pathWords(item.url))
        item.description?.takeIf { it.isNotBlank() }?.let { append(' ').append(it.take(DESCRIPTION_CHARS)) }
    }

    private const val DESCRIPTION_CHARS = 200

    // ---- Grouping -----------------------------------------------------------------------------

    /**
     * Vectors minus what they have in common, normalized: what every tab shares says nothing about
     * which belong together. That common part is half the tabs' own mean and half a fixed
     * background (the mean of [TOPICS]): the tabs' mean alone, with most tabs on one topic, made
     * every other tab look alike.
     */
    internal fun center(vs: List<FloatArray>, background: FloatArray): List<FloatArray> {
        if (vs.isEmpty()) return vs
        val dims = vs[0].size
        val mean = FloatArray(dims) { background[it] / 2 }
        for (v in vs) for (d in 0 until dims) mean[d] += v[d] / vs.size / 2
        return vs.map { v -> normalized(FloatArray(dims) { v[it] - mean[it] }) }
    }

    private fun background(embed: (String) -> FloatArray): FloatArray {
        val vs = TOPICS.map(embed)
        return FloatArray(vs[0].size) { d -> vs.sumOf { it[d].toDouble() }.toFloat() / vs.size }
    }

    private fun normalized(v: FloatArray): FloatArray {
        val n = sqrt(v.fold(0.0) { a, x -> a + x * x }).toFloat()
        if (n > 0f) for (i in v.indices) v[i] /= n
        return v
    }

    internal fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    private fun average(a: List<FloatArray>, b: List<FloatArray>): Float {
        if (a.isEmpty() || b.isEmpty()) return -1f
        var s = 0f
        for (x in a) for (y in b) s += dot(x, y)
        return s / (a.size * b.size)
    }

    /** Average-linkage agglomerative clustering: joins the most similar pair while it is at least [threshold]. */
    internal fun averageLinkage(vs: List<FloatArray>, threshold: Float): List<List<Int>> {
        val n = vs.size
        val clusters = MutableList(n) { mutableListOf(it) }
        // sim[i][j]: average similarity between clusters i and j (kept up to date as they merge).
        val sim = Array(n) { i -> FloatArray(n) { j -> if (i == j) 0f else dot(vs[i], vs[j]) } }
        val alive = BooleanArray(n) { true }
        while (true) {
            var bi = -1
            var bj = -1
            var best = threshold
            for (i in 0 until n) {
                if (!alive[i]) continue
                for (j in i + 1 until n) if (alive[j] && sim[i][j] >= best) { best = sim[i][j]; bi = i; bj = j }
            }
            if (bi < 0) break
            val si = clusters[bi].size.toFloat()
            val sj = clusters[bj].size.toFloat()
            for (k in 0 until n) {
                if (!alive[k] || k == bi || k == bj) continue
                val merged = (si * sim[bi][k] + sj * sim[bj][k]) / (si + sj)
                sim[bi][k] = merged
                sim[k][bi] = merged
            }
            clusters[bi].addAll(clusters[bj])
            alive[bj] = false
        }
        return (0 until n).filter { alive[it] }.map { clusters[it].sorted() }
    }

    // ---- Naming ------------------------------------------------------------------------------

    private val WORD = Regex("\\p{L}[\\p{L}\\p{N}']*[\\p{L}\\p{N}]|\\p{L}")
    private val STOP = setOf(
        "the", "a", "an", "and", "or", "of", "in", "on", "for", "to", "with", "by", "from", "at", "is", "are", "be", "how",
        "what", "why", "when", "your", "you", "our", "my", "best", "new", "top", "vs", "via", "into", "about", "this", "that",
        "these", "those", "its", "it", "as", "up", "out", "all", "more", "most", "guide", "review", "reviews", "official",
        "home", "page", "com", "www", "http", "https", "html", "amp", "inbox", "latest", "live", "free", "online", "days",
        "day", "perfect", "gentle", "introduction", "start", "make", "basics", "properly", "cancel", "prices", "table",
        "rates", "inch", "can", "get", "will", "not", "who", "where", "which", "do", "does", "use", "using", "vs", "part",
        "watch", "video", "videos", "youtube", "reddit", "comments", "login", "sign", "welcome", "results", "search",
    )

    /** Shared words first (by how many titles have them and how central they are), then topics. */
    internal fun names(embed: (String) -> FloatArray, items: List<Item>): List<String> {
        val titles = items.map { stripSiteName(it.title, it.url) }
        val vectors = items.map { embed(text(it)) }
        val centroid = normalized(FloatArray(vectors[0].size).also { c -> vectors.forEach { v -> for (d in c.indices) c[d] += v[d] } })
        val counts = HashMap<String, Int>()
        val forms = HashMap<String, HashMap<String, Int>>()
        for (t in titles) {
            val seen = HashSet<String>()
            for (m in WORD.findAll(t)) {
                val w = m.value
                val lower = w.lowercase()
                if (lower.length < 3 || lower in STOP || lower.none { it.isLetter() }) continue
                val key = if (lower.endsWith("s") && lower.length > 4) lower.dropLast(1) else lower
                forms.getOrPut(key) { HashMap() }.merge(w, 1, Int::plus)
                if (seen.add(key)) counts.merge(key, 1, Int::plus)
            }
        }
        val shared = counts.filter { it.value >= 2 }.map { (key, c) -> key to c * dot(embed(key), centroid) }
            .filter { it.second > 0f }.sortedByDescending { it.second }
            .map { (key, _) -> display(forms.getValue(key)) }
        // No word in two titles: the closest of a word from one title ("Japan") and a topic ("Travel").
        val single = counts.keys.map { key -> display(forms.getValue(key)) to dot(embed(key), centroid) }
        val topics = TOPICS.map { it to dot(embed(it), centroid) }
        val rest = (single + topics).sortedByDescending { it.second }.map { it.first }
        return (shared + rest).distinctBy { it.lowercase() }
    }

    /** The form a title used most (plural on a tie), capitalized when every title wrote it in lower case. */
    private fun display(forms: Map<String, Int>): String {
        val form = forms.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.lowercase().endsWith("s") }).first().key
        return if (form.any { it.isUpperCase() }) form else form.replaceFirstChar { it.titlecase() }
    }

    /** Names for groups whose titles share no word. */
    val TOPICS = listOf(
        "News", "Politics", "World News", "Business", "Finance", "Investing", "Personal Finance", "Banking", "Crypto",
        "Real Estate", "Jobs", "Careers", "Shopping", "Deals", "Fashion", "Beauty", "Health", "Fitness", "Running",
        "Nutrition", "Medicine", "Mental Health", "Food", "Recipes", "Cooking", "Baking", "Restaurants", "Coffee", "Wine",
        "Travel", "Flights", "Hotels", "Vacation", "Maps", "Weather", "Sports", "Football", "Soccer", "Basketball",
        "Baseball", "Tennis", "Golf", "Cycling", "Formula 1", "Cars", "Motorcycles", "Technology", "Gadgets",
        "Smartphones", "Tablets", "Laptops", "Computers", "Programming", "Software Development", "Web Development",
        "Android Development", "Kotlin", "Python", "JavaScript", "Machine Learning", "Artificial Intelligence",
        "Data Science", "Cloud", "Security", "Linux", "Open Source", "Gaming", "Video Games", "Movies", "TV Shows", "Music",
        "Podcasts", "Books", "Reading", "Art", "Design", "Photography", "Video", "Science", "Space", "Physics", "Biology",
        "Chemistry", "Math", "History", "Education", "Learning", "Languages", "Kids", "Parenting", "Pets", "Dogs", "Cats",
        "Gardening", "Home", "Home Improvement", "Interior Design", "DIY", "Furniture", "Weddings", "Events",
        "Social Media", "Email", "Productivity", "Work", "Documents", "Calendar", "Research", "Legal", "Government",
        "Environment", "Climate", "Energy", "Religion", "Philosophy", "Humor", "Anime", "Comics",
    )
}
