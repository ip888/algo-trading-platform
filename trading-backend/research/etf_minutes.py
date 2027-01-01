"""Prepare public historical OHLCV only. Run with duckdb==1.4.4, no broker access."""
import argparse
import csv
import hashlib
import pathlib
import subprocess
import tempfile
from datetime import datetime
from zoneinfo import ZoneInfo
from collections import defaultdict

import duckdb

REV = "ef1551b11d8ee3e35c7521cf36deee155b43e77d"
BASE = f"https://huggingface.co/datasets/ggaddam/OHLCV-1m/resolve/{REV}/data"
ET = ZoneInfo("America/New_York")
SYMBOLS = ("SPY", "XLF", "XLE", "XLP", "XOP", "URA", "OIH", "QQQ", "GLD", "VIXY",
           "XLK", "XLV", "XLI", "XLC", "XLU", "XLB")
MONTHS = ["2023-11", "2023-12"] + [f"2024-{i:02d}" for i in range(1,13)] + [f"2025-{i:02d}" for i in range(1,6)]


EXTENSION = ("https://huggingface.co/datasets/Ashutosh53/OHLCV-1m/resolve/"
             "c3caa828b462249015462ef9a13f20271fe1b873/data")


def extract(db, out, tmp, month, base=BASE):
    local = tmp / "month.parquet"
    subprocess.run(["curl", "--fail", "--silent", "--show-error", "--location",
                    "--proto", "=https", "--retry", "2", "--max-time", "155",
                    "--max-filesize", "1600000000", "-o", str(local),
                    f"{base}/ohlcv_{month}.parquet"], check=True)
    with local.open("rb") as f:
        digest = hashlib.file_digest(f,"sha256").hexdigest()
    expected = {m:h for h,m in (line.split() for line in
                pathlib.Path(__file__).with_name("etf_months.sha256").read_text().splitlines())}
    if digest != expected[month]:
        raise ValueError("Archive hash mismatch for "+month)
    print("ETF23_INPUT", month, local.stat().st_size, digest, flush=True)
    # Cast to UTC wall clock first. No use of future high, low or close for filtering signals.
    rows = db.execute("""
        SELECT ticker, epoch_ms(timestamp::timestamp) AS ms, open, high, low, close, volume
        FROM read_parquet(?) WHERE ticker IN (SELECT unnest(?)) ORDER BY ticker,ms
    """, [str(local), list(SYMBOLS)]).fetchall()
    local.unlink()
    counts = defaultdict(int)
    with (out / (month+".csv")).open("w", newline="") as f:
        writer = csv.writer(f)
        for symbol, *values in rows:
            if symbol not in SYMBOLS or any(not isinstance(x,(int,float)) for x in values):
                raise ValueError("Invalid numeric row")
            ms = values[0]
            if ms % 60000:
                raise ValueError("Timestamp not minute aligned")
            stamp = datetime.fromtimestamp(ms/1000,ET)
            if not 570 <= 60*stamp.hour+stamp.minute < 960 or stamp.weekday()>=5:
                continue
            counts[symbol] += 1
            writer.writerow([symbol,*values])
    print("ETF23_COVERAGE", month, dict(counts), flush=True)
    if not counts.get("SPY") or len(counts)<4:
        raise ValueError("Missing benchmark or insufficient ETF coverage")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=pathlib.Path)
    parser.add_argument("--sample", action="store_true")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--forward", action="store_true")
    mode.add_argument("--cycles", action="store_true", help="2.4 warmup and evaluation windows")
    args = parser.parse_args()
    extra = [f"2025-{i:02d}" for i in range(6,13)] + [f"2026-{i:02d}" for i in range(1,4)]
    args.out.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory() as scratch, duckdb.connect() as db:
        db.execute("SET threads=2")
        db.execute("SET memory_limit='1700MB'")
        db.execute("SET TimeZone='UTC'")
        months = MONTHS+extra if args.forward else MONTHS
        if args.cycles:
            # Include 2.3 for the regression run. Each overlapping month is fetched once.
            months = [m for _,m in (line.split() for line in
                      pathlib.Path(__file__).with_name("etf_months.sha256").read_text().splitlines())]
        for month in (months[:1] if args.sample else months):
            extract(db,args.out,pathlib.Path(scratch),month,EXTENSION if month in extra else BASE)
