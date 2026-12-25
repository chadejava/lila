#!/usr/bin/env python3
"""chessmen M-196: outside checks for Zabbix on Bima (runs every minute from isnusun's crontab on Bima).

1. Live message test from outside, the way a page goes: wss://play.chess.men through Cloudflare, nginx and
   lila-ws, the lobby message "hookIn", lila's answer "hooks" within 5 seconds. No game, no seek, no search.
2. The INDRA watchdog's status (restarts of lila-ws in the last hour and day), read with a key that can only
   print that status file (optional: skipped when the key is not there).
The values go to the Zabbix server on this machine (trapper items of host "chess.men", 127.0.0.1:10051).
The web checks (play.chess.men, chess.men, the AI status) are Zabbix web scenarios, not part of this script.
No secret in this file. Python 3.9+, standard library only.
"""

import base64
import json
import os
import random
import socket
import ssl
import string
import struct
import subprocess
import time

ZABBIX = ("127.0.0.1", 10051)
ZABBIX_HOST = "chess.men"
PLAY = os.environ.get("CM_PLAY", "play.chess.men")  # alert test only: CM_PLAY=dev.chess.men (then no watchdog status)
TIMEOUT = 5.0
STATUS_KEY = os.path.expanduser("~/.ssh/id_ed25519_indra_status")
INDRA = "root@69.30.223.162"


def text_frame(s):
    data = s.encode()
    mask = os.urandom(4)
    return bytes([0x81, 0x80 | len(data)]) + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data))


def live_test():
    """(1, ms) when lila's answer came back within TIMEOUT, else (0, None)."""
    sri = "zb" + "".join(random.choice(string.ascii_letters + string.digits) for _ in range(10))
    start = time.monotonic()
    try:
        raw = socket.create_connection((PLAY, 443), timeout=TIMEOUT)
        sock = ssl.create_default_context().wrap_socket(raw, server_hostname=PLAY)
        sock.settimeout(TIMEOUT)
        key = base64.b64encode(os.urandom(16)).decode()
        sock.sendall(
            (
                "GET /lobby/socket/v5?sri=%s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                "Sec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\nOrigin: https://%s\r\n"
                "User-Agent: Mozilla/5.0 chessmen-monitor\r\n\r\n" % (sri, PLAY, key, PLAY)
            ).encode()
        )
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = sock.recv(4096)
            if not chunk:
                return 0, None
            buf += chunk
        head, buf = buf.split(b"\r\n\r\n", 1)
        if b" 101 " not in head.split(b"\r\n", 1)[0]:
            return 0, None
        sock.sendall(text_frame('{"t":"hookIn"}'))
        while time.monotonic() - start < TIMEOUT:
            if b'"t":"hooks"' in buf:
                return 1, int((time.monotonic() - start) * 1000)
            sock.settimeout(max(0.1, TIMEOUT - (time.monotonic() - start)))
            chunk = sock.recv(65536)
            if not chunk:
                return 0, None
            buf += chunk
        return 0, None
    except (OSError, ssl.SSLError):
        return 0, None
    finally:
        try:
            sock.close()
        except Exception:
            pass


def watchdog_status():
    if not os.path.exists(STATUS_KEY):
        return None
    try:
        out = subprocess.run(
            ["ssh", "-i", STATUS_KEY, "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", INDRA, "status"],
            capture_output=True, text=True, timeout=20,
        ).stdout
        return json.loads(out)
    except (subprocess.SubprocessError, ValueError):
        return None


def send(values):
    payload = json.dumps(
        {"request": "sender data", "data": [{"host": ZABBIX_HOST, "key": k, "value": str(v)} for k, v in values]}
    ).encode()
    with socket.create_connection(ZABBIX, timeout=10) as s:
        s.sendall(b"ZBXD\x01" + struct.pack("<Q", len(payload)) + payload)
        resp = s.recv(4096)
    return resp[13:].decode(errors="replace")


def main():
    ok, ms = live_test()
    values = [("cm.live.ok", ok)]
    if ms is not None:
        values.append(("cm.live.ms", ms))
    st = watchdog_status() if PLAY == "play.chess.men" else None
    if st is not None:
        values += [
            ("cm.ws.restarts_1h", st.get("restarts_1h", 0)),
            ("cm.ws.restarts_24h", st.get("restarts_24h", 0)),
            ("cm.ws.watchdog_ok", 1 if st.get("ok") or st.get("skipped") else 0),
        ]
    print(time.strftime("%H:%M:%S"), values, send(values))


if __name__ == "__main__":
    main()
