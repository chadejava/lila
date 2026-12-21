#!/usr/bin/env python3
"""chessmen: CM-P050, exchange files for the texts of our own chess.men screens (conf/chessmen-text/<lang>.json).

  export  write a CSV of the keys a language does not have yet (for the translator, e.g. ChatGPT)
  import  check a returned CSV and write the language file; nothing is written when one row fails a check
  check   check a language file as it is (placeholders, unknown keys)

The CSV is CL-TR's exchange format (UTF-8 with BOM, opens in Excel):
  key, english, context, max_length, placeholders, notes, id, status
"id" is the column of the translation, whatever the language (named after the first target, Bahasa Indonesia).
status: "missing" when exported; the translator may set "same" for a text that stays the same as the English.

Checks on import (a row fails when any check fails; the limits come from en.json, not from the returned file):
  - the key exists in en.json, once in the CSV;
  - "english" is still the current English (else the English changed after the export: export again);
  - the translation has exactly the placeholders of the English ({0}, {1}, ... and %s, %d, %1$s);
  - it is not longer than max_length (when given);
  - no line breaks or tabs, no spaces at the start or end, no HTML tag that the English does not have;
  - not the same as the English, unless status is "same" (a warning, not an error).
Rows with an empty translation are skipped (kept missing).

Examples (from the lila folder):
  python chessmen/tools/chessmen_text.py export --lang id --out id-missing.csv
  python chessmen/tools/chessmen_text.py import --lang id --in id-returned.csv --dry-run
  python chessmen/tools/chessmen_text.py import --lang id --in id-returned.csv
  python chessmen/tools/chessmen_text.py check --lang id
"""

import argparse
import csv
import io
import json
import math
import os
import re
import subprocess
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
TEXT_DIR = os.path.join(ROOT, "conf", "chessmen-text")
COLUMNS = ["key", "english", "context", "max_length", "placeholders", "notes", "id", "status"]

# keys of parked features, left out of an export unless asked (CM-P050: Queen Odds is parked)
PARKED = ["qo."]

PLACEHOLDER = re.compile(r"\{\d+\}|%(?:\d+\$)?[sd]")
TAG = re.compile(r"</?[a-zA-Z][^>]*>")

# where a key appears, by prefix (the longest prefix wins)
CONTEXT = {
    "nav.": "Top menu (every page)",
    "account.": "Account menu, top right (signed-in members)",
    "ai.label.": "Name of the AI Player after a game (game page, game lists)",
    "ai.strength.": "AI Playing Strength (Play with AI page, name of the AI Player after a game)",
    "ai.": "Play with AI page (/ai)",
    "character.": "Character test page (/ai?character=<name>, testers only)",
    "challenge.": "Challenge page (challenge a friend)",
    "auth.": "Sign-in pages",
    "oauth.": "Page that lets another website use your account (OAuth)",
    "study.comment.": "Study: delete a comment (coaches)",
    "source.": "Source code page (/source)",
    "lesson.": "Lesson page (/lesson/<key>)",
    "qo.": "Queen Odds page (parked)",
    "practice.": "Practice pages",
    "play.": "Home page: play card and waiting for an opponent",
    "footer.": "Page footer (every page)",
}

# what the placeholders of a key stand for (the rest get a generic note)
NOTES = {
    "account.signedInAs": "{0} = the member's number (shown in bold).",
    "ai.label.strength": "{0} = the AI Playing Strength (Beginner, Casual, ...: translated separately).",
    "ai.label.level": "{0} = a number 1-8.",
    "character.title": "{0} = the character's name (stays English, e.g. e4cool).",
    "character.intro": "{0} = the character's name (stays English, e.g. e4cool).",
    "challenge.title.from": "{0} = the challenger's name (Anonymous for chess.men players). Browser tab title.",
    "auth.connectTo": "{0} = the site name (chess.men).",
    "auth.tokenLogin.confirm": "{0} = the member's number, {1} = the site name (chess.men). Button text.",
    "auth.proxy.noSignup": "{0} = the site name (chess.men).",
    "auth.proxy.anonymous": "{0} = the site name (chess.men).",
    "oauth.authorize.confirm": "{0} = the other website's address, {1} = the site name (chess.men). Tooltip.",
    "oauth.authorize.notOwned": "{0} = the site name (chess.men).",
    "study.comment.deleteConfirm": "{0} = the name of the comment's author. Confirmation question.",
    "nav.play.ai": "Menu item, kept short in English; Indonesian may use the glossary term (as play.aiTitle).",
    "nav.practice.opening": "Menu item under Practice (members only): opens the page where you pick an opening to play against the AI Player.",
    "nav.aria": "Not shown: read out by screen readers (name of the main menu).",
    "account.button": "Not shown: tooltip and screen-reader name of the account button.",
    "account.menu": "Tooltip and screen-reader name of the account menu.",
    "source.upcomingChanges": "Tooltip of a link.",
}


def load(lang):
    path = os.path.join(TEXT_DIR, f"{lang}.json")
    if not os.path.exists(path):
        return {}
    with io.open(path, encoding="utf-8") as f:
        return json.load(f)


def save(lang, data):
    path = os.path.join(TEXT_DIR, f"{lang}.json")
    with io.open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(json.dumps(data, ensure_ascii=False, indent=2) + "\n")
    return path


def texts(data):
    return {k: v for k, v in data.items() if not k.startswith("_")}


def placeholders(text):
    return sorted(PLACEHOLDER.findall(text))


# limits set by hand where the rule is too tight (the glossary term is long and the place has room)
MAX_LENGTH = {
    "nav.play.ai": 34,  # "Bermain dengan Kecerdasan Buatan" (32), as play.aiTitle; the menu has items of 27+
}


def max_length(english, key=""):
    """a limit for short labels and buttons (CM-P041 rule); none for sentences"""
    if key in MAX_LENGTH:
        return str(MAX_LENGTH[key])
    n = len(english)
    if n > 40 or re.search(r"[.!?:]\s*$", english):
        return ""
    return str(max(n + 6, math.ceil(n * 1.5)))


def code_files(keys):
    """key -> the source files that name it literally (git grep), for the context column"""
    found = {}
    for key in keys:
        try:
            r = subprocess.run(
                ["git", "grep", "-l", "-F", "-e", f'"{key}"', "-e", f"'{key}'", "--", "*.scala", "*.ts"],
                cwd=ROOT,
                capture_output=True,
                text=True,
            )
        except OSError:  # no git: contexts without file names
            return found
        files = sorted(set(r.stdout.split()))
        if files:
            found[key] = files
    return found


def context_of(key, files):
    prefix = max((p for p in CONTEXT if key.startswith(p)), key=len, default=None)
    where = CONTEXT.get(prefix, "chess.men screens")
    if files:
        where += " · " + ", ".join(files[:2])
    return where


def note_of(key, english):
    if key in NOTES:
        return NOTES[key]
    ph = placeholders(english)
    if ph:
        return "Keep " + ", ".join(sorted(set(ph))) + " as is: the code fills them in."
    return ""


def export(args):
    en, target = texts(load("en")), texts(load(args.lang))
    skip = [] if args.with_parked else PARKED
    keys = [k for k in en if (args.all or k not in target) and not any(k.startswith(p) for p in skip)]
    files = code_files(keys)
    with io.open(args.out, "w", encoding="utf-8-sig", newline="") as f:
        w = csv.writer(f)
        w.writerow(COLUMNS)
        for k in keys:
            e = en[k]
            w.writerow(
                [
                    k,
                    e,
                    context_of(k, files.get(k)),
                    max_length(e, k),
                    " ".join(sorted(set(placeholders(e)))),
                    note_of(k, e),
                    target.get(k, ""),
                    "translated" if k in target else "missing",
                ]
            )
    parked = sum(1 for k in en if k not in target and any(k.startswith(p) for p in skip))
    print(f"{args.out}: {len(keys)} keys" + (f" ({parked} parked keys left out: {', '.join(skip)})" if parked else ""))


def read_csv(path):
    with io.open(path, encoding="utf-8-sig", newline="") as f:
        sample = f.read(4096)
        f.seek(0)
        try:
            dialect = csv.Sniffer().sniff(sample, delimiters=",;\t")
        except csv.Error:
            dialect = csv.excel
        rows = list(csv.DictReader(f, dialect=dialect))
    if not rows:
        raise SystemExit(f"{path}: no rows")
    missing = [c for c in ("key", "english", "id") if c not in rows[0]]
    if missing:
        raise SystemExit(f"{path}: missing column(s) {', '.join(missing)}; expected {', '.join(COLUMNS)}")
    return rows


def check_row(key, english_now, row):
    """(errors, warnings) of one translated row"""
    errors, warnings = [], []
    text = row.get("id") or ""
    status = (row.get("status") or "").strip().lower()
    if (row.get("english") or "") != english_now:
        errors.append("the English changed after the export (export again): now " + json.dumps(english_now))
    if placeholders(text) != placeholders(english_now):
        errors.append(
            f"placeholders {placeholders(text) or 'none'} differ from the English {placeholders(english_now) or 'none'}"
        )
    # the limit from en.json and MAX_LENGTH, never from the returned file (a changed or emptied column does not count)
    limit = max_length(english_now, key)
    sent = (row.get("max_length") or "").strip()
    if sent != limit:
        warnings.append(f"max_length column {sent or 'empty'!s} ignored: the limit is {limit or 'none'}")
    if limit and len(text) > int(limit):
        errors.append(f"{len(text)} characters, max_length {limit}")
    if re.search(r"[\r\n\t]", text):
        errors.append("line break or tab")
    if text != text.strip():
        errors.append("space at the start or end")
    if set(TAG.findall(text)) - set(TAG.findall(english_now)):
        errors.append("HTML tag that the English does not have")
    if text == english_now and status != "same":
        warnings.append('same as the English (set status "same" if that is right)')
    return errors, warnings


def ordered(en, current, new):
    """the language file in en.json's order; _comment and keys en.json no longer has are kept"""
    out = {k: v for k, v in current.items() if k.startswith("_")}
    merged = {**texts(current), **new}
    for k in en:
        if k in merged and not k.startswith("_"):
            out[k] = merged[k]
    for k, v in merged.items():
        if k not in out:
            out[k] = v
    return out


def do_import(args):
    if args.lang == "en":
        raise SystemExit("en.json is the source: edit it in the code, not by import")
    en_all, current = load("en"), load(args.lang)
    en = texts(en_all)
    rows = read_csv(args.infile)
    errors, warnings, new, seen, skipped = [], [], {}, set(), 0
    for n, row in enumerate(rows, start=2):  # line 1 = header
        key = (row.get("key") or "").strip()
        where = f"line {n} {key or '(no key)'}"
        if not key:
            errors.append(f"{where}: no key")
            continue
        if key in seen:
            errors.append(f"{where}: key twice in the file")
            continue
        seen.add(key)
        if key not in en:
            errors.append(f"{where}: unknown key (not in en.json)")
            continue
        if not (row.get("id") or ""):
            skipped += 1
            continue
        e, w = check_row(key, en[key], row)
        errors += [f"{where}: {x}" for x in e]
        warnings += [f"{where}: {x}" for x in w]
        if not e:
            new[key] = row["id"]
    for w in warnings:
        print("warning:", w)
    for e in errors:
        print("ERROR:", e)
    old = texts(current)
    added = sum(1 for k in new if k not in old)
    changed = sum(1 for k in new if k in old and old[k] != new[k])
    same = len(new) - added - changed
    print(
        f"{args.infile}: {len(rows)} rows, {len(new)} ok ({added} new, {changed} changed, {same} unchanged), "
        f"{skipped} empty, {len(errors)} errors, {len(warnings)} warnings"
    )
    if errors:
        print(f"Nothing written: fix the errors and import again.")
        return 1
    if args.dry_run:
        print("Dry run: nothing written.")
        return 0
    path = save(args.lang, ordered(en_all, current, new))
    left = [k for k in en if k not in texts(load(args.lang))]
    print(f"{path} written; {len(left)} keys still missing in {args.lang}.")
    return 0


def check(args):
    en, lang = texts(load("en")), texts(load(args.lang))
    problems = 0
    for k, v in lang.items():
        if k not in en:
            print(f"unknown key (not in en.json): {k}")
            problems += 1
        elif placeholders(v) != placeholders(en[k]):
            print(f"{k}: placeholders {placeholders(v)} differ from the English {placeholders(en[k])}")
            problems += 1
    missing = [k for k in en if k not in lang]
    print(f"{args.lang}.json: {len(lang)} texts, {len(missing)} missing, {problems} problems")
    return 1 if problems else 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    e = sub.add_parser("export", help="CSV of the keys a language does not have yet")
    e.add_argument("--lang", required=True)
    e.add_argument("--out", required=True)
    e.add_argument("--all", action="store_true", help="every key, also the translated ones (for a review)")
    e.add_argument("--with-parked", action="store_true", help="also the keys of parked features (" + ", ".join(PARKED) + ")")
    i = sub.add_parser("import", help="check a returned CSV and write <lang>.json")
    i.add_argument("--lang", required=True)
    i.add_argument("--in", dest="infile", required=True)
    i.add_argument("--dry-run", action="store_true", help="check only, write nothing")
    c = sub.add_parser("check", help="check a language file as it is")
    c.add_argument("--lang", required=True)
    args = ap.parse_args()
    if args.cmd == "export":
        export(args)
        return 0
    if args.cmd == "import":
        return do_import(args)
    return check(args)


if __name__ == "__main__":
    sys.exit(main())
