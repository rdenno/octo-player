package app.winters.octo.voicerelay

import java.net.URI
import java.net.URLDecoder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// The voice relay: an optional, off-by-default way for an assistant that
// cannot reach the phone itself (Gemini's connected apps, through an MCP
// server beside Octo) to play music here. The relay server sends a command
// as an encrypted Web Push message through UnifiedPush; this package turns
// it into the same request a spoken "play ... on Octo" makes, so both reach
// the player the same way. Nothing here runs until the phone is paired.

// What a relay message asks for.
sealed interface RelayCommand {
    // Something to find and play, as the assistant named it.
    data class Play(
        val query: String,
        val focus: String?,
        val artist: String?,
        val album: String?,
        val title: String?,
    ) : RelayCommand
    data object Pause : RelayCommand
    data object Resume : RelayCommand
    data object Next : RelayCommand
    data object Previous : RelayCommand
}

// A message as the relay sends it. `ts` is when it was sent, in ms since the
// epoch: a push service keeps messages for a phone that is offline, and a
// "play" heard hours late must not start music.
@Serializable
internal data class RelayMessage(
    val v: Int = 1,
    val cmd: String,
    val query: String? = null,
    val focus: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val title: String? = null,
    val ts: Long,
)

// How old a command may be when it arrives and still be carried out.
const val RELAY_MAX_AGE_MS = 120_000L

private val relayJson = Json { ignoreUnknownKeys = true }

// The command in a relay message's bytes, or null when it is not one, is
// too old (or from too far in the future, a wrong clock), or names nothing.
fun parseRelayCommand(bytes: ByteArray, nowMs: Long): RelayCommand? {
    val message = runCatching { relayJson.decodeFromString(RelayMessage.serializer(), bytes.decodeToString()) }.getOrNull()
        ?: return null
    if (message.v != 1) return null
    if (kotlin.math.abs(nowMs - message.ts) > RELAY_MAX_AGE_MS) return null
    return when (message.cmd) {
        "play" -> {
            val query = message.query?.trim().orEmpty()
            RelayCommand.Play(
                query,
                message.focus?.let(::focusType),
                message.artist?.trim()?.ifEmpty { null },
                message.album?.trim()?.ifEmpty { null },
                message.title?.trim()?.ifEmpty { null },
            )
        }
        "pause" -> RelayCommand.Pause
        "resume" -> RelayCommand.Resume
        "next" -> RelayCommand.Next
        "previous" -> RelayCommand.Previous
        else -> null
    }
}

// The relay's word for what a request names, as the assistant's own
// MediaStore focus type (what CarVoice reads).
private fun focusType(word: String): String? = when (word.lowercase()) {
    "artist" -> "vnd.android.cursor.item/artist"
    "album" -> "vnd.android.cursor.item/album"
    "song", "track" -> "vnd.android.cursor.item/audio"
    else -> null
}

// A pairing link from the relay's setup page:
// octo-relay://pair?url=https%3A%2F%2Frelay.example&token=... , or
// octo-relay://unpair to stop.
sealed interface RelayLink {
    data class Connect(val url: String, val token: String) : RelayLink
    data object Unpair : RelayLink
}

fun parseRelayLink(link: String): RelayLink? {
    val uri = runCatching { URI(link) }.getOrNull() ?: return null
    if (uri.scheme != RELAY_SCHEME) return null
    return when (uri.host) {
        "unpair" -> RelayLink.Unpair
        "pair" -> {
            val params = uri.rawQuery.orEmpty().split('&').mapNotNull { part ->
                val at = part.indexOf('=')
                if (at <= 0) null else part.substring(0, at) to URLDecoder.decode(part.substring(at + 1), "UTF-8")
            }.toMap()
            val url = params["url"]?.trim()?.trimEnd('/') ?: return null
            val token = params["token"]?.trim()?.ifEmpty { null } ?: return null
            // Commands carry what is played, so only over HTTPS, except to a
            // relay on this network's own addresses while testing.
            val target = runCatching { URI(url) }.getOrNull() ?: return null
            val local = target.host == "localhost" || target.host?.endsWith(".local") == true ||
                target.host?.startsWith("192.168.") == true || target.host?.startsWith("10.") == true
            if (target.scheme != "https" && !(target.scheme == "http" && local)) return null
            RelayLink.Connect(url, token)
        }
        else -> null
    }
}

const val RELAY_SCHEME = "octo-relay"
