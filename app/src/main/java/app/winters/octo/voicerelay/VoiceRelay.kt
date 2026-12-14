package app.winters.octo.voicerelay

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.winters.octo.connection.phoneTls
import app.winters.octo.playback.OctoPlaybackService
import app.winters.octo.playback.PLAY_FROM_SEARCH
import app.winters.octo.playback.playFromSearchArgs
import java.io.IOException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.unifiedpush.android.connector.data.PushEndpoint

internal const val RELAY_LOG = "OctoVoiceRelay"

// Where the phone is paired: the relay's address and the token it was
// given, and the push endpoint last told to it. Kept apart from the rest of
// Octo's settings, so the relay can be removed without touching them.
internal class RelayStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("voice_relay", Context.MODE_PRIVATE)

    val url: String? get() = prefs.getString("url", null)
    val token: String? get() = prefs.getString("token", null)
    val paired: Boolean get() = url != null && token != null

    fun pair(url: String, token: String) = prefs.edit { putString("url", url).putString("token", token) }

    fun unpair() = prefs.edit { clear() }

    fun saveEndpoint(endpoint: String, pubKey: String, auth: String) =
        prefs.edit { putString("endpoint", endpoint).putString("p256dh", pubKey).putString("auth", auth) }

    fun clearEndpoint() = prefs.edit { remove("endpoint").remove("p256dh").remove("auth") }

    // The endpoint and its keys, when there is one.
    fun endpoint(): Triple<String, String, String>? {
        val endpoint = prefs.getString("endpoint", null) ?: return null
        val pubKey = prefs.getString("p256dh", null) ?: return null
        val auth = prefs.getString("auth", null) ?: return null
        return Triple(endpoint, pubKey, auth)
    }
}

internal object RelayRegistrar {
    // With the phone's trust, like the app's other clients of their own.
    private val http by lazy { OkHttpClient.Builder().phoneTls().build() }

    // Keeps a new endpoint and tells the paired relay where, and with which
    // keys, to send. An endpoint without keys could only carry plain
    // messages, which the phone ignores, so it is not offered.
    fun onEndpoint(context: Context, endpoint: PushEndpoint) {
        val keys = endpoint.pubKeySet
        if (keys == null) {
            Log.w(RELAY_LOG, "The push distributor gave no encryption keys; the relay can't be used with it.")
            return
        }
        val store = RelayStore(context)
        store.saveEndpoint(endpoint.url, keys.pubKey, keys.auth)
        announce(store)
    }

    // Tells the paired relay the endpoint kept, if both are known.
    fun announce(store: RelayStore) {
        val url = store.url ?: return
        val token = store.token ?: return
        val (endpoint, pubKey, auth) = store.endpoint() ?: return
        val body = buildJsonObject {
            put("endpoint", endpoint)
            put("p256dh", pubKey)
            put("auth", auth)
        }.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url("$url/register")
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        http.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(RELAY_LOG, "Couldn't reach the relay to register: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { if (!it.isSuccessful) Log.w(RELAY_LOG, "The relay refused the registration: HTTP ${it.code}") }
            }
        })
    }
}

// Carries out a relay command on the playback service, over a connection of
// its own that is let go once the command is sent, so it never holds the
// service up or changes what the app's own screens hold.
internal object RelayPlayer {
    private const val LET_GO_MS = 3_000L

    fun run(context: Context, command: RelayCommand) {
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).post {
            val token = SessionToken(app, ComponentName(app, OctoPlaybackService::class.java))
            val pending = MediaController.Builder(app, token).buildAsync()
            pending.addListener({
                val controller = runCatching { pending.get() }.getOrNull()
                if (controller == null) {
                    Log.w(RELAY_LOG, "Couldn't reach the player for a relay command")
                    return@addListener
                }
                when (command) {
                    is RelayCommand.Play -> {
                        val result = controller.sendCustomCommand(PLAY_FROM_SEARCH, playFromSearchArgs(command.query, extrasOf(command)))
                        // Held until the service has answered whether
                        // something plays.
                        result.addListener({ controller.release() }, ContextCompat.getMainExecutor(app))
                        return@addListener
                    }
                    RelayCommand.Pause -> controller.pause()
                    RelayCommand.Resume -> {
                        controller.prepare()
                        controller.play()
                    }
                    RelayCommand.Next -> controller.seekToNext()
                    RelayCommand.Previous -> controller.seekToPrevious()
                }
                Handler(Looper.getMainLooper()).postDelayed({ controller.release() }, LET_GO_MS)
            }, ContextCompat.getMainExecutor(app))
        }
    }

    // The names the relay picked out, as the assistant's own extras.
    private fun extrasOf(play: RelayCommand.Play): Bundle = Bundle().apply {
        play.focus?.let { putString(MediaStore.EXTRA_MEDIA_FOCUS, it) }
        play.artist?.let { putString(MediaStore.EXTRA_MEDIA_ARTIST, it) }
        play.album?.let { putString(MediaStore.EXTRA_MEDIA_ALBUM, it) }
        play.title?.let { putString(MediaStore.EXTRA_MEDIA_TITLE, it) }
    }
}
