# Octo voice relay

Lets Gemini (as a custom connected app), or any other MCP client, play music in the Octo app on your phone:
"play Nothing Was the Same on Octo".

```
Gemini ──MCP/HTTPS──▶ voice relay ──encrypted Web Push──▶ ntfy (UnifiedPush) ──▶ Octo on the phone
                                                                                    │
                                    same lookup as "Hey Google, play … on Octo" ◀───┘
```

Android Auto and "Hey Google, play … on Octo" already work without this: Octo answers the system's
`MEDIA_PLAY_FROM_SEARCH` and Media3 voice searches itself. The relay is only for assistants that call
tools on a server instead, like Gemini's connected apps.

## What it does

- **MCP tools:** `play_music(query, kind, artist, album, title)`, `pause_music`, `resume_music`, `skip_next`
  and `skip_previous`, served over streamable HTTP at `RELAY_MCP_PATH`.
- **Push:** each command is encrypted for the paired phone (RFC 8291 Web Push, `aes128gcm`) and sent to its
  UnifiedPush endpoint with a 120-second TTL. The phone ignores anything that doesn't decrypt with its own
  keys, and anything older than two minutes, so a command queued while the phone was offline doesn't start
  music hours later.
- **Pairing:** `/setup?token=<RELAY_PAIR_TOKEN>` shows an `octo-relay://pair?...` link and QR code. Octo asks
  before it pairs, registers with the phone's UnifiedPush distributor, and posts its endpoint and keys to
  `/register`. One phone at a time: pairing another replaces it.

## Setup

1. **Run the relay** beside Octo. See `compose.example.yml`. It needs a public HTTPS name, because Gemini
   reaches it from Google's servers. Put it behind your existing reverse proxy.
2. **On the phone:** install a UnifiedPush distributor. [ntfy](https://f-droid.org/packages/io.heckel.ntfy/)
   works, either with ntfy.sh or with your own ntfy server. Install an Octo build that includes the relay
   (from the `feature/voice-and-auto` branch).
3. **Open `https://<relay>/setup?token=<RELAY_PAIR_TOKEN>` on the phone** and tap the pair link, or scan the
   QR code. Allow it in Octo.
4. **Android settings → Apps → Octo → Battery → Unrestricted.** Android won't let an app start playback
   from the background otherwise.
5. **Add it to Gemini:** at gemini.google.com, go to Settings → Connected apps → Add a custom app, and enter
   `https://<relay><RELAY_MCP_PATH>`. Custom apps are added on the web and then work in the phone app too. They
   need Gemini Apps Activity on, and may be limited to some accounts and regions. Send one test prompt in
   the Gemini app and choose **Always allow**, so voice requests don't stop at a confirmation.

## Security notes

- `/register` and `/setup` need `RELAY_PAIR_TOKEN`. Anyone with it can pair their own phone in place of
  yours. They can't control yours.
- The MCP endpoint is protected only by `RELAY_MCP_TOKEN` (a bearer token) or an unguessable
  `RELAY_MCP_PATH`. Someone who finds it can play, pause and skip your music, and nothing else.
- The push service (e.g. ntfy.sh) sees only encrypted bytes, their size and timing.

## Development

```
pip install -r requirements.txt
RELAY_PUBLIC_URL=http://192.168.1.5:8099 RELAY_PAIR_TOKEN=dev RELAY_DATA_DIR=./data python relay.py
```

The app accepts a plain `http://` relay only on local addresses (`192.168.*`, `10.*`, `*.local`, `localhost`).
