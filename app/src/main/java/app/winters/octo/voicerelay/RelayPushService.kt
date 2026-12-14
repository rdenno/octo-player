package app.winters.octo.voicerelay

import android.util.Log
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

// Hears the relay through the phone's UnifiedPush distributor (ntfy, for
// one). Only messages that decrypt with this phone's keys are acted on: a
// plain message could have been sent by anyone who knows the endpoint.
class RelayPushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        if (!RelayStore(this).paired) return
        RelayRegistrar.onEndpoint(this, endpoint)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        if (!RelayStore(this).paired) return
        if (!message.decrypted) {
            Log.w(RELAY_LOG, "Ignored a relay message that wasn't encrypted for this phone")
            return
        }
        val command = parseRelayCommand(message.content, System.currentTimeMillis())
        if (command == null) {
            Log.w(RELAY_LOG, "Ignored a relay message that was stale or not understood")
            return
        }
        RelayPlayer.run(this, command)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w(RELAY_LOG, "Push registration failed: $reason")
    }

    override fun onUnregistered(instance: String) {
        RelayStore(this).clearEndpoint()
    }
}
