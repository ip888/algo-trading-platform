"""Offline adapter. Emits only the calibration schema to a local Java child via stdin."""

from collections import Counter, defaultdict
from statistics import mean
from datetime import datetime, time, timedelta
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import stat
import secrets
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ops/github-runner-probe"))
try:
    from market_observation import instant, stamp, rank_candidates, ET
    from shadow_followup import compare_horizons, private_opportunities, STEP
finally:
    sys.path.pop(0)
if __package__:
    from . import selector_replay as replay
    from . import orb_portfolio as orb
else:
    import selector_replay as replay
    import orb_portfolio as orb

HORIZONS = (15, 30, 60)


class Book:
    """Keep exact labels once and reject revisions. Training availability is the first actual observation."""
    def __init__(self):
        self.rows = {}
        self.coverage = Counter()
        self.tape_hash = None
        self.comparisons = defaultdict(dict)

    def record(self, feed, symbol, at, close, momentum, excess, efficiency, horizon, available, gross):
        if (feed not in ("DEVELOPMENT","IEX","SIP") or horizon not in HORIZONS
                or not symbol.isascii() or not symbol.isalpha() or not symbol.isupper()
                or not 1 <= len(symbol) <= 8 or not all(math.isfinite(v) for v in (momentum,excess,efficiency,gross))
                or not 0 <= efficiency <= 1 or abs(gross) >= 10000 or abs(momentum) >= 1 or abs(excess) >= 1
                or at + timedelta(minutes=horizon+10) > min(close,available)):
            raise ValueError("Invalid calibration row")
        key = feed,symbol,at,horizon
        value = close,momentum,excess,efficiency,gross
        old = self.rows.get(key)
        if old is not None:
            if old[0] != value:
                raise ValueError("Conflicting label")
            available = min(available,old[1])
        self.rows[key] = value,available

    def lines(self):
        for (feed,symbol,at,horizon), ((close,momentum,excess,efficiency,gross),available) in sorted(self.rows.items()):
            yield '\t'.join(map(str,(feed,symbol,stamp(at),stamp(close),momentum,excess,
                                     efficiency,horizon,stamp(available),gross))) + '\n'


def index_bars(bars):
    result = {}
    for row in bars:
        key = instant(row['t'])
        result[key] = None if key in result else row
    return result


def aligned_path(series, at, horizon, *, prior=None):
    """No interpolation over halts or missing intervals. Endpoints are opens of completed bars."""
    rows = []
    required = 1 + horizon//5
    for i in range(1, required+1):
        t = at+i*STEP
        row = series.get(t)
        if row is None:
            continue
        values = [row.get(k) for k in "ohlcv"]
        if any(type(v) not in (float,int) or not math.isfinite(v) or v <= 0 for v in values):
            continue
        o,h,l,c,_ = values
        if not l <= min(o,c) <= max(o,c) <= h:
            continue
        if prior is not None:
            bar = tuple(values)
            if prior.setdefault(t, bar) != bar:
                raise ValueError("Conflicting calibration bar")
        rows.append(o)
    # Inspect valid bars even after a gap for revisions, but never fill a gap from prior.
    if len(rows) != required:
        return None
    return 10000 * (rows[-1]/rows[0] - 1)


def contrast(book, paths, at, horizon, leader, universe):
    """Compare a frozen positive rank with a simultaneous, equally weighted basket."""
    if not leader:
        book.coverage["no_leader_horizons"] += 1
        return
    legs = []
    for delay in (0,1):
        values = {s:aligned_path(paths.get(s,{}),at+delay*STEP,horizon) for s in universe}
        if any(v is None for v in values.values()):
            book.coverage["missing_comparisons"] += 1
            return
        legs.append((values[leader],values[leader]-mean(values.values())))
    book.comparisons[horizon][at] = (legs[0][0]-10,legs[0][1],legs[1][0]-20,legs[1][1])


def comparisons(book):
    output = {}
    for h, windows in book.comparisons.items():
        days = defaultdict(list)
        for at, row in windows.items():
            days[at.astimezone(ET).date()].append(row)
        daily = [tuple(map(mean,zip(*values))) for values in days.values()]
        names = ("net_10bp","excess_vs_basket","delayed_net_20bp","delayed_excess_vs_basket")
        stats = dict(zip(names,map(mean,zip(*daily))))
        stressed = sorted(row[2] for row in daily)
        output[str(h)] = dict(stats,days=len(days),windows=len(windows),
                              delayed_net_ex_best_day=mean(stressed[:-1]) if len(days)>1 else None)
    return output


def decision_inputs(bars, opened, close, at, ranked):
    """Stage prefix-only observations independently of outcome availability."""
    result = []
    previous = rank_candidates(bars,orb.SYMBOLS,opened,at-STEP)
    for when,ranking in ((at-STEP,previous),(at,ranked)):
        if ranking.get("status") != "observed":
            return None
        rows = ranking["ranking"]
        held = next(x for x in rows if x["symbol"] == "SPY")
        other = next((x for x in rows if x["symbol"] != "SPY" and x["positive"]),None)
        result.extend((stamp(when), stamp(close)))
        for row in (held,other):
            if row is None:
                result.extend(("-",0,0,0))
            else:
                result.extend((row["symbol"],row["return_30m"],row["excess"],row["efficiency"]))
    return '\t'.join(map(str,result))+'\n'


def history(folder, decision_rows=None):
    book = Book()
    data,_,_,book.tape_hash = orb.load(folder,5)
    for day in sorted(data):
        if day in orb.BLACKOUT:
            continue
        open_at = datetime.combine(datetime.fromisoformat(day).date(),time(9,30),ET)
        close = open_at + timedelta(minutes=210 if day=="2026-11-27" else 390)
        bars = {s:[dict(t=stamp(open_at+timedelta(minutes=i)), **dict(zip('ohlcv',v)))
                   for i,v in series.items()] for s,series in data[day].items()}
        paths = {s:index_bars(v) for s,v in bars.items()}
        book.coverage["sessions"] += 1
        # These fixed windows are more than one hour apart. No use of current-day daily bars.
        for minute in (45,120,240):
            at = open_at + timedelta(minutes=minute)
            if at >= close:
                continue
            ranked = rank_candidates(bars,orb.SYMBOLS,open_at,at)
            if decision_rows is not None:
                pair = decision_inputs(bars,open_at,close,at,ranked)
                if pair is not None:
                    decision_rows.append(pair)
                else:
                    book.coverage["missing_pairs"] += 1
            if ranked.get('status') != 'observed':
                book.coverage["missing_windows"] += 1
                continue
            book.coverage["observed_windows"] += 1
            # Freeze the choice now. Never replace a name based on future coverage.
            for horizon in HORIZONS:
                if at + timedelta(minutes=horizon+15) <= close:
                    contrast(book,paths,at,horizon,ranked['leader'],orb.SYMBOLS)
            for row in ranked['ranking']:
                for horizon in HORIZONS:
                    through = at + timedelta(minutes=horizon+10)
                    if through > close:
                        continue
                    gross = aligned_path(paths[row['symbol']],at,horizon)
                    if gross is None:
                        book.coverage["incomplete_labels"] += 1
                        continue
                    book.record("DEVELOPMENT",row['symbol'],at,close,row['return_30m'],
                                row['excess'],row['efficiency'],horizon,through,gross)
    return book


def observations(snapshots):
    """Compare only contemporaneously frozen B choices with later same-session evidence."""
    book = Book()
    ordered = sorted(snapshots,key=lambda s: instant(s['observed_at']))
    choices = {}
    rejected, expected, observed = set(), set(), set()
    histories = defaultdict(dict)
    for i,first in enumerate(ordered):
        frozen = private_opportunities(first).get("frozen")
        if not frozen or first.get("opportunities",{}).get("frozen") != frozen:
            rejected.add((instant(first['observed_at']), first.get('capture_finished_at'),
                          (first.get('shadow_universe') or {}).get('feed')))
            continue
        feed = first["shadow_universe"]["feed"]
        if feed not in ("iex","sip"):
            raise ValueError("Unknown origin")
        close = instant(first['session']['close'])
        at = instant(frozen['as_of'])
        if choices.setdefault((feed,at), (close,frozen)) != (close,frozen):
            raise ValueError("Conflicting frozen choice")
        # Freeze the denominator before looking for follow-ups. Many snapshots
        # can cover the same label, but no two partial paths may be spliced.
        eligible = [(row, h, at + timedelta(minutes=h+10)) for row in frozen['features']
                    for h in HORIZONS if at + timedelta(minutes=h+10) <= close]
        expected.update((feed, row['symbol'], at, h) for row, h, _ in eligible)
        for later in ordered[i+1:]:
            if later["session"].get('open') != first["session"]["open"]:
                continue
            if compare_horizons(first,later)["status"] != "observed":
                continue
            end = instant(later['shadow_universe']['as_of'])
            available = instant(later['capture_finished_at'])
            bars = {s:index_bars(v) for s,v in later['shadow_universe']['bars'].items()}
            for row, horizon, through in eligible:
                if through > end:
                    continue
                symbol = row['symbol']
                observed.add((feed, symbol, at, horizon))
                gross = aligned_path(bars.get(symbol, {}), at, horizon, prior=histories[feed, symbol])
                if gross is not None:
                    book.record(feed.upper(),symbol,at,close,row["momentum"],
                                row["relative_return"],row["efficiency"],horizon,available,gross)
    book.coverage.update(frozen_snapshots=len(choices), not_frozen=len(rejected),
                         expected_pairs=len(expected), unobserved_pairs=len(expected - observed),
                         incomplete_pairs=len(observed) - len(book.rows))
    return book


def unique_fields(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("Duplicate observation field")
    return result


def owner_file(path):
    # Existing owner-only input only. No decryption, copying or permission changes.
    fd = os.open(path,os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as f:
        meta = os.fstat(fd)
        if (not stat.S_ISREG(meta.st_mode) or meta.st_uid != os.getuid()
                or meta.st_mode & 0o077 or meta.st_size > 16000000):
            raise ValueError("Unsafe input")
        return json.load(f, object_pairs_hook=unique_fields)


def report(book, decision_rows=None, *, replay_dir=None, initialize=False):
    if (replay_dir is not None and decision_rows is None) or (initialize and replay_dir is None):
        raise ValueError("Replay requires a selector study")
    src = ROOT/'trading-backend/src/main/java/com/trading'
    sources = (src/'risk/CapitalAllocation.java',src/'portfolio/CapitalRotation.java',
               src/'portfolio/RotationCalibration.java',Path(__file__).with_name('CalibrationStudy.java'))
    if decision_rows is not None:
        if not book.tape_hash:
            raise ValueError("Development only")
        windows = replay.unique_windows(decision_rows)
        sources += (Path(__file__).with_name('SelectorStudy.java'),)
    with tempfile.TemporaryDirectory() as out:
        subprocess.run(['java','-m','jdk.compiler/com.sun.tools.javac.Main','-d',out,*sources],
                       check=True,capture_output=True,timeout=90)
        r = subprocess.run(['java','-cp',out,'com.trading.portfolio.CalibrationStudy'],
                           input=''.join(book.lines()),text=True,capture_output=True,check=True,timeout=120)
        if decision_rows is not None:
            selector = subprocess.run(['java','-cp',out,'com.trading.portfolio.SelectorStudy','--by-window'],
                        input=''.join(book.lines())+'--\n'+''.join(windows.values()),
                        text=True,capture_output=True,check=True,timeout=120)
    result = dict(schema="rotation_calibration_v1",coverage=book.coverage,rows=len(book.rows),
                  metrics=json.loads(r.stdout),activation=False)
    dates = {key[2].astimezone(ET).date() for key in book.rows}
    result.update(sessions_with_labels=len(dates),
                  first_session=min(dates).isoformat() if dates else None,
                  last_session=max(dates).isoformat() if dates else None)
    if decision_rows is not None:
        decisions = json.loads(selector.stdout)
        result.update(selector=replay.summarize(windows,decisions),pairs=len(windows))
        if replay_dir is not None:
            policy = (*sources,Path(__file__),Path(replay.__file__),Path(orb.__file__),
                      ROOT/'ops/github-runner-probe/market_observation.py')
            prefixes = list(replay.fingerprints(windows,decisions,book.lines(),policy))
            result['replay'] = replay.checkpoint(replay_dir,prefixes,initialize)
    if book.tape_hash:
        result.update(tape_sha256=book.tape_hash,development_leader_bps=comparisons(book))
    return result


def archive(folder, result):
    """Immutable cumulative report outside the checkout. Never store raw rows or snapshots."""
    if not result["rows"] or not result["metrics"] or result["activation"] is not False:
        raise ValueError("Incomplete report")
    if folder.resolve().is_relative_to(ROOT):
        raise ValueError("Use a separate private directory")
    data = (json.dumps(result,sort_keys=True,allow_nan=False)+'\n').encode()
    name = "calibration-" + hashlib.sha256(data).hexdigest() + ".json"
    d = os.open(folder,os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        meta = os.fstat(d)
        if meta.st_uid != os.getuid() or meta.st_mode & 0o077:
            raise ValueError("Unsafe destination")
        tmp = ".calibration-" + secrets.token_hex(16)
        fd = os.open(tmp,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600,dir_fd=d)
        try:
            with os.fdopen(fd,'wb') as f:
                f.write(data)
                f.flush()
                os.fsync(f.fileno())
            try:
                os.link(tmp,name,src_dir_fd=d,dst_dir_fd=d,follow_symlinks=False)
            except FileExistsError:
                found = os.open(name,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK,dir_fd=d)
                with os.fdopen(found,'rb') as prior:
                    meta = os.fstat(found)
                    if (not stat.S_ISREG(meta.st_mode) or meta.st_uid != os.getuid()
                            or meta.st_mode & 0o077 or prior.read(len(data)+1) != data):
                        raise ValueError("Invalid archive entry")
        finally:
            os.unlink(tmp,dir_fd=d)
        os.fsync(d)
    finally:
        os.close(d)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument('--tapes',type=Path)
    inputs.add_argument('--owner-files',type=Path,nargs='+')
    parser.add_argument('--archive',type=Path,help='Existing owner-only aggregate history directory')
    parser.add_argument('--selector',action='store_true',help='Exercise the selector with development data only')
    parser.add_argument('--replay-dir',type=Path,help='Dedicated private selector checkpoint directory')
    parser.add_argument('--init-replay',action='store_true',help='Create the first checkpoint in an empty directory')
    args = parser.parse_args()
    if (args.replay_dir and not args.selector) or (args.init_replay and not args.replay_dir):
        parser.error('Replay requires --selector --tapes and --replay-dir')
    if args.replay_dir and args.archive and args.replay_dir.resolve() == args.archive.resolve():
        parser.error('Use separate directories for archives and replay')
    if args.selector and not args.tapes:
        parser.error('Selector study requires development tapes')
    try:
        pairs = [] if args.selector else None
        book = history(args.tapes,pairs) if args.tapes else observations(map(owner_file,args.owner_files))
        result = report(book,pairs,replay_dir=args.replay_dir,initialize=args.init_replay)
        if args.archive:
            archive(args.archive,result)
        print(json.dumps(result,sort_keys=True,allow_nan=False))
    except (ValueError, KeyError, TypeError, OverflowError, AttributeError, OSError, subprocess.SubprocessError):
        parser.exit(2,"Calibration incomplete. No authorization.\n")
