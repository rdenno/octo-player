package app.winters.octo.voicerelay

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Toast
import java.net.URI
import org.unifiedpush.android.connector.UnifiedPush

// Opened by a pairing link from the relay's setup page. Asks first, since
// a paired relay can start and stop music on this phone, then registers
// with the phone's UnifiedPush distributor; the endpoint reaches the relay
// once the distributor hands it over (RelayPushService).
class RelayPairActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val link = intent?.dataString?.let(::parseRelayLink)
        when (link) {
            is RelayLink.Connect -> askToPair(link)
            RelayLink.Unpair -> askToUnpair()
            null -> {
                Toast.makeText(this, "That voice relay link isn't one Octo can use.", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    private fun askToPair(link: RelayLink.Connect) {
        val host = runCatching { URI(link.url).host }.getOrNull() ?: link.url
        AlertDialog.Builder(this)
            .setTitle("Let a voice relay control Octo?")
            .setMessage("$host will be able to play, pause and skip music on this phone when you ask your assistant. You can turn this off with the relay's unpair link.")
            .setPositiveButton("Allow") { _, _ -> pair(link) }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun pair(link: RelayLink.Connect) {
        val store = RelayStore(this)
        store.pair(link.url, link.token)
        UnifiedPush.tryUseCurrentOrDefaultDistributor(this) { found ->
            if (found) {
                UnifiedPush.register(this)
                // A distributor that already gave an endpoint may not give it
                // again; the new relay hears of the one kept.
                RelayRegistrar.announce(store)
                Toast.makeText(this, "Voice relay paired.", Toast.LENGTH_LONG).show()
            } else {
                store.unpair()
                Toast.makeText(this, "Install a UnifiedPush app such as ntfy first, then open the link again.", Toast.LENGTH_LONG).show()
            }
            finish()
        }
    }

    private fun askToUnpair() {
        AlertDialog.Builder(this)
            .setTitle("Stop the voice relay?")
            .setMessage("Your assistant will no longer be able to control Octo through the relay.")
            .setPositiveButton("Stop") { _, _ ->
                UnifiedPush.unregister(this)
                RelayStore(this).unpair()
                Toast.makeText(this, "Voice relay stopped.", Toast.LENGTH_LONG).show()
                finish()
            }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
