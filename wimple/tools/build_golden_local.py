"""Build the local golden-replay dataset for GoldenReplayTest from a real device (issue #26).

The output holds personal financial data (notification texts, accounts, ledger rows). It is
written to app/src/test/golden-local/, which is git-ignored — never commit it.

Usage (run from the Android project directory, wimple/):

    # pull from a connected debug build, then build the dataset
    python -I tools/build_golden_local.py --pull <adb-serial>

    # or build from files pulled earlier
    python -I tools/build_golden_local.py --dir <folder with the files below>

Files used (names as on the device):
    shared_prefs/wimple.ailog.xml    AI classification log: notifications + model answers
    databases/wimple_main.db         accounts, cached entries, monthly items
    databases/wimple_review.db       merchant mapping
    databases/wimple_extraction.db   extraction examples (prompt shots)

Then record the expected results once, with the code you want as the baseline:

    GOLDEN_RECORD=1 ./gradlew :app:testDebugUnitTest --tests '*GoldenReplayTest*'
"""
import argparse
import datetime
import html
import json
import os
import re
import sqlite3
import subprocess
import sys
import tempfile

PACKAGE = "com.blogspot.charlie0301"
PAIR_WINDOW_MS = 10 * 60 * 1000
KST = datetime.timezone(datetime.timedelta(hours=9))
FILES = {
    "wimple.ailog.xml": "shared_prefs/wimple.ailog.xml",
    "wimple_main.db": "databases/wimple_main.db",
    "wimple_review.db": "databases/wimple_review.db",
    "wimple_extraction.db": "databases/wimple_extraction.db",
}


def pull(serial, dest):
    env = dict(os.environ, MSYS_NO_PATHCONV="1")
    for name, remote in FILES.items():
        data = subprocess.run(
            ["adb", "-s", serial, "exec-out", "run-as", PACKAGE, "cat", remote],
            capture_output=True, env=env, check=True,
        ).stdout
        if not data:
            sys.exit(f"empty pull for {remote}: is a debug build installed?")
        with open(os.path.join(dest, name), "wb") as f:
            f.write(data)


def ymd(ms):
    return datetime.datetime.fromtimestamp(int(ms) / 1000, KST).strftime("%Y%m%d")


def load_ailog(path):
    raw = open(path, encoding="utf-8").read()
    entries = []
    for m in re.finditer(r'<string name="([^"]+)">(.*?)</string>', raw, re.S):
        try:
            value = json.loads(html.unescape(m.group(2)))
        except ValueError:
            continue
        if isinstance(value, list):
            entries.extend(e for e in value if isinstance(e, dict) and e.get("text"))
    entries.sort(key=lambda e: e["ts"])
    return entries


def queue_item(e):
    return {"pkg": e.get("p", ""), "label": e.get("label", ""), "title": e.get("title", ""),
            "text": e["text"], "time": e["ts"]}


def responses(e):
    out = {}
    for s in e.get("stages", []):
        if s.get("label") in ("extract", "similarity") and s["label"] not in out:
            out[s["label"]] = s.get("response")
    return out


def build(src):
    log = load_ailog(os.path.join(src, "wimple.ailog.xml"))
    main = sqlite3.connect(os.path.join(src, "wimple_main.db"))
    review = sqlite3.connect(os.path.join(src, "wimple_review.db"))
    extraction = sqlite3.connect(os.path.join(src, "wimple_extraction.db"))

    accounts = [{"what": w, "id": i, "type": t, "title": ti}
                for w, i, t, ti in main.execute("select what, id, type, title from accountinfo")]
    entries = [{"entry_id": i, "entry_date": ymd(d) + ".0001", "l_account": l, "l_account_id": li,
                "r_account": r, "r_account_id": ri, "item": it or "", "money": str(a),
                "memo": m or "", "app_id": ap or "", "total": ""}
               for i, d, l, li, r, ri, it, a, m, ap in main.execute(
                   "select id, date, leftAccount, leftAccountID, rightAccount, rightAccountID,"
                   " item, amount, memo, appID from entryinfo order by id")]
    monthly = [{"item_id": i, "l_account": l, "l_account_id": li, "r_account": r,
                "r_account_id": ri, "item": it or "", "money": str(a), "due_date": ymd(d)}
               for i, d, l, li, r, ri, it, a in main.execute(
                   "select id, date, leftAccount, leftAccountID, rightAccount, rightAccountID,"
                   " item, amount from monthlyitems order by id")]
    mappings = [{"merchant": k, "kind": kd, "l_type": lt, "l_id": li, "r_type": rt, "r_id": ri,
                 "last_used": lu, "hits": h}
                for k, kd, lt, li, rt, ri, lu, h in review.execute(
                    "select merchant_norm, kind, l_account_type, l_account_id, r_account_type,"
                    " r_account_id, last_used, hit_count from merchant_mapping")]
    examples = [{"text": t, "title": ti, "kind": kd, "merchant": m, "amount": a,
                 "last_used": lu, "hits": h}
                for t, ti, kd, m, a, lu, h in extraction.execute(
                    "select notification_text, notification_title, kind, merchant, amount,"
                    " last_used, hit_count from extraction_examples")]

    cases = []
    for n, e in enumerate(log):
        neighbours = [queue_item(o) for o in log
                      if o is not e and abs(o["ts"] - e["ts"]) <= PAIR_WINDOW_MS]
        cases.append({"name": f"{n:03d}_{e.get('label', '')}", "item": queue_item(e),
                      "queue": neighbours, "responses": responses(e)})

    return {"_comment": "LOCAL ONLY - personal financial data, do not commit",
            "accounts": accounts, "mappings": mappings, "examples": examples,
            "entries": entries, "monthly": monthly, "cases": cases}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--pull", metavar="SERIAL", help="adb serial of a device running a debug build")
    g.add_argument("--dir", help="folder holding previously pulled files")
    ap.add_argument("--out", default=os.path.join("app", "src", "test", "golden-local"))
    args = ap.parse_args()

    if args.pull:
        src = tempfile.mkdtemp(prefix="golden-")
        pull(args.pull, src)
    else:
        src = args.dir
    dataset = build(src)
    os.makedirs(args.out, exist_ok=True)
    out = os.path.join(args.out, "ai_replay.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(dataset, f, ensure_ascii=False, indent=1)
    print(f"{out}: {len(dataset['cases'])} cases, {len(dataset['accounts'])} accounts, "
          f"{len(dataset['mappings'])} mappings, {len(dataset['examples'])} examples, "
          f"{len(dataset['entries'])} entries, {len(dataset['monthly'])} monthly items")


if __name__ == "__main__":
    main()
