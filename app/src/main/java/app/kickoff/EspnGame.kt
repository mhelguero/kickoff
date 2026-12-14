package app.kickoff

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * A game's details from ESPN's public game summary (FotMob's data stopped being open to apps in
 * December 2026): lineups placed on the pitch from ESPN's positions, substitutions, goals, each
 * player's stats and the league table; and a competition's knockout bracket, rebuilt from its
 * games' rounds. Given in the same shapes the screens used for FotMob's ([FotMob.Details] and
 * friends), so the screens didn't change. Ids are ESPN's (games, teams, players).
 */
object EspnGame {
    private const val BASE = "https://site.api.espn.com/apis/site/v2/sports/soccer"
    private val json = Json { ignoreUnknownKeys = true }

    /** Everything ESPN has for a game (any competition): lineups, goals, stats, table. */
    fun details(eventId: String): FotMob.Details {
        val root = get("$BASE/all/summary?event=$eventId").obj
        val comp = root["header"].obj["competitions"].arr.firstOrNull()?.obj ?: JsonObject(emptyMap())
        val competitors = comp["competitors"].arr.map { it.obj }
        val homeId = competitors.firstOrNull { it.str("homeAway") == "home" }?.get("team")?.obj?.str("id").orEmpty()
        val awayId = competitors.firstOrNull { it.str("homeAway") == "away" }?.get("team")?.obj?.str("id").orEmpty()
        val colors = competitors.associate { c ->
            c["team"].obj.str("id").orEmpty() to c["team"].obj.str("color")?.let { "#$it" }.orEmpty()
        }.filter { it.key.isNotBlank() && it.value.length == 7 }
        val events = root["keyEvents"].arr.map { it.obj }

        // Substitutions: the player coming on, then the one going off, at a minute ("68'", "45'+2'").
        fun minute(e: JsonObject) = e["clock"].obj.str("displayValue")?.takeWhile { it.isDigit() }?.toIntOrNull()
        val subs = events.filter { it["type"].obj.str("type") == "substitution" }.mapNotNull { e ->
            val p = e["participants"].arr.map { it.obj["athlete"].obj }
            val on = p.getOrNull(0) ?: return@mapNotNull null
            val off = p.getOrNull(1) ?: return@mapNotNull null
            Triple(on, off, minute(e))
        }
        val cameOn = subs.associate { (on, off, min) -> on.str("id").orEmpty() to (min to off.str("displayName").orEmpty()) }
        val wentOff = subs.associate { (_, off, min) -> off.str("id").orEmpty() to min }

        // Goals, without penalty shootout kicks (they're not goals in the score).
        val goals = events.filter { it.str("scoringPlay") == "true" && it.str("shootout") != "true" }.mapNotNull { e ->
            val p = e["participants"].arr.map { it.obj["athlete"].obj }
            val scorer = p.getOrNull(0) ?: return@mapNotNull null
            val type = e["type"].obj.str("text").orEmpty().lowercase()
            val assist = p.getOrNull(1)?.takeIf { "own goal" !in type && "penalty" !in type }
            FotMob.Goal(
                e["clock"].obj.str("displayValue").orEmpty(), scorer.str("displayName").orEmpty(), assist?.str("displayName").orEmpty(),
                e["team"].obj.str("id") == homeId,
                when { "own goal" in type -> "OG"; "penalty" in type -> "pen"; else -> "" },
                scorer.str("id").orEmpty(), assist?.str("id").orEmpty(),
            )
        }

        val stats = mutableMapOf<String, FotMob.PlayerStats>()
        fun side(team: JsonObject?): FotMob.Side? {
            team ?: return null
            val roster = team["roster"].arr.map { it.obj }
            val players = roster.map { r ->
                val a = r["athlete"].obj
                val id = a.str("id").orEmpty()
                val name = a.str("displayName").orEmpty()
                val position = r["position"].obj
                stats[id] = playerStats(r, position.str("displayName").orEmpty())
                fun count(abbr: String) = r["stats"].arr.map { it.obj }.firstOrNull { it.str("abbreviation") == abbr }
                    ?.str("value")?.toDoubleOrNull()?.toInt() ?: 0
                r to FotMob.Player(
                    name, r.str("jersey").orEmpty(), id = id,
                    lastName = a.str("lastName") ?: name.substringAfterLast(' '),
                    cameOn = cameOn[id]?.first ?: if (r.str("subbedIn") == "true") 0 else null,
                    wentOff = wentOff[id] ?: if (r.str("subbedOut") == "true") 0 else null,
                    replaced = cameOn[id]?.second ?: r["subbedInFor"]?.obj?.get("athlete")?.obj?.str("displayName").orEmpty(),
                    yellow = count("YC"), red = count("RC"),
                    role = role(position.str("abbreviation").orEmpty()),
                )
            }
            val starterRows = players.filter { it.first.str("starter") == "true" }
            // By each starter's place in the formation (Opta's numbering, given from when the lineup
            // is out); else from their positions, which before kickoff are only D, M or F.
            val starters = placeByNumber(team.str("formation").orEmpty(),
                starterRows.map { (r, p) -> r.str("formationPlace")?.toIntOrNull() to p })
                ?: place(team.str("formation").orEmpty(), starterRows.map { (r, p) -> r["position"].obj.str("abbreviation").orEmpty() to p })
            return FotMob.Side(team["team"].obj.str("displayName").orEmpty(), team.str("formation").orEmpty(),
                starters, players.filter { it.first.str("starter") != "true" }.map { it.second }, "", emptyList())
        }
        val rosters = root["rosters"].arr.map { it.obj }
        val home = side(rosters.firstOrNull { it.str("homeAway") == "home" })
        val away = side(rosters.firstOrNull { it.str("homeAway") == "away" })
        val lineups = if (home != null && away != null) FotMob.Lineups(home, away).takeIf { it.hasPlayers } else null

        // The table: the group holding one of the two teams (a cup's group stage), else the first.
        val groups = root["standings"].obj["groups"].arr.map { it.obj["standings"].obj["entries"].arr.map { e -> e.obj } }
        val entries = groups.firstOrNull { g -> g.any { it.str("id") in listOf(homeId, awayId) } } ?: groups.firstOrNull().orEmpty()
        val table = entries.mapIndexed { i, e ->
            fun stat(name: String) = e["stats"].arr.map { it.obj }.firstOrNull { it.str("name") == name }?.str("value")?.toDoubleOrNull()?.toInt() ?: 0
            FotMob.TableRow(stat("rank").takeIf { it > 0 } ?: (i + 1), e.str("team").orEmpty(), e.str("id").orEmpty(),
                stat("gamesPlayed"), stat("pointDifferential"), stat("points"))
        }
        return FotMob.Details(lineups, goals, null, if (table.isEmpty()) null else "espn", listOf(homeId, awayId),
            root["header"].obj["league"].obj.str("slug"), colors, stats, table)
    }

    /** Just the lineups, for the "lineups are out" alert (official ones only: ESPN has no predicted). */
    fun lineups(eventId: String): FotMob.Lineups? = details(eventId).lineups

    // ---- lineups on the pitch ----

    /** How far up the pitch a position plays: goalkeeper 0, defenders 1, ... strikers 5. */
    private fun depth(abbr: String): Double {
        val a = abbr.uppercase()
        return when {
            a == "G" || a == "GK" -> 0.0
            a in setOf("LWB", "RWB", "WB") -> 1.5
            a.startsWith("CD") || a in setOf("CB", "LB", "RB", "SW", "D") -> 1.0
            a.startsWith("DM") || a == "CDM" -> 2.0
            a.startsWith("AM") || a == "CAM" -> 4.0
            a in setOf("LW", "RW") -> 4.5
            a.startsWith("CF") || a in setOf("F", "LF", "RF", "ST", "S") -> 5.0
            else -> 3.0   // CM, LM, RM, M...
        }
    }

    /** G, D, M or F from a position ("CD-L" D, "AM" M, "RW" F); "" for a sub ("SUB"). */
    private fun role(abbr: String): String {
        if (abbr.isBlank() || abbr.uppercase().startsWith("SUB")) return ""
        val d = depth(abbr)
        return when { d == 0.0 -> "G"; d <= 1.5 -> "D"; d < 4.5 -> "M"; else -> "F" }
    }

    /** Which side: -1 left, 0 center, 1 right ("LB", "CD-L" left; "RW", "CM-R" right). */
    private fun side(abbr: String): Int {
        val a = abbr.uppercase()
        return when {
            a.endsWith("-L") -> -1
            a.endsWith("-R") -> 1
            a.startsWith("L") -> -2
            a.startsWith("R") -> 2
            else -> 0
        }
    }

    /**
     * Starters placed by their formation place (1 the goalkeeper, 2 the right back... in Opta's
     * numbering, which ESPN uses), or null when the formation isn't one of [LAYOUTS] or the places
     * aren't 1 to 11.
     */
    private fun placeByNumber(formation: String, starters: List<Pair<Int?, FotMob.Player>>): List<FotMob.Player>? {
        val layout = LAYOUTS[formation.filter { it.isDigit() }] ?: return null
        if (starters.size != 11 || starters.mapNotNull { it.first }.sorted() != (1..11).toList()) return null
        return starters.sortedBy { it.first }.map { (n, p) -> layout[n!! - 1].let { (x, y) -> p.copy(x = x, y = y) } }
    }

    /**
     * Where each formation place plays, as (x: 0 the team's left to 1 its right, y: 0.05 own goal
     * to 0.9 attack), places 1 to 11 in order, by formation ("4231" for 4-2-3-1). From Opta's
     * formation layouts as mplsoccer draws them.
     */
    private val LAYOUTS: Map<String, List<Pair<Float, Float>>> = mapOf(
        "442" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.625f to 0.560f, 0.625f to 0.220f, 0.375f to 0.220f, 0.875f to 0.560f, 0.375f to 0.560f, 0.375f to 0.900f, 0.625f to 0.900f, 0.125f to 0.560f),
        "41212" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.500f to 0.390f, 0.625f to 0.220f, 0.375f to 0.220f, 0.700f to 0.560f, 0.500f to 0.730f, 0.375f to 0.900f, 0.625f to 0.900f, 0.300f to 0.560f),
        "433" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.500f to 0.390f, 0.625f to 0.220f, 0.375f to 0.220f, 0.700f to 0.560f, 0.300f to 0.560f, 0.500f to 0.900f, 0.900f to 0.730f, 0.100f to 0.730f),
        "451" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.700f to 0.560f, 0.625f to 0.220f, 0.375f to 0.220f, 0.900f to 0.560f, 0.300f to 0.560f, 0.500f to 0.900f, 0.500f to 0.560f, 0.100f to 0.560f),
        "4411" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.625f to 0.560f, 0.625f to 0.220f, 0.375f to 0.220f, 0.875f to 0.560f, 0.375f to 0.560f, 0.500f to 0.900f, 0.500f to 0.730f, 0.125f to 0.560f),
        "4141" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.500f to 0.390f, 0.625f to 0.220f, 0.375f to 0.220f, 0.875f to 0.560f, 0.625f to 0.560f, 0.500f to 0.900f, 0.375f to 0.560f, 0.125f to 0.560f),
        "4231" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.300f to 0.390f, 0.625f to 0.220f, 0.375f to 0.220f, 0.900f to 0.730f, 0.700f to 0.390f, 0.500f to 0.900f, 0.500f to 0.730f, 0.100f to 0.730f),
        "4321" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.500f to 0.560f, 0.625f to 0.220f, 0.375f to 0.220f, 0.300f to 0.560f, 0.700f to 0.560f, 0.500f to 0.900f, 0.900f to 0.730f, 0.100f to 0.730f),
        "532" to listOf(0.500f to 0.050f, 0.900f to 0.220f, 0.100f to 0.220f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.700f to 0.560f, 0.500f to 0.390f, 0.375f to 0.900f, 0.625f to 0.900f, 0.300f to 0.560f),
        "541" to listOf(0.500f to 0.050f, 0.900f to 0.220f, 0.100f to 0.220f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.875f to 0.560f, 0.625f to 0.560f, 0.500f to 0.900f, 0.375f to 0.560f, 0.125f to 0.560f),
        "352" to listOf(0.500f to 0.050f, 0.900f to 0.390f, 0.100f to 0.390f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.700f to 0.560f, 0.300f to 0.560f, 0.375f to 0.900f, 0.625f to 0.900f, 0.500f to 0.560f),
        "343" to listOf(0.500f to 0.050f, 0.900f to 0.390f, 0.100f to 0.390f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.700f to 0.560f, 0.300f to 0.560f, 0.500f to 0.900f, 0.900f to 0.730f, 0.100f to 0.730f),
        "31312" to listOf(0.500f to 0.050f, 0.700f to 0.475f, 0.300f to 0.475f, 0.300f to 0.192f, 0.500f to 0.192f, 0.700f to 0.192f, 0.500f to 0.333f, 0.500f to 0.475f, 0.500f to 0.758f, 0.700f to 0.900f, 0.300f to 0.900f),
        "4222" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.700f to 0.560f, 0.625f to 0.220f, 0.375f to 0.220f, 0.900f to 0.730f, 0.300f to 0.560f, 0.300f to 0.900f, 0.700f to 0.900f, 0.100f to 0.730f),
        "3511" to listOf(0.500f to 0.050f, 0.900f to 0.390f, 0.100f to 0.390f, 0.300f to 0.220f, 0.700f to 0.220f, 0.500f to 0.220f, 0.700f to 0.560f, 0.300f to 0.560f, 0.500f to 0.900f, 0.500f to 0.730f, 0.500f to 0.390f),
        "3421" to listOf(0.500f to 0.050f, 0.875f to 0.390f, 0.125f to 0.390f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.625f to 0.390f, 0.375f to 0.390f, 0.500f to 0.900f, 0.625f to 0.730f, 0.375f to 0.730f),
        "3412" to listOf(0.500f to 0.050f, 0.900f to 0.390f, 0.100f to 0.390f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.700f to 0.560f, 0.300f to 0.560f, 0.500f to 0.730f, 0.700f to 0.900f, 0.300f to 0.900f),
        "3142" to listOf(0.500f to 0.050f, 0.875f to 0.560f, 0.125f to 0.560f, 0.500f to 0.220f, 0.700f to 0.220f, 0.300f to 0.220f, 0.625f to 0.560f, 0.500f to 0.390f, 0.700f to 0.900f, 0.300f to 0.900f, 0.375f to 0.560f),
        "31213" to listOf(0.500f to 0.050f, 0.700f to 0.560f, 0.300f to 0.560f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.500f to 0.730f, 0.500f to 0.390f, 0.500f to 0.900f, 0.900f to 0.730f, 0.100f to 0.730f),
        "4132" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.500f to 0.390f, 0.625f to 0.220f, 0.375f to 0.220f, 0.875f to 0.730f, 0.500f to 0.730f, 0.700f to 0.900f, 0.300f to 0.900f, 0.125f to 0.730f),
        "424" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.700f to 0.390f, 0.625f to 0.220f, 0.375f to 0.220f, 0.875f to 0.730f, 0.300f to 0.390f, 0.625f to 0.900f, 0.375f to 0.900f, 0.125f to 0.730f),
        "4312" to listOf(0.500f to 0.050f, 0.875f to 0.220f, 0.125f to 0.220f, 0.500f to 0.560f, 0.625f to 0.220f, 0.375f to 0.220f, 0.700f to 0.560f, 0.500f to 0.730f, 0.625f to 0.900f, 0.375f to 0.900f, 0.300f to 0.560f),
        "3241" to listOf(0.500f to 0.050f, 0.625f to 0.390f, 0.375f to 0.390f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.625f to 0.730f, 0.375f to 0.730f, 0.500f to 0.900f, 0.875f to 0.730f, 0.125f to 0.730f),
        "3331" to listOf(0.500f to 0.050f, 0.700f to 0.390f, 0.300f to 0.390f, 0.300f to 0.220f, 0.500f to 0.220f, 0.700f to 0.220f, 0.500f to 0.730f, 0.500f to 0.390f, 0.500f to 0.900f, 0.900f to 0.560f, 0.100f to 0.560f),
    )

    /**
     * Each starter's place on a pitch with the goalkeeper at the bottom (x 0 left to 1 right, y 0 to
     * 1 up), from their positions: by depth into the formation's lines ("4-2-3-1": 4, 2, 3, 1), each
     * line ordered left to right. With no formation, or positions that don't add up to it, the
     * players stay off the pitch (the screen lists them instead).
     */
    private fun place(formation: String, starters: List<Pair<String, FotMob.Player>>): List<FotMob.Player> {
        val lines = formation.split('-').mapNotNull { it.trim().toIntOrNull() }
        val keeper = starters.filter { depth(it.first) == 0.0 }
        val outfield = starters.filter { depth(it.first) > 0.0 }.sortedWith(compareBy({ depth(it.first) }, { side(it.first) }))
        if (lines.isEmpty() || lines.sum() != outfield.size || keeper.size != 1) return starters.map { it.second }
        val placed = mutableListOf(keeper.first().second.copy(x = 0.5f, y = 0.05f))
        var from = 0
        lines.forEachIndexed { k, n ->
            val line = outfield.subList(from, from + n).sortedBy { side(it.first) }
            from += n
            val y = if (lines.size == 1) 0.6f else 0.3f + 0.6f * k / (lines.size - 1)
            line.forEachIndexed { i, (_, p) -> placed += p.copy(x = (i + 1f) / (n + 1f), y = y) }
        }
        return placed
    }

    // ---- player stats ----

    private val STAT_NAMES = linkedMapOf(
        "G" to "Goals", "A" to "Assists", "SHOT" to "Shots", "SOG" to "Shots on target",
        "SV" to "Saves", "SHF" to "Shots faced", "OFF" to "Offsides",
        "FC" to "Fouls committed", "FA" to "Was fouled", "YC" to "Yellow cards", "RC" to "Red cards", "OG" to "Own goals",
    )

    /** A player's stats in this game, as one group (none for a player who didn't play). */
    private fun playerStats(r: JsonObject, position: String): FotMob.PlayerStats {
        val values = r["stats"].arr.map { it.obj }.associate { it.str("abbreviation").orEmpty() to it.str("displayValue").orEmpty() }
        val played = values["APP"] != "0"
        val keeper = "SV" in values
        val shown = STAT_NAMES.mapNotNull { (abbr, label) ->
            val v = values[abbr] ?: return@mapNotNull null
            if (!keeper && abbr == "SHF") null else FotMob.Stat(label, v)
        }
        return FotMob.PlayerStats(position.takeIf { it != "Substitute" }.orEmpty(),
            if (played && shown.isNotEmpty()) listOf(FotMob.StatGroup("Match stats", shown)) else emptyList())
    }

    // ---- knockout bracket ----

    private val KNOCKOUT = Regex("final|semi|quarter|round of|play-?off|play-?in|knockout|3rd|third", RegexOption.IGNORE_CASE)
    private fun slugify(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    /**
     * A competition's knockout rounds (ESPN [slug], e.g. "concacaf.womens.championship"), each with
     * its ties: the two teams, the aggregate score once started, the winner, and each game (legs).
     * Rounds starting after [untilMillis] are left out (the bracket so far, up to a game). Empty for
     * leagues without knockout rounds.
     */
    fun knockout(slug: String, untilMillis: Long? = null): List<FotMob.Round> {
        if (slug.isBlank()) return emptyList()
        val fmt = DateTimeFormatter.ofPattern("yyyyMM")
        val first = get("$BASE/$slug/scoreboard").obj
        // The season's rounds, with their dates: e.g. Quarterfinals, Semifinals, Final.
        val rounds = first["leagues"].arr.firstOrNull()?.obj?.get("calendar").arr.flatMap { it.obj["entries"].arr.map { e -> e.obj } }
            .filter { KNOCKOUT.containsMatchIn(it.str("label").orEmpty()) && !it.str("label").orEmpty().contains("group", true) }
        if (rounds.isEmpty()) return emptyList()
        fun instant(s: String?) = s?.let { runCatching { OffsetDateTime.parse(it.replace("Z", ":00Z")).toInstant() }.getOrNull() ?: runCatching { Instant.parse(it) }.getOrNull() }
        val starts = rounds.mapNotNull { instant(it.str("startDate")) }
        val ends = rounds.mapNotNull { instant(it.str("endDate")) }
        if (starts.isEmpty() || ends.isEmpty()) return emptyList()
        // The months the knockout rounds span (ESPN's league scoreboard takes a month at a time).
        val lastMonth = YearMonth.from(ends.max().atOffset(ZoneOffset.UTC))
        val firstGame = mutableListOf<Instant>()
        val events = generateSequence(YearMonth.from(starts.max().atOffset(ZoneOffset.UTC)).minusMonths(6)) { it.plusMonths(1) }
            .takeWhile { !it.isAfter(lastMonth) }.toList().takeLast(8)
            .flatMap { m -> runCatching { get("$BASE/$slug/scoreboard?dates=${fmt.format(m)}&limit=500").obj["events"].arr.map { it.obj } }.getOrDefault(emptyList()) }
            .distinctBy { it.str("id") }
        return rounds.mapNotNull { r ->
            val label = r.str("label").orEmpty()
            val games = events.filter { it["season"].obj.str("slug") == slugify(label) }.mapNotNull { game(it) }.sortedBy { it.startMillis }
            if (games.isEmpty()) return@mapNotNull null
            if (untilMillis != null && games.first().startMillis > untilMillis + 6 * 3600_000L) return@mapNotNull null
            firstGame += Instant.ofEpochMilli(games.first().startMillis)
            // A tie: the games between the same two teams in the round (two legs, or one game).
            val ties = games.groupBy { setOf(it.homeId, it.awayId) }.values.map { legs ->
                val t = legs.first()
                val started = legs.filter { it.started }
                fun goals(team: String) = started.sumOf { g -> (if (g.homeId == team) g.homeScore else g.awayScore)?.toIntOrNull() ?: 0 }
                FotMob.Tie(t.home, t.away, t.homeId, t.awayId,
                    if (started.isEmpty()) null else goals(t.homeId), if (started.isEmpty()) null else goals(t.awayId),
                    winner(legs, if (started.isEmpty()) 0 else goals(t.homeId) - goals(t.awayId), t.homeId, t.awayId), 1, t.startMillis,
                    legs.map { FotMob.TieGame(it.id, it.home, it.away, it.homeScore, it.awayScore, it.startMillis, it.started, it.finished) })
            }
            FotMob.Round(label, ties)
        }
    }

    /**
     * Who went through, once every leg is over: more goals over the legs, else (level on aggregate:
     * extra time or penalties in the last leg) the last leg's winner. None while a leg is to come.
     */
    private fun winner(legs: List<Game>, diff: Int, homeId: String, awayId: String): String? = when {
        legs.any { !it.finished } -> null
        diff > 0 -> homeId
        diff < 0 -> awayId
        else -> legs.last().winnerId
    }

    private class Game(
        val id: String, val home: String, val away: String, val homeId: String, val awayId: String,
        val homeScore: String?, val awayScore: String?, val startMillis: Long, val started: Boolean, val finished: Boolean,
        val winnerId: String?,
    )

    private fun game(e: JsonObject): Game? {
        val c = e["competitions"].arr.firstOrNull()?.obj ?: return null
        val teams = c["competitors"].arr.map { it.obj }
        val h = teams.firstOrNull { it.str("homeAway") == "home" } ?: return null
        val a = teams.firstOrNull { it.str("homeAway") == "away" } ?: return null
        val state = c["status"].obj["type"].obj.str("state") ?: e["status"].obj["type"].obj.str("state")
        val time = runCatching { OffsetDateTime.parse(e.str("date")!!).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(e.str("date")!!.replace("Z", ":00Z")).toEpochMilli() }.getOrNull() ?: return null
        val started = state == "in" || state == "post"
        return Game(e.str("id") ?: return null, h["team"].obj.str("displayName").orEmpty(), a["team"].obj.str("displayName").orEmpty(),
            h["team"].obj.str("id").orEmpty(), a["team"].obj.str("id").orEmpty(),
            if (started) h.str("score") else null, if (started) a.str("score") else null, time, started, state == "post",
            teams.firstOrNull { it.str("winner") == "true" }?.get("team")?.obj?.str("id"))
    }

    // ---- http / json ----

    private fun get(url: String): JsonElement {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "Kickoff/1.0")
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            val body = conn.inputStream.bufferedReader().readText()
            return if (body.isBlank()) JsonObject(emptyMap()) else json.parseToJsonElement(body)
        } finally {
            conn.disconnect()
        }
    }

    private val JsonElement?.obj get() = this as? JsonObject ?: JsonObject(emptyMap())
    private val JsonElement?.arr get() = this as? JsonArray ?: JsonArray(emptyList())
    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
}
