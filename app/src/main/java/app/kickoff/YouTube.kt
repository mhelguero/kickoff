package app.kickoff

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant

/**
 * Finds a game's highlights on YouTube when FotMob has none (FotMob only links them for some
 * competitions). Uses the YouTube Data API with the key from the build (repo secret
 * YOUTUBE_API_KEY), which is locked to this app, so requests say which app and signature they
 * come from. Each search costs a share of a small free daily allowance: callers cache results.
 */
object YouTube {
    private val json = Json { ignoreUnknownKeys = true }

    data class Video(val url: String, val image: String?)

    val enabled get() = BuildConfig.YOUTUBE_API_KEY.isNotBlank()

    /**
     * The best highlights video of [home] vs [away] uploaded after [kickoffMillis], or null. For an
     * [official] competition's game, only a broadcaster's or the competition's own channel will do
     * (this game's US broadcasters first); otherwise any uploader (Bolivian games' highlights are
     * often only on fans' channels).
     */
    fun findHighlights(
        context: Context, home: String, away: String, kickoffMillis: Long, women: Boolean = false,
        official: Boolean = false, broadcasters: List<String> = emptyList(),
    ): Video? {
        if (!enabled) return null
        // One search for English and Spanish titles ("|" is YouTube's OR): Bolivian and other
        // Latin American highlights are usually "resumen" or "goles".
        val q = Uri.encode("${searchName(home, women)} vs ${searchName(away, women)} highlights|resumen|goles")
        val after = Instant.ofEpochMilli(kickoffMillis).toString()
        // 25 results cost the same as 10, and leave room for the official uploads among fans' clips.
        val root = get(context, "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&maxResults=25" +
            "&order=relevance&q=$q&publishedAfter=$after&key=${BuildConfig.YOUTUBE_API_KEY}")
        val homeWords = words(home, women)
        val awayWords = words(away, women)
        // Both teams named, called highlights (or giving the score), and not a video game or a reaction video.
        // Fan uploads are often just the score ("Bolivar 3-1 The Strongest").
        val matching = (root as? JsonObject)?.get("items").arr.map { it.obj }.filter { item ->
            val title = norm(item["snippet"].obj.str("title").orEmpty())
            val titleWords = Regex("[a-z0-9]+").findAll(title).map { it.value }.toSet()
            item["id"].obj.str("videoId") != null &&
                (HIGHLIGHT.containsMatchIn(title) || SCORE.containsMatchIn(title)) && !FAKE.containsMatchIn(title) &&
                homeWords.any { it in titleWords } && awayWords.any { it in titleWords }
        }
        return pick(matching, official, broadcasters)?.let { video(it) }
    }

    /**
     * The video to show among those that are this game's highlights (most relevant first): for an
     * official game, the first on one of the game's broadcasters' channels, else the first on any
     * broadcaster's or competition's channel, else none; otherwise simply the first.
     */
    private fun pick(items: List<JsonObject>, official: Boolean, broadcasters: List<String>): JsonObject? {
        if (!official) return items.firstOrNull()
        fun channel(item: JsonObject) = item["snippet"].obj.str("channelTitle").orEmpty()
        val own = broadcasters.flatMap { b -> BRANDS.filter { it.matches(b) } }.flatMap { it.channels }
        return items.firstOrNull { isChannel(channel(it), own) }
            ?: items.firstOrNull { isChannel(channel(it), BRANDS.flatMap { b -> b.channels } + ORGANIZERS) }
    }

    private fun video(item: JsonObject): Video {
        val thumbs = item["snippet"].obj["thumbnails"].obj
        val image = listOf("maxres", "high", "medium", "default").firstNotNullOfOrNull { thumbs[it].obj.str("url") }
        return Video("https://www.youtube.com/watch?v=${item["id"].obj.str("videoId")}", image)
    }

    /**
     * Broadcasters' YouTube channels, by the names ESPN gives the broadcasters ([keys] anywhere in
     * the name, [exact] the whole of it): Paramount+ shows the Champions League in the US and posts
     * its highlights on CBS Sports Golazo, FS1's games are on FOX Soccer, and so on.
     */
    private class Brand(val keys: List<String>, val channels: List<String>, val exact: List<String> = emptyList()) {
        fun matches(broadcaster: String) = norm(broadcaster).trim().let { n -> n in exact || keys.any { it in n } }
    }

    private val BRANDS = listOf(
        Brand(listOf("cbs", "paramount", "golazo"), listOf("cbs sports golazo", "cbs sports")),
        Brand(listOf("espn"), listOf("espn fc", "espn", "espn deportes")),
        Brand(listOf("fox", "fs1", "fs2"), listOf("fox soccer", "fox sports", "fox deportes")),
        Brand(listOf("nbc", "peacock", "usa net"), listOf("nbc sports", "peacock")),
        Brand(listOf("telemundo", "universo"), listOf("telemundo deportes"), exact = listOf("tele")),
        Brand(listOf("tudn", "univision", "unimas", "vix"), listOf("tudn usa", "tudn", "univision deportes")),
        Brand(listOf("tnt", "trutv", "tbs", "hbo max"), listOf("tnt sports"), exact = listOf("max")),
        Brand(listOf("apple tv", "mls season pass"), listOf("major league soccer")),
        Brand(listOf("dazn"), listOf("dazn football", "dazn")),
    )

    /** The competitions' own channels, which post official highlights too. */
    private val ORGANIZERS = listOf("uefa", "fifa", "concacaf", "conmebol", "major league soccer", "nwsl", "liga mx", "laliga", "bundesliga")

    /**
     * Is [title] one of the [names] channels: the name itself, or with a region or language after it
     * ("TUDN USA", "ESPN FC Deportes"); not a fan channel named after it ("CBS Sports Golazo Fans").
     */
    private fun isChannel(title: String, names: List<String>): Boolean {
        val t = Regex("[a-z0-9+]+").findAll(norm(title)).joinToString(" ") { it.value }
        return names.any { name ->
            t == name || (t.startsWith("$name ") && t.removePrefix("$name ").split(' ').all { it in CHANNEL_SUFFIXES })
        }
    }

    private val CHANNEL_SUFFIXES = setOf("usa", "us", "en", "espanol", "deportes", "europe", "football", "soccer", "oficial", "official", "latam", "mexico")

    /**
     * Highlights of several games of one competition with a single search ("UEFA Champions League
     * highlights" since the earliest kickoff, most relevant first: the official uploads rank above
     * the many fan clips that sorting by date would bring): a search per game would use up the
     * daily allowance on a whole league. Each game (key to home, away, kickoff) gets the first video
     * uploaded after its kickoff whose title names both teams and is a highlights video.
     */
    fun leagueHighlights(
        context: Context, competition: String, games: Map<String, Triple<String, String, Long>>, women: Boolean = false,
        official: Boolean = false, broadcasters: Map<String, List<String>> = emptyMap(),
    ): Map<String, Video> {
        if (!enabled || games.isEmpty()) return emptyMap()
        val q = Uri.encode("$competition highlights")
        val after = Instant.ofEpochMilli(games.values.minOf { it.third }).toString()
        val items = (get(context, "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&maxResults=50" +
            "&order=relevance&q=$q&publishedAfter=$after&key=${BuildConfig.YOUTUBE_API_KEY}") as? JsonObject)?.get("items").arr.map { it.obj }
        val found = mutableMapOf<String, Video>()
        for ((key, game) in games) {
            val (home, away, kickoff) = game
            val homeWords = words(home, women)
            val awayWords = words(away, women)
            val matching = items.filter { item ->
                val snippet = item["snippet"].obj
                val published = snippet.str("publishedAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
                val title = norm(snippet.str("title").orEmpty())
                val titleWords = Regex("[a-z0-9]+").findAll(title).map { it.value }.toSet()
                item["id"].obj.str("videoId") != null &&
                    published > kickoff && (HIGHLIGHT.containsMatchIn(title) || SCORE.containsMatchIn(title)) &&
                    !FAKE.containsMatchIn(title) && homeWords.any { it in titleWords } && awayWords.any { it in titleWords }
            }
            pick(matching, official, broadcasters[key].orEmpty())?.let { found[key] = video(it) }
        }
        return found
    }

    /** The length in seconds of each of these YouTube videos (by id) that YouTube knows; 1 unit per 50 ids. */
    fun durations(context: Context, ids: List<String>): Map<String, Int> {
        if (!enabled) return emptyMap()
        return ids.distinct().chunked(50).flatMap { chunk ->
            val root = get(context, "https://www.googleapis.com/youtube/v3/videos?part=contentDetails" +
                "&id=${chunk.joinToString(",")}&key=${BuildConfig.YOUTUBE_API_KEY}")
            (root as? JsonObject)?.get("items").arr.map { it.obj }.mapNotNull { item ->
                val id = item.str("id") ?: return@mapNotNull null
                // ISO 8601, e.g. "PT9M42S"; "P0D" while a video is live.
                val secs = item["contentDetails"].obj.str("duration")
                    ?.let { runCatching { java.time.Duration.parse(it).seconds.toInt() }.getOrNull() }
                    ?.takeIf { it > 0 } ?: return@mapNotNull null
                id to secs
            }
        }.toMap()
    }

    private val HIGHLIGHT = Regex("""\b(highlights?|resumen|goles|golazos?|lo mejor|compacto|melhores momentos|gols)\b""")
    private val FAKE = Regex("""\b(efootball|fifa|pes|fc ?2\d|ea sports|simulation|gameplay|prediction|preview|reaction|reacts?|watch ?along|live|en vivo|en directo|previa|pronostico)\b""")
    private val SCORE = Regex("""\b\d{1,2} ?[-x–] ?\d{1,2}\b""")
    private val GENERIC = setOf("club", "football", "futbol", "calcio", "sport", "sports")

    /**
     * Competitions whose highlights are posted by their broadcasters or organizers: the continental
     * and world competitions and the big leagues and cups (ESPN codes). Others, such as Bolivia's,
     * often have them only on fans' channels.
     */
    fun isOfficial(slug: String) =
        // By the competition alone: a US broadcaster (ESPN+ shows many small leagues) doesn't mean
        // the game's highlights will be on its channel.
        !slug.startsWith("fifa.friendly") && OFFICIAL.any { slug == it || slug.startsWith("$it.") }

    private val OFFICIAL = listOf("uefa", "fifa", "concacaf", "conmebol", "eng", "esp", "ita", "ger", "fra", "usa", "mex", "por", "ned")

    /**
     * Distinctive words of a team name ("Houston Dynamo FC" -> houston, dynamo). A name with none
     * that long (e.g. "ABB") keeps its short words instead, so the team can still be matched.
     */
    private fun words(team: String, women: Boolean = false): Set<String> {
        val all = Regex("[a-z0-9]+").findAll(norm(team)).map { it.value }.filter { it !in GENERIC }.toSet()
        val own = all.filter { it.length >= 4 }.toSet().ifEmpty { all.filter { it.length >= 2 }.toSet() }
        // The US teams' videos usually say "USA" (the women's team's, "USWNT").
        return if (norm(team).trim() == "united states") own + "usa" + (if (women) setOf("uswnt") else emptySet()) else own
    }

    /** How a team is named in the search: the USA women's team as "USWNT", the way its videos are titled. */
    private fun searchName(team: String, women: Boolean) =
        if (women && norm(team).replace(Regex("\\s+"), " ").trim() == "united states") "USWNT" else team

    private fun norm(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("""\p{Mn}+"""), "").lowercase()

    /** SHA-1 of the app's signing certificate, as the key's Android-app restriction expects. */
    private fun certSha1(context: Context): String {
        val pm = context.packageManager
        val sig = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners?.firstOrNull()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
        } ?: return ""
        return MessageDigest.getInstance("SHA-1").digest(sig.toByteArray()).joinToString("") { "%02X".format(it) }
    }

    private fun get(context: Context, url: String): JsonElement {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("X-Android-Package", context.packageName)
        conn.setRequestProperty("X-Android-Cert", certSha1(context))
        try {
            if (conn.responseCode !in 200..299) error("YouTube HTTP ${conn.responseCode}")
            return json.parseToJsonElement(conn.inputStream.bufferedReader().readText())
        } finally {
            conn.disconnect()
        }
    }

    private val JsonElement?.obj get() = this as? JsonObject ?: JsonObject(emptyMap())
    private val JsonElement?.arr get() = this as? JsonArray ?: JsonArray(emptyList())
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
}
