"""OAuth for the chess.men statistics MCP (TASK #016 phase 1, docs/MCP_PRODUCT_INTELLIGENCE.md in the fork folder).

The MCP is its own OAuth 2.1 authorization server (the MCP SDK provides the protocol endpoints: metadata,
/authorize, /token, /register, /revoke; PKCE is required). This module supplies the parts that are ours:

  - Sign-in: /authorize sends the browser to the chess.men site (CM_SIGNIN_URL, e.g.
    https://web.chess.men/auth/to-mcp?state=..). The site, with the person signed in, signs a one-minute pass
    (the sign-in hand-over format: base64url(JSON) "." base64url(RSA-SHA256), act "mcp", t = our state) and
    sends the browser to /callback on this MCP (a fixed address in the site's settings, never from the link).
  - Only administrators: the pass's chess.men number must be in CM_MCP_ADMINS. Removing a number blocks its
    tokens at once.
  - Tokens: random, stored only as SHA-256 hashes in a small SQLite file (CM_STATE_DIR). Access 1 hour,
    refresh 30 days (rotated on use). Revocation by the client (/revoke), or with
    `python chessmen_mcp_auth.py revoke-all`.
  - Audit: one JSON line per tool call and per sign-in attempt (CM_AUDIT), no IP addresses, kept 90 days.
"""

from __future__ import annotations

import base64
import functools
import hashlib
import inspect
import json
import os
import secrets
import sqlite3
import sys
import threading
import time
from typing import Any

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding

HOME = os.path.expanduser("~")
ENV = os.environ.get("CM_ENV", "dev")
PUBLIC_URL = os.environ.get("CM_PUBLIC_URL", "").rstrip("/")  # e.g. https://dev.chess.men/cm-mcp ("" = no OAuth)
SIGNIN_URL = os.environ.get("CM_SIGNIN_URL", "")  # e.g. https://web.chess.men/auth/to-mcp
PASS_AUD = os.environ.get("CM_PASS_AUD", "dev")  # the playground's name in the pass ("dev" / "play")
SITE_KEY_ID = os.environ.get("CM_SITE_KEY_ID", "")
SITE_KEY_FILE = os.environ.get("CM_SITE_KEY_FILE", "")  # the chess.men site's PUBLIC key (PEM)
STATE_DIR = os.environ.get("CM_STATE_DIR", f"{HOME}/lila-fork/mcp-state")
AUDIT = os.environ.get("CM_AUDIT", f"{HOME}/lila-fork/logs/mcp-audit.log")

ACCESS_SECONDS = 3600
REFRESH_SECONDS = 30 * 86400
CODE_SECONDS = 300
PENDING_SECONDS = 600
AUDIT_DAYS = 90


def admins() -> set[str]:
    """Administrator numbers: CM_MCP_ADMINS (read at start) plus the optional file CM_MCP_ADMINS_FILE, read on
    every check, so removing a number there blocks its tokens at once without a restart."""
    numbers = set(n.strip() for n in os.environ.get("CM_MCP_ADMINS", "").split(",") if n.strip())
    f = os.environ.get("CM_MCP_ADMINS_FILE", "")
    if f and os.path.isfile(f):
        numbers |= set(n.strip() for n in open(f, encoding="utf-8").read().replace("\n", ",").split(",") if n.strip())
    return numbers


# ---------------------------------------------------------------- audit

_audit_lock = threading.Lock()


def audit(**fields: Any) -> None:
    fields = {"t": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()), "env": ENV, **fields}
    line = json.dumps(fields, ensure_ascii=False, default=str)
    try:
        with _audit_lock, open(AUDIT, "a", encoding="utf-8") as fh:
            fh.write(line + "\n")
    except OSError:
        pass


def prune_audit() -> None:
    """Drop audit lines older than 90 days (run at start)."""
    if not os.path.isfile(AUDIT):
        return
    cutoff = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(time.time() - AUDIT_DAYS * 86400))
    with open(AUDIT, encoding="utf-8") as fh:
        keep = [line for line in fh if line[7:27] >= cutoff]  # {"t": "YYYY-...Z"
    tmp = AUDIT + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        fh.writelines(keep)
    os.replace(tmp, AUDIT)


def current_user() -> str:
    """CM-P024: the signed-in administrator's number for this tool call ("-" when unknown)."""
    try:
        from mcp.server.auth.middleware.auth_context import get_access_token

        tok = get_access_token()
        return (tok.subject or "-") if tok else "-"
    except Exception:  # noqa: BLE001
        return "-"


def audited(fn):
    """Wrap an MCP tool: one audit line per call (who, client, tool, arguments, size, duration, result)."""

    @functools.wraps(fn)
    def wrapper(*args, **kwargs):
        t0 = time.monotonic()
        who, client = "-", "-"
        try:
            from mcp.server.auth.middleware.auth_context import get_access_token

            tok = get_access_token()
            if tok:
                who, client = tok.subject or "-", tok.client_id
        except Exception:  # noqa: BLE001
            pass
        call = inspect.signature(fn).bind_partial(*args, **kwargs).arguments
        try:
            out = fn(*args, **kwargs)
            audit(ev="tool", who=who, client=_client_name(client), tool=fn.__name__,
                  args=json.dumps(call, default=str)[:300], size=len(out or ""), ms=round((time.monotonic() - t0) * 1000),
                  ok=True)
            return out
        except Exception as e:
            audit(ev="tool", who=who, client=_client_name(client), tool=fn.__name__,
                  args=json.dumps(call, default=str)[:300], ms=round((time.monotonic() - t0) * 1000), ok=False,
                  error=type(e).__name__)
            raise

    return wrapper


# ---------------------------------------------------------------- storage

def _h(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


class Store:
    def __init__(self, path: str):
        os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
        self.path = path
        self.lock = threading.Lock()
        with self._db() as db:
            db.executescript("""
              create table if not exists client (id text primary key, info text not null, created int not null);
              create table if not exists token (hash text primary key, kind text not null, client text not null,
                who text not null, scopes text not null, resource text, expires int not null, created int not null);
            """)
        os.chmod(path, 0o600)

    def _db(self):
        return sqlite3.connect(self.path, timeout=10)

    def run(self, sql: str, *params) -> list[tuple]:
        with self.lock, self._db() as db:
            return db.execute(sql, params).fetchall()


_store: Store | None = None


def store() -> Store:
    global _store
    if _store is None:
        _store = Store(os.path.join(STATE_DIR, "oauth.sqlite"))
    return _store


# ---------------------------------------------------------------- the pass from the chess.men site

def _b64(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


_key = None


def check_pass(p: str) -> tuple[dict | None, str]:
    """(payload, "") for a valid pass for this MCP, otherwise (None, reason)."""
    global _key
    try:
        head, sig = p.split(".")
        payload = json.loads(_b64(head))
    except Exception:  # noqa: BLE001
        return None, "malformed"
    if not SITE_KEY_FILE or payload.get("kid") != SITE_KEY_ID:
        return None, "unknown key"
    try:
        if _key is None:
            _key = serialization.load_pem_public_key(open(SITE_KEY_FILE, "rb").read())
        _key.verify(_b64(sig), head.encode("ascii"), padding.PKCS1v15(), hashes.SHA256())
    except Exception:  # noqa: BLE001
        return None, "bad signature"
    now = time.time()
    if not (payload.get("iat", 0) - 30 <= now <= payload.get("exp", 0)):
        return None, "expired"
    if payload.get("aud") != PASS_AUD or payload.get("act") != "mcp":
        return None, "not for this MCP"
    return payload, ""


# ---------------------------------------------------------------- OAuth provider (MCP SDK protocol)

from mcp.server.auth.provider import (  # noqa: E402
    AccessToken,
    AuthorizationCode,
    AuthorizationParams,
    RefreshToken,
    TokenError,
    construct_redirect_uri,
)
from mcp.shared.auth import OAuthClientInformationFull, OAuthToken  # noqa: E402

_pending: dict[str, tuple[float, str, AuthorizationParams]] = {}  # state -> (expires, client id, params)
_codes: dict[str, AuthorizationCode] = {}
_names: dict[str, str] = {}


def _client_name(client_id: str) -> str:
    if client_id in ("-", ""):
        return client_id
    if client_id not in _names:
        rows = store().run("select info from client where id = ?", client_id)
        name = json.loads(rows[0][0]).get("client_name") if rows else None
        _names[client_id] = (name or "client")[:40] + f" ({client_id[:8]})"
    return _names[client_id]


def _sweep() -> None:
    now = time.time()
    for k in [k for k, v in _pending.items() if v[0] < now]:
        del _pending[k]
    for k in [k for k, v in _codes.items() if v.expires_at < now]:
        del _codes[k]


class Provider:
    async def get_client(self, client_id: str) -> OAuthClientInformationFull | None:
        rows = store().run("select info from client where id = ?", client_id)
        return OAuthClientInformationFull.model_validate_json(rows[0][0]) if rows else None

    async def register_client(self, client_info: OAuthClientInformationFull) -> None:
        store().run("insert or replace into client values (?, ?, ?)", client_info.client_id,
                    client_info.model_dump_json(), int(time.time()))
        audit(ev="register", client=f"{(client_info.client_name or 'client')[:40]} ({client_info.client_id[:8]})")

    async def authorize(self, client: OAuthClientInformationFull, params: AuthorizationParams) -> str:
        _sweep()
        state = secrets.token_urlsafe(24)
        _pending[state] = (time.time() + PENDING_SECONDS, client.client_id, params)
        return f"{SIGNIN_URL}?state={state}"

    def finish_signin(self, p: str) -> tuple[str | None, str]:
        """The browser is back from the chess.men site: (redirect to the client, "") or (None, message)."""
        _sweep()
        payload, why = check_pass(p)
        if not payload:
            audit(ev="signin", ok=False, reason=why)
            return None, "The sign-in could not be checked. Please start again from the app."
        state = str(payload.get("t", ""))
        pending = _pending.pop(state, None)
        if not pending:
            audit(ev="signin", ok=False, reason="unknown or used state")
            return None, "This sign-in has expired or was already used. Please start again from the app."
        _, client_id, params = pending
        who = str(payload.get("n", ""))
        if who not in admins():
            audit(ev="signin", ok=False, reason="not an administrator", client=_client_name(client_id))
            return None, "This chess.men account may not use the statistics MCP."
        code = secrets.token_urlsafe(32)
        _codes[code] = AuthorizationCode(
            code=code, scopes=params.scopes or [], expires_at=time.time() + CODE_SECONDS, client_id=client_id,
            code_challenge=params.code_challenge, redirect_uri=params.redirect_uri,
            redirect_uri_provided_explicitly=params.redirect_uri_provided_explicitly, resource=params.resource,
            subject=who)
        audit(ev="signin", ok=True, who=who, client=_client_name(client_id))
        return construct_redirect_uri(str(params.redirect_uri), code=code, state=params.state), ""

    async def load_authorization_code(self, client: OAuthClientInformationFull, authorization_code: str):
        c = _codes.get(authorization_code)
        return c if c and c.client_id == client.client_id and c.expires_at > time.time() else None

    def _issue(self, client_id: str, who: str, scopes: list[str], resource: str | None) -> OAuthToken:
        now = int(time.time())
        access, refresh = secrets.token_urlsafe(32), secrets.token_urlsafe(40)
        for tok, kind, life in ((access, "access", ACCESS_SECONDS), (refresh, "refresh", REFRESH_SECONDS)):
            store().run("insert into token values (?, ?, ?, ?, ?, ?, ?, ?)", _h(tok), kind, client_id, who,
                        " ".join(scopes), resource, now + life, now)
        store().run("delete from token where expires < ?", now)
        return OAuthToken(access_token=access, expires_in=ACCESS_SECONDS, refresh_token=refresh,
                          scope=" ".join(scopes) or None)

    async def exchange_authorization_code(self, client: OAuthClientInformationFull, authorization_code) -> OAuthToken:
        if not _codes.pop(authorization_code.code, None):
            raise TokenError("invalid_grant", "authorization code already used")
        return self._issue(client.client_id, authorization_code.subject or "", authorization_code.scopes,
                           authorization_code.resource)

    def _load(self, token: str, kind: str) -> tuple | None:
        rows = store().run("select client, who, scopes, resource, expires from token where hash = ? and kind = ?",
                           _h(token), kind)
        if not rows or rows[0][4] < time.time() or rows[0][1] not in admins():
            return None
        return rows[0]

    async def load_refresh_token(self, client: OAuthClientInformationFull, refresh_token: str):
        r = self._load(refresh_token, "refresh")
        if not r or r[0] != client.client_id:
            return None
        return RefreshToken(token=refresh_token, client_id=r[0], scopes=r[2].split(), expires_at=r[4],
                            resource=r[3], subject=r[1])

    async def exchange_refresh_token(self, client, refresh_token: RefreshToken, scopes: list[str]) -> OAuthToken:
        store().run("delete from token where hash = ?", _h(refresh_token.token))  # rotate
        return self._issue(client.client_id, refresh_token.subject or "", scopes or refresh_token.scopes,
                           refresh_token.resource)

    async def load_access_token(self, token: str) -> AccessToken | None:
        r = self._load(token, "access")
        if not r:
            return None
        return AccessToken(token=token, client_id=r[0], scopes=r[2].split(), expires_at=r[4], resource=r[3],
                           subject=r[1])

    async def revoke_token(self, token) -> None:
        # revoking either token of a pair ends the client's access for that person
        rows = store().run("select client, who from token where hash = ?", _h(token.token))
        if rows:
            store().run("delete from token where client = ? and who = ?", rows[0][0], rows[0][1])
            audit(ev="revoke", who=rows[0][1], client=_client_name(rows[0][0]))


if __name__ == "__main__":
    # python chessmen_mcp_auth.py revoke-all | tokens
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "revoke-all":
        n = store().run("select count(*) from token")[0][0]
        store().run("delete from token")
        audit(ev="revoke-all", count=n)
        print(f"revoked {n} tokens")
    elif cmd == "tokens":
        for row in store().run("select kind, client, who, datetime(expires, 'unixepoch') from token order by created"):
            print(row[0], _client_name(row[1]), row[2], row[3])
    else:
        print("usage: chessmen_mcp_auth.py revoke-all | tokens")
