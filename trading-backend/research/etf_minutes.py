"""Prepare public historical OHLCV only. Run with duckdb==1.4.4, no broker access."""
import argparse
import csv
import hashlib
import pathlib
import subprocess
import tempfile

import duckdb

REV = "ef1551b11d8ee3e35c7521cf36deee155b43e77d"
BASE = f"https://huggingface.co/datasets/ggaddam/OHLCV-1m/resolve/{REV}/data"
SYMBOLS = ("SPY", "XLF", "XLE", "XLP", "XOP", "URA", "OIH", "QQQ", "GLD", "VIXY")
MONTHS = [f"2024-{i:02d}" for i in range(6,13)] + [f"2025-{i:02d}" for i in range(1,6)]


def extract(db, out, tmp, month):
    local = tmp / "month.parquet"
    subprocess.run(["curl", "--fail", "--silent", "--show-error", "--location",
                    "--proto", "=https", "--retry", "2", "--max-time", "155",
                    "--max-filesize", "1600000000", "-o", str(local),
                    f"{BASE}/ohlcv_{month}.parquet"], check=True)
    with local.open("rb") as f:
        digest = hashlib.file_digest(f,"sha256").hexdigest()
    print("ETF23_INPUT", month, local.stat().st_size, digest, flush=True)
    # Cast to UTC wall clock first. No use of future high, low or close for filtering signals.
    rows = db.execute("""
        SELECT ticker, epoch_ms(timestamp::timestamp) AS ms, open, high, low, close, volume
        FROM read_parquet(?) WHERE ticker IN (SELECT unnest(?)) ORDER BY ticker,ms
    """, [str(local), list(SYMBOLS)]).fetchall()
    local.unlink()
    counts = {}
    with (out / (month+".csv")).open("w", newline="") as f:
        writer = csv.writer(f)
        for symbol, *values in rows:
            if symbol not in SYMBOLS or any(not isinstance(x,(int,float)) for x in values):
                raise ValueError("Invalid numeric row")
            counts[symbol] = counts.get(symbol,0)+1
            writer.writerow([symbol,*values])
    print("ETF23_COVERAGE", month, counts, flush=True)
    if not counts.get("SPY") or len(counts)<4:
        raise ValueError("Missing benchmark or insufficient ETF coverage")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=pathlib.Path)
    parser.add_argument("--sample", action="store_true")
    args = parser.parse_args()
    args.out.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory() as scratch, duckdb.connect() as db:
        db.execute("SET threads=2")
        db.execute("SET memory_limit='1700MB'")
        db.execute("SET TimeZone='UTC'")
        for month in (MONTHS[:1] if args.sample else MONTHS):
            extract(db,args.out,pathlib.Path(scratch),month)
