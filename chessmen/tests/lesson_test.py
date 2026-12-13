"""chessmen: coaching lesson page test (docs/COACHING_DESIGN.md §3.1, §4.4).

Checks, for a lesson (private study) that has <member> as a member and <outsider> not:
the member can open it and gets the chess.men display names; the outsider and an anonymous visitor
cannot, and see no names; Study lists stay hidden; a non-private study cannot be opened.

Usage (on the dev server, passwords stay there):
  python lesson_test.py https://dev.chess.men <seed-passwords-file> <study-id> <member> <outsider> <expected-name>
Needs: requests.
"""
import sys

import requests

BASE, PWFILE, STUDY, MEMBER, OUTSIDER, NAME = sys.argv[1:7]
password = dict(
    line.strip().split("=", 1) for line in open(PWFILE) if "=" in line and not line.startswith("#")
)["USER_PASSWORD"]

results = []


def check(name, ok, detail=""):
    results.append(ok)
    print(("PASS " if ok else "FAIL ") + name + (f"  ({detail})" if detail and not ok else ""))


def login(user):
    s = requests.Session()
    s.headers.update({"User-Agent": "Mozilla/5.0 chessmen-lesson-test", "Origin": BASE})
    r = s.post(f"{BASE}/login", data={"username": user, "password": password, "remember": "true"},
               headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    check(f"login {user}", r.ok, f"{r.status_code} {r.text[:120]}")
    return s


member, outsider = login(MEMBER), login(OUTSIDER)
anon = requests.Session()
anon.headers["User-Agent"] = "Mozilla/5.0 chessmen-lesson-test"
url = f"{BASE}/study/{STUDY}"

r = member.get(url, allow_redirects=False)
check("member opens the lesson", r.status_code == 200, r.status_code)
check("member gets the display names", '"chessmenNames"' in r.text and NAME in r.text)

for who, s in (("outsider", outsider), ("anonymous visitor", anon)):
    r = s.get(url, allow_redirects=False)
    check(f"{who} cannot open the lesson", r.status_code in (401, 403, 404) or r.status_code >= 300 and r.status_code < 400,
          r.status_code)
    check(f"{who} sees no names", NAME not in r.text and "chessmenNames" not in r.text)

r = member.get(f"{BASE}/study/{STUDY}.pgn", allow_redirects=False)
check("member can download the lesson PGN", r.status_code == 200 and "[Event" in r.text, r.status_code)
r = outsider.get(f"{BASE}/study/{STUDY}.pgn", allow_redirects=False)
check("outsider cannot download the lesson PGN", r.status_code != 200 or "[Event" not in r.text, r.status_code)

for path in ("/study", "/study/all/hot", f"/study/by/{MEMBER}", "/study/search?q=a", f"/study/{STUDY}/clone"):
    r = member.get(BASE + path, allow_redirects=False)
    check(f"{path} stays hidden", r.status_code in (303, 404), r.status_code)

# non-private studies given as extra arguments (e.g. from the seed data) cannot be opened
for sid in sys.argv[7:]:
    r = member.get(f"{BASE}/study/{sid}", allow_redirects=False)
    check(f"non-private study {sid} cannot be opened", r.status_code != 200, r.status_code)

print(f"\n{sum(results)}/{len(results)} checks passed")
sys.exit(0 if all(results) else 1)
