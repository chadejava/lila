#!/usr/bin/env python3
"""chessmen M-196: create (or update) the chess.men checks in Zabbix on Bima, through its API.

Reads the API token from ~/lila-fork/zabbix-api-token (mode 600, made by Chacha; never printed, never in git).
Host "chess.men" in group "chess.men":
- web scenarios, every minute from Bima: play.chess.men, chess.men, the AI status (api.chess.men/ci.ashx)
- trapper items filled by bima-monitor.py: live message test (cm.live.ok, cm.live.ms) and the INDRA
  watchdog's lila-ws restarts (cm.ws.restarts_1h, cm.ws.restarts_24h, cm.ws.watchdog_ok)
- triggers: down for 3 minutes (each web check, the live test), the monitor silent for 5 minutes, a watchdog
  restart in the last hour, the restart limit reached.
Alerts go through the actions Zabbix already has; the script lists them (with their media types) at the end.
Python 3.9+, standard library only.
"""

import json
import os
import sys
import urllib.request

URL = "http://127.0.0.1/api_jsonrpc.php"
HOST_HEADER = "monitor.chess.stream"
TOKEN = open(os.path.expanduser("~/lila-fork/zabbix-api-token")).read().strip()
H = "chess.men"
UA = "Mozilla/5.0 (chess.men monitor)"


def api(method, params):
    body = json.dumps({"jsonrpc": "2.0", "method": method, "params": params, "id": 1}).encode()
    req = urllib.request.Request(
        URL,
        data=body,
        headers={"Content-Type": "application/json-rpc", "Authorization": "Bearer " + TOKEN, "Host": HOST_HEADER},
    )
    r = json.load(urllib.request.urlopen(req, timeout=20))
    if "error" in r:
        sys.exit("%s: %s" % (method, r["error"].get("data") or r["error"].get("message")))
    return r["result"]


def main():
    groups = api("hostgroup.get", {"filter": {"name": [H]}})
    gid = groups[0]["groupid"] if groups else api("hostgroup.create", {"name": H})["groupids"][0]
    hosts = api("host.get", {"filter": {"host": [H]}})
    hid = hosts[0]["hostid"] if hosts else api("host.create", {"host": H, "groups": [{"groupid": gid}]})["hostids"][0]
    print("host", H, hid)

    # trapper items (type 2), from 127.0.0.1 only
    have = {i["key_"] for i in api("item.get", {"hostids": hid, "output": ["key_"]})}
    for key, name, units in [
        ("cm.live.ok", "Play live messages: test OK (1/0)", ""),
        ("cm.live.ms", "Play live messages: answer time", "ms"),
        ("cm.ws.restarts_1h", "lila-ws watchdog: restarts in the last hour", ""),
        ("cm.ws.restarts_24h", "lila-ws watchdog: restarts in the last 24 hours", ""),
        ("cm.ws.watchdog_ok", "lila-ws watchdog: last test OK or skipped (1/0)", ""),
    ]:
        if key not in have:
            api(
                "item.create",
                {"hostid": hid, "name": name, "key_": key, "type": 2, "value_type": 3, "units": units,
                 "trapper_hosts": "127.0.0.1", "history": "31d", "trends": "365d"},
            )
            print("item", key)

    # web scenarios, every minute
    have = {w["name"] for w in api("httptest.get", {"hostids": hid, "output": ["name"]})}
    for name, url, required in [
        ("play.chess.men", "https://play.chess.men/", ""),
        ("chess.men", "https://chess.men/", ""),
        ("AI api.chess.men", "https://api.chess.men/ci.ashx?action=status", '"configError":false'),
    ]:
        if name not in have:
            step = {"name": "page", "url": url, "status_codes": "200", "no": 1, "timeout": "15s"}
            if required:
                step["required"] = required
            api("httptest.create", {"name": name, "hostid": hid, "delay": "1m", "agent": UA, "retries": 1, "steps": [step]})
            print("web", name)

    # triggers (severity 4 = high, 2 = warning)
    have = {t["description"] for t in api("trigger.get", {"hostids": hid, "output": ["description"]})}
    for desc, expr, sev in [
        ("play.chess.men is down (3 min)", "min(/%s/web.test.fail[play.chess.men],3m)>0" % H, 4),
        ("chess.men is down (3 min)", "min(/%s/web.test.fail[chess.men],3m)>0" % H, 4),
        ("AI (api.chess.men) is down (3 min)", "min(/%s/web.test.fail[AI api.chess.men],3m)>0" % H, 4),
        ("Play live messages fail (3 min)", "max(/%s/cm.live.ok,3m)=0" % H, 4),
        ("chess.men monitor on Bima sends nothing (5 min)", "nodata(/%s/cm.live.ok,5m)=1" % H, 2),
        ("lila-ws watchdog restarted lila-ws (last hour)", "last(/%s/cm.ws.restarts_1h)>0" % H, 2),
        ("lila-ws watchdog: restart limit reached, alert only", "last(/%s/cm.ws.restarts_1h)>=3" % H, 4),
    ]:
        if desc not in have:
            api("trigger.create", {"description": desc, "expression": expr, "priority": sev})
            print("trigger", desc)

    # what sends the alerts today
    media = {m["mediatypeid"]: m["name"] for m in api("mediatype.get", {"output": ["name", "status"], "filter": {"status": 0}})}
    print("enabled media types:", ", ".join(media.values()) or "none")
    for a in api("action.get", {"output": ["name", "status"], "filter": {"eventsource": 0}, "selectOperations": "extend",
                                "selectRecoveryOperations": "extend"}):
        print("action:", a["name"], "enabled" if a["status"] == "0" else "disabled",
              "| recovery messages:", "yes" if a["recoveryOperations"] else "no")
    users = api("user.get", {"output": ["username"], "selectMedias": ["mediatypeid", "active"]})
    for u in users:
        on = [media.get(m["mediatypeid"], "?") for m in u["medias"] if m["active"] == "0"]
        if on:
            print("user with media:", u["username"], on)


if __name__ == "__main__":
    main()
