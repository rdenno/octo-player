package app.winters.octo.voicerelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// A relay message is acted on only when it is fresh and names a command,
// and a pairing link only when its relay is reached over HTTPS.
class RelayProtocolTest {
    private val now = 1_800_000_000_000L

    private fun parse(json: String) = parseRelayCommand(json.toByteArray(), now)

    @Test fun aPlayCarriesWhatTheAssistantNamed() {
        val command = parse("""{"v":1,"cmd":"play","query":" Nothing Was the Same ","focus":"album","artist":"Drake","ts":$now}""")
        assertEquals(RelayCommand.Play("Nothing Was the Same", "vnd.android.cursor.item/album", "Drake", null, null), command)
    }

    @Test fun aPlayWithNoWordsShufflesEverything() {
        assertEquals(RelayCommand.Play("", null, null, null, null), parse("""{"cmd":"play","ts":$now}"""))
    }

    @Test fun transportCommands() {
        assertEquals(RelayCommand.Pause, parse("""{"cmd":"pause","ts":$now}"""))
        assertEquals(RelayCommand.Resume, parse("""{"cmd":"resume","ts":$now}"""))
        assertEquals(RelayCommand.Next, parse("""{"cmd":"next","ts":$now}"""))
        assertEquals(RelayCommand.Previous, parse("""{"cmd":"previous","ts":$now}"""))
    }

    @Test fun aCommandHeardLateIsDropped() {
        assertNull(parse("""{"cmd":"play","query":"x","ts":${now - RELAY_MAX_AGE_MS - 1}}"""))
        assertNull(parse("""{"cmd":"play","query":"x","ts":${now + RELAY_MAX_AGE_MS + 1}}"""))
    }

    @Test fun nonsenseIsDropped() {
        assertNull(parse("not json"))
        assertNull(parse("""{"cmd":"format-disk","ts":$now}"""))
        assertNull(parse("""{"cmd":"play"}"""))
        assertNull(parse("""{"v":2,"cmd":"pause","ts":$now}"""))
    }

    @Test fun aPairingLinkNeedsHttpsAndAToken() {
        assertEquals(
            RelayLink.Connect("https://relay.example.com", "abc"),
            parseRelayLink("octo-relay://pair?url=https%3A%2F%2Frelay.example.com%2F&token=abc"),
        )
        assertNull(parseRelayLink("octo-relay://pair?url=http%3A%2F%2Frelay.example.com&token=abc"))
        assertNull(parseRelayLink("octo-relay://pair?url=https%3A%2F%2Frelay.example.com"))
        assertNull(parseRelayLink("octo://pair?url=https%3A%2F%2Frelay.example.com&token=abc"))
        assertEquals(RelayLink.Connect("http://192.168.1.5:8099", "t"), parseRelayLink("octo-relay://pair?url=http%3A%2F%2F192.168.1.5%3A8099&token=t"))
        assertEquals(RelayLink.Unpair, parseRelayLink("octo-relay://unpair"))
    }
}
