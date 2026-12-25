#!/usr/bin/env python3
"""chessmen M-196: watchdog for Play's live messages (lila-ws).

Runs once a minute (systemd timer on prod, cron on dev) with a JSON config file as its only argument.
The test goes from end to end like a page: a websocket to lila-ws on this machine, the lobby message
"hookIn", and lila's answer "hooks" must come back within 5 seconds. That answer is addressed to this
one connection, so it travels lila -> Redis -> lila-ws -> page, the path that stopped on 2026-12-25 while
every process was still running. It makes no game, no seek and no search, and logs no answer content.

No test while lila itself is not ready (not answering, started less than 3 minutes ago, or a deploy's
drain flag is set): that is not a lila-ws problem, and lila is never restarted from here.
After 2 failures in a row: the last lila-ws log lines and a thread dump are saved, then lila-ws only is
restarted. At most 3 restarts an hour; after that it only reports (status file, Zabbix on Bima).

Config keys: ws_host, ws_port, origin, host_header, lila_url, lila_pid_cmd, drain_flag, restart_cmd,
ws_pid_cmd, dump_cmd ({pid} = the lila-ws process), ws_log, state_dir, log. Python 3.9+, standard library only.
"""

import base64
import datetime
import json
import os
import random
import socket
import string
import subprocess
import sys
import time
import urllib.request

TIMEOUT = 5.0
FAILS_BEFORE_RESTART = 2
MAX_RESTARTS_PER_HOUR = 3
LILA_WARMUP_SECONDS = 180


def now_iso():
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def log(conf, msg):
    with open(conf["log"], "a") as f:
        f.write(now_iso() + " " + msg + "\n")


def sh(cmd, timeout=60):
    r = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout)
    return r.returncode, (r.stdout or "") + (r.stderr or "")


def read_frame(sock, buf):
    """One websocket frame from the server (not masked). Returns (opcode, payload, rest) or None if incomplete."""
    if len(buf) < 2:
        return None
    op = buf[0] & 0x0F
    n = buf[1] & 0x7F
    i = 2
    if n == 126:
        if len(buf) < 4:
            return None
        n = int.from_bytes(buf[2:4], "big")
        i = 4
    elif n == 127:
        if len(buf) < 10:
            return None
        n = int.from_bytes(buf[2:10], "big")
        i = 10
    if len(buf) < i + n:
        return None
    return op, buf[i : i + n], buf[i + n :]


def text_frame(s):
    data = s.encode()
    mask = os.urandom(4)
    head = bytes([0x81])
    n = len(data)
    head += bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + n.to_bytes(2, "big")
    return head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data))


def live_test(conf):
    """True and the time in ms when lila's answer arrived through lila-ws within TIMEOUT, else False and why."""
    sri = "wd" + "".join(random.choice(string.ascii_letters + string.digits) for _ in range(10))
    start = time.monotonic()
    try:
        sock = socket.create_connection((conf["ws_host"], conf["ws_port"]), timeout=TIMEOUT)
    except OSError as e:
        return False, "connect: %s" % e.__class__.__name__
    try:
        sock.settimeout(TIMEOUT)
        key = base64.b64encode(os.urandom(16)).decode()
        req = (
            "GET /lobby/socket/v5?sri=%s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            "Sec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\nOrigin: %s\r\n"
            "X-Forwarded-For: 127.0.0.1\r\nUser-Agent: chessmen-ws-watchdog\r\n\r\n"
        ) % (sri, conf["host_header"], key, conf["origin"])
        sock.sendall(req.encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = sock.recv(4096)
            if not chunk:
                return False, "closed during handshake"
            buf += chunk
        head, buf = buf.split(b"\r\n\r\n", 1)
        if b" 101 " not in head.split(b"\r\n", 1)[0]:
            return False, "handshake: " + head.split(b"\r\n", 1)[0].decode(errors="replace")[:40]
        sock.sendall(text_frame('{"t":"hookIn"}'))
        while time.monotonic() - start < TIMEOUT:
            frame = read_frame(sock, buf)
            if frame is None:
                sock.settimeout(max(0.1, TIMEOUT - (time.monotonic() - start)))
                chunk = sock.recv(65536)
                if not chunk:
                    return False, "closed by lila-ws"
                buf += chunk
                continue
            op, payload, buf = frame
            if op == 8:
                return False, "closed by lila-ws"
            if op == 1 and b'"t":"hooks"' in payload:
                return True, int((time.monotonic() - start) * 1000)
        return False, "no answer in %ds" % TIMEOUT
    except socket.timeout:
        return False, "no answer in %ds" % TIMEOUT
    except OSError as e:
        return False, "socket: %s" % e.__class__.__name__
    finally:
        try:
            sock.close()
        except OSError:
            pass


def lila_not_ready(conf):
    """A reason not to test now, or None."""
    if conf.get("drain_flag") and os.path.exists(conf["drain_flag"]):
        return "deploy (drain flag)"
    code, out = sh(conf["lila_pid_cmd"], 10)
    pid = out.strip()
    if code != 0 or not pid.isdigit() or pid == "0":
        return "lila not running"
    code, out = sh("ps -o etimes= -p %s" % pid, 10)
    if code != 0 or not out.strip().isdigit():
        return "lila not running"
    if int(out.strip()) < LILA_WARMUP_SECONDS:
        return "lila starting"
    try:
        req = urllib.request.Request(conf["lila_url"], headers={"Host": conf["host_header"], "User-Agent": "chessmen-ws-watchdog"})
        urllib.request.urlopen(req, timeout=10).read(100)
    except urllib.error.HTTPError as e:
        if e.code >= 500:
            return "lila answers %d" % e.code
    except Exception as e:
        return "lila not answering (%s)" % e.__class__.__name__
    return None


def save_evidence(conf, why):
    d = os.path.join(conf["state_dir"], "evidence", datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d-%H%M%S"))
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, "why.txt"), "w") as f:
        f.write(now_iso() + " " + why + "\n")
    code, pid = sh(conf["ws_pid_cmd"], 10)
    pid = pid.strip()
    if pid.isdigit() and pid != "0":
        code, dump = sh(conf.get("dump_cmd", "jcmd {pid} Thread.print").replace("{pid}", pid), 60)
        with open(os.path.join(d, "threads.txt"), "w") as f:
            f.write(dump)
    code, tail = sh("tail -n 400 %s" % conf["ws_log"], 10)
    with open(os.path.join(d, "lila-ws-log-tail.txt"), "w") as f:
        f.write(tail)
    # keep the last 20 evidence folders
    root = os.path.join(conf["state_dir"], "evidence")
    for old in sorted(os.listdir(root))[:-20]:
        sh("rm -rf %s" % os.path.join(root, old), 30)
    return d


def main():
    conf = json.load(open(sys.argv[1]))
    os.makedirs(conf["state_dir"], exist_ok=True)
    state_file = os.path.join(conf["state_dir"], "state.json")
    try:
        state = json.load(open(state_file))
    except (OSError, ValueError):
        state = {"fails": 0, "restarts": []}
    now = time.time()
    state["restarts"] = [t for t in state.get("restarts", []) if now - t < 86400]
    status = {"t": now_iso(), "ok": None, "ms": None, "skipped": None}

    reason = lila_not_ready(conf)
    if reason:
        status["skipped"] = reason
        if state.get("skipped") != reason:
            log(conf, "skip: " + reason)
        state["skipped"] = reason
        state["fails"] = 0  # a deploy or a lila restart never adds up to a lila-ws restart
    else:
        state["skipped"] = None
        ok, detail = live_test(conf)
        status["ok"] = ok
        if ok:
            status["ms"] = detail
            if state.get("fails", 0) > 0:
                log(conf, "ok again (%d ms) after %d failure(s)" % (detail, state["fails"]))
            elif time.gmtime(now).tm_min == 0:
                log(conf, "ok %d ms" % detail)  # one line an hour while all is well
            state["fails"] = 0
        else:
            state["fails"] = state.get("fails", 0) + 1
            log(conf, "FAIL %d: %s" % (state["fails"], detail))
            if state["fails"] >= FAILS_BEFORE_RESTART:
                last_hour = [t for t in state["restarts"] if now - t < 3600]
                if len(last_hour) < MAX_RESTARTS_PER_HOUR:
                    d = save_evidence(conf, detail)
                    code, out = sh(conf["restart_cmd"], 120)
                    state["restarts"].append(now)
                    state["fails"] = 0
                    log(conf, "RESTART lila-ws (exit %d), evidence in %s" % (code, d))
                else:
                    log(conf, "restart limit reached (%d in the last hour): alert only" % len(last_hour))

    status["fails"] = state.get("fails", 0)
    status["restarts_1h"] = len([t for t in state["restarts"] if now - t < 3600])
    status["restarts_24h"] = len(state["restarts"])
    json.dump(state, open(state_file, "w"))
    tmp = os.path.join(conf["state_dir"], "status.json.tmp")
    json.dump(status, open(tmp, "w"))
    os.replace(tmp, os.path.join(conf["state_dir"], "status.json"))


if __name__ == "__main__":
    main()
