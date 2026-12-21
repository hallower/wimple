"""Summarize issue #26 shadow-mode results (rule engine scored against real bookings).

The shadow DB holds personal financial data (notification texts, booked accounts). Keep the
pulled file and the report out of the repository.

Usage (run from the Android project directory, wimple/):

    # pull databases/wimple_shadow.db from a connected debug build and report
    python -I tools/shadow_report.py --pull <adb-serial> [--out report.md]

    # or report on a file pulled earlier
    python -I tools/shadow_report.py --db <path to wimple_shadow.db> [--out report.md]

Verdicts (shadow_eval.verdict):
    HIT_READY      rule engine said READY with the booked accounts
    HIT_AMBIGUOUS  said AMBIGUOUS with the booked accounts
    WRONG          said AMBIGUOUS with other accounts
    WRONG_READY    said READY with other accounts (bulk confirm would book it wrong)
    NO_MAPPING     no full account pair: the user had to enter it
    TRANSFER_PAIR  booked by merging the two legs of a transfer
    IGNORED        dismissed, deleted or dropped as a duplicate
    (null)         still in the queue, or shadow was turned off before it was handled

Stage-2 exit criteria (issue #26): 14+ days and 100+ bookings, amount accuracy >= 98%,
wrong among READY <= 2%, auto-classified rate rising over time.
"""
import argparse
import collections
import datetime
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile

PACKAGE = "com.blogspot.charlie0301"
REMOTE = "databases/wimple_shadow.db"
KST = datetime.timezone(datetime.timedelta(hours=9))
HITS = ("HIT_READY", "HIT_AMBIGUOUS")
WRONGS = ("WRONG", "WRONG_READY")
BUCKET = 20


def pull(serial, dest_dir):
    """Copy the DB and its WAL (Android 9+ opens SQLite in WAL mode) into dest_dir."""
    env = dict(os.environ, MSYS_NO_PATHCONV="1")
    path = os.path.join(dest_dir, "wimple_shadow.db")
    for suffix in ("", "-wal", "-shm"):
        r = subprocess.run(
            ["adb", "-s", serial, "exec-out", "run-as", PACKAGE, "cat", REMOTE + suffix],
            capture_output=True, env=env,
        )
        if suffix == "" and (r.returncode != 0 or not r.stdout):
            sys.exit(f"could not pull {REMOTE}: debug build installed and shadow mode used?")
        if r.returncode == 0 and r.stdout and not r.stdout.startswith(b"cat:"):
            with open(path + suffix, "wb") as f:
                f.write(r.stdout)
    return path


def load(db_path):
    # Work on a copy so opening it (which may fold the WAL in) never touches the pulled file.
    tmp = tempfile.mkdtemp(prefix="shadow_")
    copy = os.path.join(tmp, "shadow.db")
    for suffix in ("", "-wal", "-shm"):
        if os.path.exists(db_path + suffix):
            shutil.copyfile(db_path + suffix, copy + suffix)
    con = sqlite3.connect(copy)
    con.row_factory = sqlite3.Row
    rows = [dict(r) for r in con.execute("SELECT * FROM shadow_eval ORDER BY noti_time")]
    mappings = con.execute("SELECT COUNT(*) FROM merchant_mapping").fetchone()[0] \
        if con.execute("SELECT name FROM sqlite_master WHERE name='merchant_mapping'").fetchone() else 0
    con.close()
    shutil.rmtree(tmp, ignore_errors=True)
    for r in rows:
        r["rule"] = json.loads(r["rule_json"]) if r.get("rule_json") else {}
        r["ai"] = json.loads(r["ai_json"]) if r.get("ai_json") else {}
    return rows, mappings


def pct(n, d):
    return "-" if d == 0 else f"{n * 100.0 / d:.1f}%"


def day(ms):
    return datetime.datetime.fromtimestamp(ms / 1000, KST).strftime("%Y-%m-%d")


def one_line(s, n=70):
    s = " ".join((s or "").split())
    return s if len(s) <= n else s[: n - 1] + "…"


def report(rows, mapping_count):
    out = []
    p = out.append
    resolved = [r for r in rows if r["verdict"]]
    booked = [r for r in resolved if r["verdict"] != "IGNORED"]
    verdicts = collections.Counter(r["verdict"] for r in resolved)
    amount_checked = [r for r in booked if r["amount_ok"] is not None]
    amount_ok = sum(1 for r in amount_checked if r["amount_ok"] == 1)
    hits = sum(verdicts[v] for v in HITS)
    ready_pred = verdicts["HIT_READY"] + verdicts["WRONG_READY"]
    span_days = (rows[-1]["noti_time"] - rows[0]["noti_time"]) / 86_400_000 if rows else 0

    p("# Shadow mode report (issue #26)")
    p("")
    if rows:
        p(f"Period: {day(rows[0]['noti_time'])} – {day(rows[-1]['noti_time'])} ({span_days:.1f} days)")
    p(f"Recorded: {len(rows)} · handled: {len(resolved)} · booked: {len(booked)} · "
      f"pending: {len(rows) - len(resolved)} · shadow mappings: {mapping_count}")
    p("")
    p("## Rates (over booked rows)")
    p("")
    p("| metric | value |")
    p("|---|---|")
    p(f"| amount accuracy (rule extraction vs booked) | {pct(amount_ok, len(amount_checked))} ({amount_ok}/{len(amount_checked)}) |")
    p(f"| auto-classified (HIT_READY + HIT_AMBIGUOUS) | {pct(hits, len(booked))} ({hits}/{len(booked)}) |")
    p(f"| wrong (WRONG + WRONG_READY) | {pct(verdicts['WRONG'] + verdicts['WRONG_READY'], len(booked))} |")
    p(f"| wrong among READY predictions | {pct(verdicts['WRONG_READY'], ready_pred)} ({verdicts['WRONG_READY']}/{ready_pred}) |")
    p(f"| median rule-engine time | {sorted(r['duration_ms'] for r in rows)[len(rows) // 2] if rows else '-'} ms |")
    p("")
    p("## Verdicts")
    p("")
    p("| verdict | count | share of handled |")
    p("|---|---|---|")
    for v in ("HIT_READY", "HIT_AMBIGUOUS", "WRONG", "WRONG_READY", "NO_MAPPING", "TRANSFER_PAIR", "IGNORED"):
        p(f"| {v} | {verdicts[v]} | {pct(verdicts[v], len(resolved))} |")
    p("")

    # Learning curve: auto-classified rate per block of bookings, in booking order.
    p(f"## Learning curve (blocks of {BUCKET} bookings)")
    p("")
    p("| bookings | auto-classified | READY | wrong |")
    p("|---|---|---|---|")
    ordered = sorted(booked, key=lambda r: r["resolved_at"])
    curve = []
    for i in range(0, len(ordered), BUCKET):
        b = ordered[i: i + BUCKET]
        h = sum(1 for r in b if r["verdict"] in HITS)
        curve.append(h / len(b))
        p(f"| {i + 1}–{i + len(b)} | {pct(h, len(b))} | "
          f"{pct(sum(1 for r in b if r['verdict'] == 'HIT_READY'), len(b))} | "
          f"{pct(sum(1 for r in b if r['verdict'] in WRONGS), len(b))} |")
    p("")

    # Where the rule engine fails, by app and merchant rule.
    p("## By app")
    p("")
    p("| app | booked | auto | no mapping | wrong | amount wrong | extract failed |")
    p("|---|---|---|---|---|---|---|")
    by_app = collections.defaultdict(list)
    for r in booked:
        by_app[r["app_label"] or r["package"]].append(r)
    for app, rs in sorted(by_app.items(), key=lambda kv: -len(kv[1])):
        p(f"| {app} | {len(rs)} | {sum(1 for r in rs if r['verdict'] in HITS)} | "
          f"{sum(1 for r in rs if r['verdict'] == 'NO_MAPPING')} | "
          f"{sum(1 for r in rs if r['verdict'] in WRONGS)} | "
          f"{sum(1 for r in rs if r['amount_ok'] == 0)} | "
          f"{sum(1 for r in rs if r['rule'].get('reason') == 'extract_failed')} |")
    p("")
    p("## Merchant rule used")
    p("")
    rules = collections.Counter(r["rule_name"] or "(extract failed)" for r in booked)
    p(" · ".join(f"{k} {v}" for k, v in rules.most_common()))
    p("")

    def listing(title, items, extra):
        p(f"## {title} ({len(items)})")
        p("")
        for r in items[:40]:
            p(f"- {day(r['noti_time'])} [{r['app_label']}] {one_line(r['title'], 30)} / "
              f"{one_line(r['text'])} — {extra(r)}")
        if len(items) > 40:
            p(f"- … {len(items) - 40} more")
        p("")

    listing("Amount wrong", [r for r in booked if r["amount_ok"] == 0],
            lambda r: f"rule {r['rule_amount']} vs booked {r['confirmed_amount']}")
    listing("Wrong when READY", [r for r in booked if r["verdict"] == "WRONG_READY"],
            lambda r: f"rule {r['rule'].get('leftAccountTitle')}/{r['rule'].get('rightAccountTitle')} "
                      f"merchant \"{r['rule_merchant']}\"")
    listing("Wrong", [r for r in booked if r["verdict"] == "WRONG"],
            lambda r: f"rule {r['rule'].get('leftAccountTitle')}/{r['rule'].get('rightAccountTitle')} "
                      f"merchant \"{r['rule_merchant']}\"")
    listing("Extraction failed", [r for r in booked if r["rule"].get("reason") == "extract_failed"],
            lambda r: f"booked {r['confirmed_amount']}")
    listing("No merchant extracted", [r for r in booked if r["rule_name"] in ("none", None)
                                      and r["rule"].get("reason") != "extract_failed"],
            lambda r: f"booked as \"{r['confirmed_merchant']}\"")

    p("## Stage-2 exit criteria")
    p("")
    rising = len(curve) >= 2 and curve[-1] > curve[0]
    checks = [
        ("14+ days", span_days >= 14, f"{span_days:.1f}"),
        ("100+ bookings", len(booked) >= 100, str(len(booked))),
        ("amount accuracy >= 98%", bool(amount_checked) and amount_ok / len(amount_checked) >= 0.98,
         pct(amount_ok, len(amount_checked))),
        ("wrong among READY <= 2%", ready_pred > 0 and verdicts["WRONG_READY"] / ready_pred <= 0.02,
         pct(verdicts["WRONG_READY"], ready_pred)),
        ("auto-classified rising", rising,
         " → ".join(f"{c * 100:.0f}%" for c in curve) or "-"),
    ]
    for name, ok, value in checks:
        p(f"- [{'x' if ok else ' '}] {name}: {value}")
    return "\n".join(out) + "\n"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--pull", metavar="SERIAL", help="adb serial of a device running a debug build")
    g.add_argument("--db", help="path to a pulled wimple_shadow.db")
    ap.add_argument("--save-db", metavar="DIR", help="with --pull: keep the pulled DB in DIR")
    ap.add_argument("--out", help="write the report here instead of stdout")
    a = ap.parse_args()

    if a.pull:
        dest = a.save_db or tempfile.mkdtemp(prefix="shadow_pull_")
        os.makedirs(dest, exist_ok=True)
        db = pull(a.pull, dest)
    else:
        db = a.db
    rows, mappings = load(db)
    text = report(rows, mappings)
    if a.out:
        with open(a.out, "w", encoding="utf-8") as f:
            f.write(text)
        print(f"wrote {a.out}")
    else:
        sys.stdout.reconfigure(encoding="utf-8")
        sys.stdout.write(text)


if __name__ == "__main__":
    main()
