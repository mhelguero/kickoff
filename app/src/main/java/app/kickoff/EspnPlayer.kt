package app.kickoff

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.HttpURLConnection
import java.net.URL

/**
 * Players from ESPN: profile (club, age, country, height, position, shirt), the foot they shoot with
 * most (ESPN has no preferred foot; its left- and right-foot shot counts tell it), this season's
 * stats in their main league, their career season by season and club by club (appearances, starts,
 * goals, assists), and a player's stats in one game (xG, passes, duels...). ESPN gives no ratings.
 */
object EspnPlayer {
    private const val CORE = "https://sports.core.api.espn.com/v2/sports/soccer"
    private val json = Json { ignoreUnknownKeys = true }

    /** A player's season at a club, all competitions together (each listed in [competitions]). */
    data class Season(val season: String, val year: Int, val team: String, val apps: Int, val starts: Int,
                      val goals: Int, val assists: Int, val competitions: List<String>)
    /** A spell at a club or national team: first and last season's year, and the totals. */
    data class Club(val team: String, val from: Int, val to: Int, val apps: Int, val starts: Int, val goals: Int, val assists: Int)
    data class Profile(
        val id: String, val name: String, val club: String, val age: String, val country: String, val height: String,
        val position: String, val shirt: String, val foot: String, val season: String, val seasonStats: List<FotMob.Stat>,
    )
    data class Career(val seasons: List<Season>, val clubs: List<Club>, val national: List<Club>)

    private val profiles = mutableMapOf<String, Profile>()
    private val careers = mutableMapOf<String, Career>()
    private val names = mutableMapOf<String, String>()   // league -> its name

    /** Club, age, foot and this season's main-league stats (kept for the app's run once read). */
    fun profile(id: String): Profile {
        synchronized(profiles) { profiles[id] }?.let { return it }
        val a = get("$CORE/athletes/$id").obj
        val league = a["defaultLeague"].obj.str("\$ref")?.let { slugOf(it) }
        val club = a["defaultTeam"].obj.str("\$ref")?.let { runCatching { team(it).name }.getOrNull() }.orEmpty()
        val stats = league?.let { lg ->
            runCatching { categories(get("$CORE/leagues/$lg/athletes/$id").obj["statistics"].obj.str("\$ref")!!) }.getOrNull()
        }.orEmpty()
        val keeper = a["position"].obj.str("abbreviation") == "G"
        return Profile(id, a.str("displayName").orEmpty(), club, a.str("age").orEmpty(), a.str("citizenship").orEmpty(),
            a.str("displayHeight").orEmpty(), a["position"].obj.str("displayName").orEmpty(), a.str("jersey").orEmpty(),
            foot(stats), league?.let { runCatching { leagueName(it) }.getOrNull() }.orEmpty(), seasonStats(stats, keeper),
        ).also { synchronized(profiles) { profiles[id] = it } }
    }

    /**
     * The player's career from ESPN's log of every competition they played each season: per season
     * and club (competitions added up), per club and per national team (first to last season).
     */
    suspend fun career(id: String): Career {
        synchronized(careers) { careers[id] }?.let { return it }
        val entries = get("$CORE/athletes/$id/statisticslog").obj["entries"].arr.map { it.obj }
        class Row(val league: String, val year: Int, val teamRef: String, val statsRef: String)
        val rows = entries.flatMap { e ->
            val season = e["season"].obj.str("\$ref").orEmpty()
            val league = slugOf(season)
            val year = Regex("/seasons/(\\d{4})").find(season)?.groupValues?.get(1)?.toIntOrNull() ?: return@flatMap emptyList()
            e["statistics"].arr.map { it.obj }.filter { it.str("type") == "total" }.mapNotNull { s ->
                Row(league, year, s["team"].obj.str("\$ref") ?: return@mapNotNull null, s["statistics"].obj.str("\$ref") ?: return@mapNotNull null)
            }
        }
        // Each row's numbers and club name: many small requests, a few at a time.
        val gate = Semaphore(6)
        val read = coroutineScope {
            rows.map { r ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        runCatching {
                            val c = categories(r.statsRef)
                            fun n(cat: String, key: String) = c[cat]?.get(key)?.toDoubleOrNull()?.toInt() ?: 0
                            Triple(r, team(r.teamRef), listOf(n("general", "appearances"), n("general", "starts"),
                                n("offensive", "totalGoals"), n("offensive", "goalAssists")))
                        }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull().filter { it.third[0] > 0 }
        }
        val leagueNames = read.map { it.first.league }.distinct().associateWith { runCatching { leagueName(it) }.getOrDefault(it) }
        val (nat, clubRows) = read.partition { it.second.national }
        val seasons = clubRows.groupBy { it.first.year to it.second.name }.map { (key, list) ->
            val (year, team) = key
            // "2025/26" when any of the season's competitions spans two years (a European league).
            Season(if (list.all { calendarYear(it.first.league) }) "$year" else "%d/%02d".format(year, (year + 1) % 100), year, team, list.sumOf { it.third[0] }, list.sumOf { it.third[1] },
                list.sumOf { it.third[2] }, list.sumOf { it.third[3] }, list.map { leagueNames[it.first.league] ?: it.first.league }.distinct())
        }.sortedWith(compareByDescending<Season> { it.year }.thenByDescending { it.apps })
        fun spells(rows: List<Triple<Row, Team, List<Int>>>) = rows.groupBy { it.second.name }.map { (team, list) ->
            Club(team, list.minOf { it.first.year }, list.maxOf { it.first.year }, list.sumOf { it.third[0] }, list.sumOf { it.third[1] },
                list.sumOf { it.third[2] }, list.sumOf { it.third[3] })
        }.sortedByDescending { it.to }
        return Career(seasons, spells(clubRows), spells(nat)).also { synchronized(careers) { careers[id] = it } }
    }

    /**
     * A player's stats in one game, grouped like FotMob's: Top stats, Attack, Defense, Duels, and
     * Goalkeeping for a [keeper]. Null if ESPN has none for them (yet).
     */
    fun gameStats(league: String, eventId: String, teamId: String, athleteId: String, keeper: Boolean): FotMob.PlayerStats? {
        val c = categories("$CORE/leagues/$league/events/$eventId/competitions/$eventId/competitors/$teamId/roster/$athleteId/statistics/0")
        if ((c["general"]?.get("appearances")?.toDoubleOrNull() ?: 0.0) <= 0.0) return null
        fun v(cat: String, key: String) = c[cat]?.get(key)
        fun num(cat: String, key: String) = v(cat, key)?.toDoubleOrNull()?.toInt()
        fun stat(label: String, cat: String, key: String) = v(cat, key)?.let { FotMob.Stat(label, it) }
        fun ratio(label: String, won: Int?, total: Int?): FotMob.Stat? {
            if (won == null || total == null || total <= 0) return null
            return FotMob.Stat(label, "$won/$total (${Math.round(100.0 * won / total)}%)")
        }
        fun frac(label: String, cat: String, ok: String, total: String) = ratio(label, num(cat, ok), num(cat, total))
        val aerialWon = num("general", "aerialsWon")
        val groups = listOf(
            FotMob.StatGroup("Top stats", listOfNotNull(
                stat("Minutes played", "general", "minutes"), stat("Goals", "offensive", "totalGoals"), stat("Assists", "offensive", "goalAssists"),
                stat("Total shots", "offensive", "totalShots"),
                stat("Shots on target", "offensive", "shotsOnTarget"), frac("Accurate passes", "offensive", "accuratePasses", "totalPasses"),
                stat("Chances created", "offensive", "shotAssists"), stat("Big chances created", "offensive", "bigChanceCreated"),
                stat("Big chances missed", "offensive", "bigChanceMissed"),
            )),
            FotMob.StatGroup("Attack", listOfNotNull(
                stat("Touches", "general", "touches"), stat("Touches in opposition box", "offensive", "touchesInOppBox"),
                frac("Successful dribbles", "general", "wonContest", "totalContest"), stat("Progressive carries", "offensive", "progressiveCarries"),
                frac("Passes into final third", "offensive", "successfulFinalThirdPasses", "totalFinalThirdPasses"),
                frac("Accurate crosses", "offensive", "accurateCrosses", "totalCrosses"),
                frac("Accurate long balls", "offensive", "accurateLongBalls", "totalLongBalls"),
                stat("Offsides", "offensive", "offsides"), stat("Lost possession", "general", "turnover"),
            )),
            FotMob.StatGroup("Defense", listOfNotNull(
                stat("Tackles", "defensive", "totalTackles"), stat("Interceptions", "defensive", "interceptions"),
                stat("Recoveries", "defensive", "ballRecovery"), stat("Clearances", "defensive", "totalClearance"),
                stat("Blocked shots", "defensive", "blockedShots"), stat("Possession won in final third", "defensive", "possWonAtt3rd"),
            )),
            FotMob.StatGroup("Duels", listOfNotNull(
                frac("Duels won", "general", "duelsWon", "duels"), frac("Ground duels won", "general", "groundDuelsWon", "groundDuels"),
                ratio("Aerial duels won", aerialWon, aerialWon?.let { it + (num("general", "aerialsLost") ?: 0) }),
                stat("Was fouled", "general", "foulsSuffered"), stat("Fouls committed", "general", "foulsCommitted"),
            )),
            FotMob.StatGroup("Goalkeeping", if (!keeper) emptyList() else listOfNotNull(
                stat("Saves", "goalKeeping", "saves"), stat("Goals conceded", "goalKeeping", "goalsConceded"),
                stat("Punches", "goalKeeping", "punches"), stat("High claims", "goalKeeping", "goodHighClaim"),
                frac("Sweeper actions", "goalKeeping", "accurateKeeperSweeper", "totalKeeperSweeper"),
            )),
        ).map { g -> g.copy(stats = g.stats.filterNot { isZero(it.value) }) }.filter { it.stats.isNotEmpty() }
        return FotMob.PlayerStats("", groups)
    }

    // ---- ratings ----

    private class Rated(val at: Long, val ratings: Map<String, Double>, val final: Boolean)
    private val rated = mutableMapOf<String, Rated>()

    /**
     * Kickoff's own player ratings for a game (ESPN gives none), 3.0 to 10.0, worked out from each
     * player's stats in it: [sides] are each team's ESPN id and its players who played (with what
     * they play, [FotMob.Player.role]). Kept for the app's run once the game is [final], else for
     * 2 minutes (live).
     */
    suspend fun ratings(league: String, eventId: String, sides: List<Pair<String, List<FotMob.Player>>>, final: Boolean): Map<String, Double> {
        synchronized(rated) { rated[eventId] }?.let { if (it.final || System.currentTimeMillis() - it.at < 120_000) return it.ratings }
        val gate = Semaphore(8)
        val found = coroutineScope {
            sides.flatMap { (teamId, players) -> players.map { teamId to it } }.map { (teamId, p) ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        runCatching {
                            val c = categories("$CORE/leagues/$league/events/$eventId/competitions/$eventId/competitors/$teamId/roster/${p.id}/statistics/0")
                            rating(c, p.role)?.let { p.id to it }
                        }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }
        synchronized(rated) { rated[eventId] = Rated(System.currentTimeMillis(), found, final && found.isNotEmpty()) }
        return found
    }

    /**
     * A rating from one game's stats, starting from 6.0: goals, assists, chances made, shots on
     * target, dribbles, good passes, tackles, interceptions, blocks, recoveries and duels won raise
     * it; misses, lost duels and possession, fouls, cards, own goals and goals let in lower it. A
     * goalkeeper's saves and clean sheet count most; a defender's clean sheet counts too. Null for a
     * player on for under 10 minutes.
     */
    fun rating(c: Map<String, Map<String, String>>, role: String): Double? {
        fun n(cat: String, key: String) = c[cat]?.get(key)?.toDoubleOrNull() ?: 0.0
        val minutes = n("general", "minutes")
        if (n("general", "appearances") <= 0.0 || minutes < 10) return null
        val conceded = n("goalKeeping", "goalsConceded")
        // ESPN gives every player who played the goals let in while they were on; none, no clean sheet.
        val cleanSheet = c["goalKeeping"]?.containsKey("goalsConceded") == true && conceded == 0.0 && minutes >= 60
        var r = 6.0
        r += 1.0 * n("offensive", "totalGoals") + 0.7 * n("offensive", "goalAssists")
        r += 0.12 * n("offensive", "shotsOnTarget") - 0.25 * n("offensive", "bigChanceMissed")
        r += 0.3 * n("offensive", "bigChanceCreated") + 0.1 * n("offensive", "shotAssists")
        r += 0.1 * n("general", "wonContest") - 0.03 * (n("general", "totalContest") - n("general", "wonContest"))
        r += 0.004 * n("offensive", "accuratePasses") - 0.015 * n("offensive", "inaccuratePasses")
        r += 0.03 * n("offensive", "successfulFinalThirdPasses") + 0.03 * n("offensive", "progressiveCarries")
        r += 0.02 * n("offensive", "touchesInOppBox") + 0.04 * n("offensive", "accurateCrosses") + 0.02 * n("offensive", "accurateLongBalls")
        r += 0.08 * n("defensive", "effectiveTackles") + 0.08 * n("defensive", "interceptions") + 0.03 * n("defensive", "totalClearance")
        r += 0.1 * n("defensive", "blockedShots") + 0.025 * n("defensive", "ballRecovery")
        r += 0.04 * n("general", "duelsWon") - 0.035 * n("general", "duelsLost")
        r -= 0.03 * n("general", "turnover") + 0.04 * n("general", "foulsCommitted") - 0.03 * n("general", "foulsSuffered")
        r -= 0.3 * n("general", "yellowCards") + 1.5 * n("general", "redCards") + 1.0 * n("general", "ownGoals")
        r -= 0.6 * n("offensive", "penaltyKicksMissed") + 0.04 * n("offensive", "offsides")
        when (role) {
            "G" -> r += 0.3 * n("goalKeeping", "saves") - 0.3 * conceded + (if (cleanSheet) 0.7 else 0.0) +
                0.4 * n("goalKeeping", "goalsPrevented").coerceIn(-1.5, 1.5) + 0.1 * n("goalKeeping", "goodHighClaim") +
                0.05 * n("goalKeeping", "punches")
            "D" -> r += (if (cleanSheet) 0.4 else 0.0) - 0.12 * conceded
            "M" -> r += if (cleanSheet) 0.15 else 0.0
        }
        r += 0.1 * n("general", "goalDifference").coerceIn(-3.0, 3.0)
        return Math.round(r.coerceIn(3.0, 10.0) * 10) / 10.0
    }

    // ---- helpers ----

    /** "0", "0.00", "0/0", "0/5 (0%)": nothing to show. */
    fun isZero(value: String) = value.substringBefore('/').trim().toDoubleOrNull() == 0.0

    /** "Right (61 of 74 shots)": the foot they shoot with most, when there are enough shots to tell. */
    private fun foot(c: Map<String, Map<String, String>>): String {
        val left = c["offensive"]?.get("leftFootedShots")?.toDoubleOrNull()?.toInt() ?: 0
        val right = c["offensive"]?.get("rightFootedShots")?.toDoubleOrNull()?.toInt() ?: 0
        val total = left + right
        if (total < 8) return ""
        return when {
            right >= total * 0.7 -> "Right ($right of $total shots)"
            left >= total * 0.7 -> "Left ($left of $total shots)"
            else -> "Both ($right right, $left left)"
        }
    }

    private fun seasonStats(c: Map<String, Map<String, String>>, keeper: Boolean): List<FotMob.Stat> {
        fun s(label: String, cat: String, key: String) = c[cat]?.get(key)?.let { FotMob.Stat(label, it) }
        return listOfNotNull(
            s("Matches", "general", "appearances"), s("Started", "general", "starts"), s("Minutes played", "general", "minutes"),
            if (keeper) s("Clean sheets", "goalKeeping", "cleanSheet") else s("Goals", "offensive", "totalGoals"),
            if (keeper) s("Goals conceded", "goalKeeping", "goalsConceded") else s("Assists", "offensive", "goalAssists"),
            if (keeper) s("Saves", "goalKeeping", "saves") else s("Shots", "offensive", "totalShots"),
            if (keeper) null else s("Shots on target", "offensive", "shotsOnTarget"),
            if (keeper) null else s("Big chances created", "offensive", "bigChanceCreated"), s("Yellow cards", "general", "yellowCards"), s("Red cards", "general", "redCards"),
        ).filterNot { isZero(it.value) }
    }

    /** Competitions played in one calendar year (the rest span two, "2025/26"). */
    private val CALENDAR = listOf("usa.", "bra.", "arg.", "bol.", "chi.", "col.", "uru.", "per.", "ecu.", "par.", "ven.", "mex.", "jpn.",
        "kor.", "chn.", "nor.", "swe.", "fin.", "irl.", "fifa.", "concacaf.", "conmebol.", "caf.", "afc.")
    private fun calendarYear(league: String) = CALENDAR.any { league.startsWith(it) }

    private fun slugOf(ref: String) = ref.substringAfter("/leagues/", "").substringBefore('/').substringBefore('?')

    private fun leagueName(slug: String): String = synchronized(names) { names["league:$slug"] }
        ?: get("$CORE/leagues/$slug").obj.let { it.str("name") ?: it.str("abbreviation") ?: slug }.also { synchronized(names) { names["league:$slug"] = it } }

    /** A club or national team (ESPN says which). */
    private data class Team(val name: String, val national: Boolean)
    private val teams = mutableMapOf<String, Team>()

    private fun team(ref: String): Team {
        val key = ref.substringBefore('?').substringAfter("/teams/")
        synchronized(teams) { teams[key] }?.let { return it }
        val t = get(ref).obj
        return Team(t.str("displayName").orEmpty(), t.str("isNational") == "true").also { synchronized(teams) { teams[key] = it } }
    }

    /** A statistics address's numbers: category -> stat name -> its display value. */
    private fun categories(ref: String): Map<String, Map<String, String>> =
        get(ref).obj["splits"].obj["categories"].arr.map { it.obj }.associate { c ->
            c.str("name").orEmpty() to c["stats"].arr.map { it.obj }.associate { it.str("name").orEmpty() to it.str("displayValue").orEmpty() }
        }

    private fun get(url: String): JsonElement {
        val conn = URL(url.replace("http://", "https://")).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "Kickoff/1.0")
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return json.parseToJsonElement(conn.inputStream.bufferedReader().readText())
        } finally {
            conn.disconnect()
        }
    }

    private val JsonElement?.obj get() = this as? JsonObject ?: JsonObject(emptyMap())
    private val JsonElement?.arr get() = this as? JsonArray ?: JsonArray(emptyList())
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
}
