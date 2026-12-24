"""Synthetic research fixtures only."""
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path
from unittest.mock import patch
import json
import sys
import tempfile
import unittest

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
try:
    from capital_replay import selector_replay as replay
    from capital_replay import calibration_samples as c
finally:
    sys.path.pop(0)


def pair(minute, other="NEXT"):
    def window(t):
        return [f"2026-12-23T15:{t:02}:00Z","2026-12-23T21:00:00Z","SPY",".01",".005",".8",
                other,".02",".015",".8"]
    return "\t".join(window(minute-5)+window(minute))+"\n"


def prefixes(rows,labels=(),sources=()):
    windows = replay.unique_windows(rows)
    decisions = {key:[variant+"HOLD" for variant in replay.VARIANTS] for key in windows}
    replay.summarize(windows,decisions)
    return list(replay.fingerprints(windows,decisions,labels,sources))


def extend(folder):
    return replay.checkpoint(folder,prefixes([pair(15),pair(20)]))["new_windows"]


class SelectorReplayTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.saved = self.folder / replay.NAME
        self.first = prefixes([pair(15)])
        self.more = prefixes([pair(15),pair(20)])

    def test_duplicate_is_one_window_and_revised_target_is_invalid(self):
        self.assertEqual(self.first,prefixes([pair(15)]*2))
        self.assertEqual(self.more,prefixes([pair(20),pair(15),pair(20)]))
        with self.assertRaises(ValueError):
            prefixes([pair(15),pair(15,"OTHER")])

    def test_one_result_per_fixture_and_clock(self):
        windows = replay.unique_windows([pair(15)])
        key, = windows
        row = [v+"HOLD" for v in replay.VARIANTS]
        for bad in ({},{key:row[:-1]},{key:row[::-1]},{key:row+row},{key:[row[0]]*6},
                    {key:row,"extra":row}):
            with self.assertRaises(ValueError):
                replay.summarize(windows,bad)
        self.assertEqual(6,len(replay.summarize(windows,{key:row})))

    def test_retry_restart_and_revised_prefix(self):
        replay.checkpoint(self.folder,self.first,True)
        self.assertEqual(1,extend(self.folder))
        inode = self.saved.stat().st_ino
        self.assertEqual(0,extend(self.folder))
        self.assertEqual(inode,self.saved.stat().st_ino)
        before = self.saved.read_bytes()
        self.assertEqual(0o600,self.saved.stat().st_mode & 0o777)
        self.assertEqual({"prefix","schema","windows"},set(json.loads(before)))
        for bad in ([],self.first,prefixes([pair(15,"OTHER"),pair(20)]),
                    prefixes([pair(10),pair(15),pair(20)])):
            with self.assertRaises(ValueError):
                replay.checkpoint(self.folder,bad)
        self.assertEqual(before,self.saved.read_bytes())

    def test_two_processes_add_each_window_once(self):
        replay.checkpoint(self.folder,self.first,True)
        with ProcessPoolExecutor(2) as pool:
            self.assertEqual([0,1],sorted(pool.map(extend,[self.folder]*2)))
        self.assertEqual(0,extend(self.folder))

    def test_fault_before_or_after_atomic_publication(self):
        replay.checkpoint(self.folder,self.first,True)
        before = self.saved.read_bytes()
        with patch.object(replay.os,'replace',side_effect=OSError):
            with self.assertRaises(OSError):
                extend(self.folder)
        self.assertEqual(before,self.saved.read_bytes())
        with patch.object(replay.os,'fsync',side_effect=[None,OSError()]):
            with self.assertRaises(OSError):
                extend(self.folder)
        self.assertEqual(0,extend(self.folder))

    def test_missing_corrupt_and_unsafe_paths_cannot_reset_state(self):
        with self.assertRaises(FileNotFoundError):
            extend(self.folder)
        self.saved.write_bytes(b'{}')
        self.saved.chmod(0o600)
        with self.assertRaises(ValueError):
            extend(self.folder)
        with self.assertRaises(ValueError):
            replay.checkpoint(self.folder,self.first,True)
        self.saved.unlink()
        self.saved.symlink_to(self.folder/"absent")
        with self.assertRaises(OSError):
            extend(self.folder)
        self.folder.chmod(0o755)
        with self.assertRaises(ValueError):
            extend(self.folder)

    def test_fingerprint_includes_only_prior_mature_development_labels(self):
        def labels(day,available,feed="DEVELOPMENT"):
            return [f"{feed}\tSPY\t2026-12-{day}T15:15:00Z\t2026-12-{day}T21:00:00Z"
                    f"\t.01\t.005\t.8\t30\t2026-12-{available}T18:00:00Z\t12\n"]
        self.assertEqual(self.first,prefixes([pair(15)],labels(23,23)))
        self.assertEqual(self.first,prefixes([pair(15)],labels(22,23)))
        self.assertNotEqual(self.first,prefixes([pair(15)],labels(22,22)))
        with self.assertRaises(ValueError):
            prefixes([pair(15)],labels(22,22,"IEX"))
        source = self.folder/"fixture"
        source.write_text("v1")
        old = prefixes([pair(15)],sources=[source])
        source.write_text("v2")
        self.assertNotEqual(old,prefixes([pair(15)],sources=[source]))

    def test_compiled_java_selector_counts_duplicate_only_once(self):
        book = c.Book()
        book.tape_hash = "synthetic"
        day = c.instant('2026-12-23T15:15:00Z')
        for _ in range(20):
            day -= c.timedelta(days=1)
            while day.weekday() > 4:
                day -= c.timedelta(days=1)
            book.record("DEVELOPMENT","NEXT",day,day.replace(hour=21,minute=0),
                        .02,.015,.8,30,day+c.timedelta(minutes=40),90)
        result = c.report(book,[pair(15)]*2,replay_dir=self.folder,initialize=True)
        self.assertFalse(result["activation"])
        self.assertEqual(1,result["pairs"])
        self.assertEqual(1,result["replay"]["new_windows"])
        self.assertEqual(1,result["selector"]["cash_30_ADD_FROM_CASH"])
        self.assertEqual(1,result["selector"]["full_30_HOLD"])
        self.assertEqual(6,sum(result["selector"].values()))
        self.assertNotIn("NEXT",json.dumps(result))
