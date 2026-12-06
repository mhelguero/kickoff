package app.kickoff

import android.content.Context
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Players' photos: ESPN's when it has one (few players), else FotMob's, found by searching FotMob for
 * the player (see [FotMob.playerPhoto]). Which photo a player has is saved on the phone, so each
 * player is looked up once; a player with none is looked up again after a week.
 */
object PlayerPhotos {
    private const val PREFS = "player_photos_2"   // "_2": looked up again with the better name matching
    private const val RETRY_MS = 7 * 24 * 3600_000L
    private val gate = Semaphore(4)   // a lineup asks for 40 photos at once: a few searches at a time

    /** Call off the main thread. [team]: the team they play for in this game. */
    suspend fun load(context: Context, p: FotMob.Player, team: String): ImageBitmap? {
        if (p.id.isBlank()) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(p.id, null)
        if (saved != null && saved.startsWith("http")) Logos.load(context, saved)?.let { return it }
        if (saved != null && saved.startsWith("none:") &&
            System.currentTimeMillis() - (saved.removePrefix("none:").toLongOrNull() ?: 0L) < RETRY_MS) return null
        return gate.withPermit {
            Logos.load(context, p.photo)?.let {
                prefs.edit().putString(p.id, p.photo).apply()
                return@withPermit it
            }
            // A failed search (no connection) is tried again next time; "no such player" waits a week.
            val url = runCatching { FotMob.playerPhoto(p.name, team) }.getOrElse { return@withPermit null }
            val image = url?.let { Logos.load(context, it) }
            if (image != null) prefs.edit().putString(p.id, url).apply()
            else if (url == null) prefs.edit().putString(p.id, "none:${System.currentTimeMillis()}").apply()
            image
        }
    }
}
