"""Make a snapshot of the database on the server.

Usage (inside the container): python -m app.snapshot [--keep N]
Writes /data/snapshots/ppltrades-YYYYmmdd-HHMMSS.db (next to DB_PATH) using the SQLite
online backup API (safe while the app is running) and keeps only the newest N snapshots.
"""

from __future__ import annotations

import argparse
import glob
import os
import sqlite3
import time


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--keep", type=int, default=30, help="how many snapshots to keep (default 30)")
    args = parser.parse_args()

    db_path = os.environ.get("DB_PATH", "").strip() or "/data/ppltrades.db"
    out_dir = os.path.join(os.path.dirname(os.path.abspath(db_path)), "snapshots")
    os.makedirs(out_dir, mode=0o700, exist_ok=True)
    os.chmod(out_dir, 0o700)
    out = os.path.join(out_dir, time.strftime("ppltrades-%Y%m%d-%H%M%S.db", time.gmtime()))

    src = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        os.close(os.open(out, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
        try:
            dst = sqlite3.connect(out)
            try:
                src.backup(dst)
                if dst.execute("PRAGMA quick_check").fetchall() != [("ok",)]:
                    raise RuntimeError("snapshot failed SQLite quick_check")
                if dst.execute("PRAGMA foreign_key_check").fetchone() is not None:
                    raise RuntimeError("snapshot contains broken foreign keys")
            finally:
                dst.close()
        except Exception:
            os.remove(out)
            raise
    finally:
        src.close()
    print(out)

    snapshots = sorted(glob.glob(os.path.join(out_dir, "ppltrades-*.db")))
    for old in snapshots[:-args.keep] if args.keep > 0 else []:
        os.remove(old)


if __name__ == "__main__":
    main()
