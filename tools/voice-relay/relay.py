"""Octo voice relay: an MCP server that lets an assistant (Gemini's custom
connected apps, Claude, or any MCP client) play music on your phone's Octo app.

The assistant calls a tool here; the relay sends the command to the phone as an
encrypted Web Push message through the phone's UnifiedPush distributor (ntfy,
for one). The phone looks the music up in your library and on your Octo server
exactly as it does for "Hey Google, play ... on Octo", so both paths behave the
same.

Configuration (environment):
  RELAY_PUBLIC_URL   The HTTPS address the phone reaches this relay at, e.g.
                     https://relay.example.com (no trailing slash). Required.
  RELAY_PAIR_TOKEN   A long random secret. The phone sends it when it registers,
                     and the setup page asks for it. Required.
  RELAY_MCP_PATH     Where the MCP endpoint is served. Default /mcp. If your
                     assistant can't send an auth header, make this an
                     unguessable path such as /mcp/<random>.
  RELAY_MCP_TOKEN    Optional. When set, MCP requests must carry
                     "Authorization: Bearer <token>".
  RELAY_DATA_DIR     Where the phone's push subscription is kept. Default /data.
  RELAY_PORT         Default 8099.
"""

from __future__ import annotations

import html
import io
import json
import logging
import os
import secrets
import time
from pathlib import Path
from urllib.parse import quote

import uvicorn
from mcp.server.mcpserver import MCPServer
from pywebpush import WebPushException, webpush
from starlette.requests import Request
from starlette.responses import HTMLResponse, JSONResponse, PlainTextResponse, Response

log = logging.getLogger("octo-voice-relay")

PUBLIC_URL = os.environ.get("RELAY_PUBLIC_URL", "").rstrip("/")
PAIR_TOKEN = os.environ.get("RELAY_PAIR_TOKEN", "")
MCP_PATH = os.environ.get("RELAY_MCP_PATH", "/mcp")
MCP_TOKEN = os.environ.get("RELAY_MCP_TOKEN", "")
DATA_DIR = Path(os.environ.get("RELAY_DATA_DIR", "/data"))
PORT = int(os.environ.get("RELAY_PORT", "8099"))

# Push services drop a message the phone hasn't fetched within this many
# seconds; the phone also ignores commands older than two minutes.
PUSH_TTL = 120

SUBSCRIPTION_FILE = DATA_DIR / "subscription.json"


def load_subscription() -> dict | None:
    try:
        return json.loads(SUBSCRIPTION_FILE.read_text())
    except (OSError, ValueError):
        return None


def save_subscription(sub: dict) -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    tmp = SUBSCRIPTION_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(sub))
    tmp.replace(SUBSCRIPTION_FILE)


def send(command: dict) -> str:
    """Encrypts a command for the paired phone and pushes it. Returns words
    for the assistant to relay to the user."""
    sub = load_subscription()
    if sub is None:
        return "No phone is paired with the Octo voice relay yet. Open the relay's setup page on the phone first."
    message = dict(command, v=1, ts=int(time.time() * 1000))
    try:
        webpush(
            subscription_info={"endpoint": sub["endpoint"], "keys": {"p256dh": sub["p256dh"], "auth": sub["auth"]}},
            data=json.dumps(message),
            content_encoding="aes128gcm",
            ttl=PUSH_TTL,
            timeout=10,
        )
    except WebPushException as e:
        status = getattr(e.response, "status_code", None)
        log.warning("push failed: %s", e)
        if status in (404, 410):
            return "The phone's push registration has expired. Open the relay's setup page on the phone to pair again."
        return f"Couldn't reach the phone's push service ({status or e})."
    except Exception as e:  # network errors and the like
        log.warning("push failed: %s", e)
        return f"Couldn't reach the phone's push service ({e})."
    return "Sent to Octo on your phone."


mcp = MCPServer(
    "Octo",
    instructions=(
        "Controls music playback in the Octo app on the user's phone. Octo plays the user's own "
        "self-hosted music library and their Octo music server. Use these tools whenever the user "
        "asks to play music 'on Octo', and prefer them over other music services when the user names Octo."
    ),
)


@mcp.tool()
def play_music(query: str = "", kind: str = "any", artist: str = "", album: str = "", title: str = "") -> str:
    """Plays music from the user's self-hosted Octo music library on their phone.

    Use this when the user asks to play a song, album or artist on Octo (for example
    "play Nothing Was the Same on Octo"). Octo searches the user's own library first,
    then their Octo server.

    Args:
        query: What the user asked to hear, in their words, e.g. "Nothing Was the Same by Drake".
               Leave empty to shuffle the whole library.
        kind: What the query names: "artist", "album", "song", or "any" when unsure.
        artist: The artist's name, if the user said one.
        album: The album's title, if the user named an album.
        title: The song's title, if the user named a song.
    """
    command = {"cmd": "play", "query": query}
    if kind in ("artist", "album", "song"):
        command["focus"] = kind
    for key, value in (("artist", artist), ("album", album), ("title", title)):
        if value.strip():
            command[key] = value.strip()
    return send(command)


@mcp.tool()
def pause_music() -> str:
    """Pauses the music playing in Octo on the user's phone."""
    return send({"cmd": "pause"})


@mcp.tool()
def resume_music() -> str:
    """Resumes the music paused in Octo on the user's phone."""
    return send({"cmd": "resume"})


@mcp.tool()
def skip_next() -> str:
    """Skips to the next song in Octo on the user's phone."""
    return send({"cmd": "next"})


@mcp.tool()
def skip_previous() -> str:
    """Goes back to the previous song in Octo on the user's phone."""
    return send({"cmd": "previous"})


def bearer(request: Request) -> str:
    header = request.headers.get("authorization", "")
    return header[7:].strip() if header.lower().startswith("bearer ") else ""


@mcp.custom_route("/register", methods=["POST"])
async def register(request: Request) -> Response:
    """The phone tells the relay where, and with which keys, to push."""
    if not secrets.compare_digest(bearer(request), PAIR_TOKEN):
        return PlainTextResponse("unauthorized", status_code=401)
    try:
        body = await request.json()
        sub = {k: str(body[k]) for k in ("endpoint", "p256dh", "auth")}
    except (ValueError, KeyError, TypeError):
        return PlainTextResponse("expected endpoint, p256dh and auth", status_code=400)
    if not sub["endpoint"].startswith("https://") and not sub["endpoint"].startswith("http://"):
        return PlainTextResponse("bad endpoint", status_code=400)
    save_subscription(sub)
    log.info("phone registered (push endpoint host: %s)", sub["endpoint"].split("/")[2])
    return JSONResponse({"ok": True})


@mcp.custom_route("/setup", methods=["GET"])
async def setup(request: Request) -> Response:
    """A page to open on the phone (or scan) to pair it: /setup?token=<RELAY_PAIR_TOKEN>."""
    if not secrets.compare_digest(request.query_params.get("token", ""), PAIR_TOKEN):
        return PlainTextResponse("Open /setup?token=<your RELAY_PAIR_TOKEN>.", status_code=401)
    link = f"octo-relay://pair?url={quote(PUBLIC_URL, safe='')}&token={quote(PAIR_TOKEN, safe='')}"
    qr = ""
    try:
        import qrcode
        import qrcode.image.svg

        buf = io.BytesIO()
        qrcode.make(link, image_factory=qrcode.image.svg.SvgPathImage, box_size=8).save(buf)
        qr = buf.getvalue().decode()
    except ImportError:
        pass
    paired = "A phone is paired." if load_subscription() else "No phone is paired yet."
    page = f"""<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<title>Octo voice relay</title>
<body style="font-family:system-ui;max-width:32rem;margin:2rem auto;padding:0 1rem">
<h1>Octo voice relay</h1>
<p>{paired}</p>
<ol>
<li>Install a UnifiedPush distributor on the phone, such as <b>ntfy</b>.</li>
<li>On the phone, tap <a href="{html.escape(link)}">Pair Octo with this relay</a>, or scan the code with its camera.</li>
<li>In Android settings, set Octo's battery usage to <b>Unrestricted</b> so it can start music from the background.</li>
</ol>
{qr}
<p>MCP endpoint for your assistant: <code>{html.escape(PUBLIC_URL + MCP_PATH)}</code></p>
<p><a href="octo-relay://unpair">Unpair this phone</a></p>
</body>"""
    return HTMLResponse(page)


@mcp.custom_route("/healthz", methods=["GET"])
async def healthz(request: Request) -> Response:
    return PlainTextResponse("ok")


def build_app():
    # Bound to every address: the relay sits behind your HTTPS reverse proxy,
    # which is what reaches it by name.
    app = mcp.streamable_http_app(streamable_http_path=MCP_PATH, stateless_http=True, host="0.0.0.0")
    if not MCP_TOKEN:
        return app

    async def guarded(scope, receive, send_):
        if scope["type"] == "http" and scope["path"].startswith(MCP_PATH):
            headers = dict(scope.get("headers") or [])
            given = headers.get(b"authorization", b"").decode()
            if not secrets.compare_digest(given, f"Bearer {MCP_TOKEN}"):
                await PlainTextResponse("unauthorized", status_code=401)(scope, receive, send_)
                return
        await app(scope, receive, send_)

    return guarded


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    if not PUBLIC_URL or not PAIR_TOKEN:
        raise SystemExit("Set RELAY_PUBLIC_URL and RELAY_PAIR_TOKEN.")
    log.info("pair a phone at %s/setup?token=<RELAY_PAIR_TOKEN>", PUBLIC_URL)
    log.info("MCP endpoint: %s%s", PUBLIC_URL, MCP_PATH)
    uvicorn.run(build_app(), host="0.0.0.0", port=PORT, proxy_headers=True, forwarded_allow_ips="*")


if __name__ == "__main__":
    main()
