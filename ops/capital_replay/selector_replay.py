"""Local development only. Reconcile a complete chronological replay with its durable prefix."""

from collections import Counter
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import secrets
import stat
from zoneinfo import ZoneInfo

ET = ZoneInfo("America/New_York")
ROOT = Path(__file__).resolve().parents[2]
NAME = "rotation-selector-v1.json"
VARIANTS = tuple(f"{funds}_{minutes}_" for minutes in (15,30,60) for funds in ("cash","full"))
ACTIONS = ("INSUFFICIENT","HOLD","ADD_FROM_CASH","EXIT_ONLY","EXIT_FOR_SWITCH")


def utc(value):
    t = datetime.fromisoformat(value.replace("Z","+00:00"))
    if t.tzinfo is None:
        raise ValueError("Missing offset")
    return t.astimezone(timezone.utc)


def unique_windows(lines):
    windows = {}
    for line in lines:
        fields = line.removesuffix("\n").split("\t")
        if len(fields) != 20 or "\n" in line[:-1] or "\r" in line:
            raise ValueError("Invalid pair")
        key = utc(fields[10]).isoformat().replace("+00:00","Z")
        if windows.setdefault(key,line) != line:
            raise ValueError("Conflicting pair")
    return dict(sorted(windows.items()))


def summarize(windows, decisions):
    if not isinstance(decisions,dict) or decisions.keys() != windows.keys():
        raise ValueError("Incomplete result")
    counts = Counter()
    for row in decisions.values():
        if not isinstance(row,list) or len(row) != len(VARIANTS) or any(
                not isinstance(action,str) or not action.startswith(prefix)
                or action[len(prefix):] not in ACTIONS for prefix,action in zip(VARIANTS,row)):
            raise ValueError("Invalid decision")
        counts.update(row)
    return dict(counts)


def fingerprints(windows, decisions, labels, sources):
    """Exclude current-day and not-yet-available outcomes from each day's training digest."""
    digest = hashlib.sha256(b"selector-development-v1")
    for path in sources:
        digest.update(hashlib.sha256(path.read_bytes()).digest())
    available = []
    for line in labels:
        fields = line.split("\t")
        if len(fields) != 10 or fields[0] != 'DEVELOPMENT':
            raise ValueError("Development labels required")
        day = max(utc(fields[i]).astimezone(ET).date() for i in (2,8))
        available.append((day,line))
    available.sort()
    cursor = 0
    for key in sorted(windows):
        session = utc(key).astimezone(ET).date()
        while cursor < len(available) and available[cursor][0] < session:
            digest.update(hashlib.sha256(available[cursor][1].encode()).digest())
            cursor += 1
        body = json.dumps([key,windows[key],decisions[key]],separators=(',',':'))
        digest.update(hashlib.sha256(body.encode()).digest())
        yield digest.hexdigest()


def checkpoint(folder, prefixes, initialize=False):
    """Publish one cumulative count and digest. Never append a batch total to a previous total."""
    if not prefixes or folder.resolve().is_relative_to(ROOT):
        raise ValueError("Require a nonempty study outside the checkout")

    def encoded(n):
        return (json.dumps(dict(schema="selector_replay_v1",windows=n,prefix=prefixes[n-1]),
                           sort_keys=True,allow_nan=False)+"\n").encode()

    d = os.open(folder,os.O_RDONLY|os.O_NOFOLLOW|os.O_DIRECTORY)
    try:
        meta = os.fstat(d)
        if meta.st_uid != os.getuid() or meta.st_mode & 0o077:
            raise ValueError("Unsafe replay directory")
        # Lock the stable directory, never the file being replaced.
        fcntl.flock(d,fcntl.LOCK_EX)
        prior = 0
        if initialize:
            if os.listdir(d):
                raise ValueError("Initialize only in an empty directory")
        else:
            fd = os.open(NAME,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK,dir_fd=d)
            with os.fdopen(fd,"rb") as f:
                meta = os.fstat(fd)
                if (not stat.S_ISREG(meta.st_mode) or meta.st_uid != os.getuid()
                        or meta.st_mode & 0o077 or meta.st_nlink != 1 or meta.st_size > 512):
                    raise ValueError("Unsafe replay file")
                data = f.read(513)
                doc = json.loads(data)
                prior = doc.get("windows") if isinstance(doc,dict) else None
                if type(prior) is not int or not 1 <= prior <= len(prefixes) or data != encoded(prior):
                    raise ValueError("Prior replay differs or is incomplete")
        if prior < len(prefixes):
            tmp = ".pending-"+secrets.token_hex(16)
            fd = os.open(tmp,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600,dir_fd=d)
            try:
                with os.fdopen(fd,"wb") as f:
                    f.write(encoded(len(prefixes)))
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(tmp,NAME,src_dir_fd=d,dst_dir_fd=d)
            finally:
                try:
                    os.unlink(tmp,dir_fd=d)
                except FileNotFoundError:
                    pass
        os.fsync(d)
        return dict(windows=len(prefixes),already_recorded=prior,new_windows=len(prefixes)-prior)
    finally:
        os.close(d)
