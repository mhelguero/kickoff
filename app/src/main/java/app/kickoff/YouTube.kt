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

    /** The best highlights video of [home] vs [away] uploaded after [kickoffMillis], or null. */
    fun findHighlights(context: Context, home: String, away: String, kickoffMillis: Long, women: Boolean = false): Video? {
        if (!enabled) return null
        // One search for English and Spanish titles ("|" is YouTube's OR): Bolivian and other
        // Latin American highlights are usually "resumen" or "goles".
        val q = Uri.encode("${searchName(home, women)} vs ${searchName(away, women)} highlights|resumen|goles")
        val after = Instant.ofEpochMilli(kickoffMillis).toString()
        val root = get(context, "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&maxResults=10" +
            "&order=relevance&q=$q&publishedAfter=$after&key=${BuildConfig.YOUTUBE_API_KEY}")
        val homeWords = words(home, women)
        val awayWords = words(away, women)
        return (root as? JsonObject)?.get("items").arr.map { it.obj }.firstNotNullOfOrNull { item ->
            val id = item["id"].obj.str("videoId") ?: return@firstNotNullOfOrNull null
            val snippet = item["snippet"].obj
            val title = norm(snippet.str("title").orEmpty())
            val titleWords = Regex("[a-z0-9]+").findAll(title).map { it.value }.toSet()
            // Both teams named, called highlights (or giving the score), and not a video game or a reaction video.
            // Any uploader: fan uploads are often just the score ("Bolivar 3-1 The Strongest").
            val ok = (HIGHLIGHT.containsMatchIn(title) || SCORE.containsMatchIn(title)) && !FAKE.containsMatchIn(title) &&
                homeWords.any { it in titleWords } && awayWords.any { it in titleWords }
            if (!ok) return@firstNotNullOfOrNull null
            val thumbs = snippet["thumbnails"].obj
            val image = listOf("maxres", "high", "medium", "default").firstNotNullOfOrNull { thumbs[it].obj.str("url") }
            Video("https://www.youtube.com/watch?v=$id", image)
        }
    }

    /**
     * Highlights of several games of one competition with a single search ("UEFA Champions League
     * highlights" since the earliest kickoff, most relevant first: the official uploads rank above
     * the many fan clips that sorting by date would bring): a search per game would use up the
     * daily allowance on a whole league. Each game (key to home, away, kickoff) gets the first video
     * uploaded after its kickoff whose title names both teams and is a highlights video.
     */
    fun leagueHighlights(
        context: Context, competition: String, games: Map<String, Triple<String, String, Long>>, women: Boolean = false,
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
            items.firstNotNullOfOrNull { item ->
                val id = item["id"].obj.str("videoId") ?: return@firstNotNullOfOrNull null
                val snippet = item["snippet"].obj
                val published = snippet.str("publishedAt")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
                val title = norm(snippet.str("title").orEmpty())
                val titleWords = Regex("[a-z0-9]+").findAll(title).map { it.value }.toSet()
                val ok = published > kickoff && (HIGHLIGHT.containsMatchIn(title) || SCORE.containsMatchIn(title)) &&
                    !FAKE.containsMatchIn(title) && homeWords.any { it in titleWords } && awayWords.any { it in titleWords }
                if (!ok) return@firstNotNullOfOrNull null
                val thumbs = snippet["thumbnails"].obj
                val image = listOf("maxres", "high", "medium", "default").firstNotNullOfOrNull { thumbs[it].obj.str("url") }
                Video("https://www.youtube.com/watch?v=$id", image)
            }?.let { found[key] = it }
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
