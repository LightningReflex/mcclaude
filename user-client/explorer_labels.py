"""Reconcile Explorer labels without holding the daemon's drive-operation lock."""

from __future__ import annotations

import json
import re
import stat
import threading
import time
from bisect import bisect_right
from contextlib import contextmanager
from dataclasses import asdict, dataclass, replace
from pathlib import Path

from config import write_private_json


EXPLORER_MOUNT_POINTS = r"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2"
EXPLORER_LABEL_VALUE = "_LabelFromReg"
EXPLORER_DRIVE_LABEL = "McClaude"
LABEL_JOURNAL_BYTES = 48 * 1024
LABEL_JOURNAL_ENTRIES = 128
LABEL_CLEANUP_BATCH = 4
LABEL_WORK_SECONDS = 0.15
LABEL_RETRY_AGE = 30 * 24 * 60 * 60
_LABEL_TARGET = re.compile(r"\\\\127\.0\.0\.1@([1-9][0-9]{0,4})\\mc-[0-9a-f]{32}")
_LABEL_WARNINGS = {
    "explorer_label_unavailable": "Could not apply or refresh the McClaude label in Explorer",
    "explorer_label_state_unavailable": "Could not access the Explorer label journal",
    "explorer_label_cleanup_pending": "Explorer label cleanup is pending",
    "explorer_label_work_pending": "Explorer label reconciliation is still in progress",
    "explorer_label_cleanup_expired": "Explorer label cleanup is still pending past its automatic retry period",
    "explorer_label_ownership_unknown": "Some Explorer labels are waiting for ownership verification",
    "explorer_label_journal_full": "The Explorer label journal is full",
}


def explorer_mount_point_key(target: str) -> str:
    return EXPLORER_MOUNT_POINTS + "\\" + target.rstrip("\\").replace("\\", "#")


@dataclass(frozen=True)
class ExplorerLabel:
    target: str
    logon: str = ""
    drive: str = ""
    refresh: bool = True
    retired: int = 0

    def matches(self, target: str) -> bool:
        host, share = self.target.rsplit("\\", 1)
        return target.rstrip("\\").casefold() in {self.target, f"{host}\\davwwwroot\\{share}"}


def _validate_label(entry: ExplorerLabel) -> None:
    match = _LABEL_TARGET.fullmatch(entry.target)
    if match is None or int(match[1]) > 65535:
        raise ValueError
    if entry.logon or entry.drive:
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,48}", entry.logon) or not re.fullmatch(r"[A-Z]", entry.drive):
            raise ValueError
    if type(entry.refresh) is not bool or type(entry.retired) is not int or not 0 <= entry.retired <= 253402300799:
        raise ValueError


def read_explorer_labels(path: Path) -> dict[str, ExplorerLabel]:
    try:
        if not stat.S_ISREG(path.lstat().st_mode):
            raise ValueError
        with path.open("rb") as stream:
            data = stream.read(LABEL_JOURNAL_BYTES + 1)
    except FileNotFoundError:
        return {}
    if len(data) > LABEL_JOURNAL_BYTES:
        raise ValueError
    source = data.decode("utf-8")
    depth = 0
    in_string = escaped = False
    for symbol in source:
        if in_string:
            if escaped:
                escaped = False
            elif symbol == "\\":
                escaped = True
            elif symbol == '"':
                in_string = False
        elif symbol == '"':
            in_string = True
        elif symbol in "[{":
            depth += 1
            if depth > 3:
                raise ValueError
        elif symbol in "]}":
            depth -= 1
    document = json.loads(source)
    if not isinstance(document, dict) or set(document) not in ({"targets"}, {"entries"}):
        raise ValueError
    legacy = "targets" in document
    records = document["targets" if legacy else "entries"]
    if not isinstance(records, list) or len(records) > LABEL_JOURNAL_ENTRIES:
        raise ValueError
    entries = {}
    for record in records:
        if not legacy and (not isinstance(record, dict)
                           or set(record) != {"target", "logon", "drive", "refresh", "retired"}):
            raise ValueError
        # A legacy target gains ownership only through a verified current mapping.
        entry = ExplorerLabel(record) if legacy else ExplorerLabel(**record)
        _validate_label(entry)
        if entry.target in entries:
            raise ValueError
        entries[entry.target] = entry
    return entries


def _label_details(codes) -> list[dict[str, str]]:
    return [{"code": code, "message": message} for code, message in _LABEL_WARNINGS.items() if code in codes]


class ExplorerLabels:
    def __init__(self, path: Path, logon: str):
        self.path = path
        self.logon = logon
        self._lock = threading.Lock()
        self._done = threading.Event()
        self._done.set()
        self._generation = 0
        self._queued = False
        self._retry_expired = False
        self._force = None
        self._cursor = ""
        self._warnings = []

    @property
    def warnings(self) -> list[dict[str, str]]:
        return self._warnings

    def stopped_warnings(self, active_target: str | None) -> list[dict[str, str]]:
        try:
            entries = read_explorer_labels(self.path)
        except Exception:
            return _label_details({"explorer_label_state_unavailable"})
        codes = set()
        if any(entry.retired or entry.target != active_target or entry.logon != self.logon
               for entry in entries.values()):
            codes.add("explorer_label_cleanup_pending")
        if active_target in entries and entries[active_target].refresh:
            codes.add("explorer_label_unavailable")
        return _label_details(codes)

    @contextmanager
    def mapping_change(self, native, mappings):
        """Track the daemon's serialized drive mutations without holding a lock across I/O."""
        with self._lock:
            self._generation += 1
            if not self._done.is_set():
                self._queued = True
        try:
            yield
        finally:
            with self._lock:
                self._generation += 1
                self._start_if_ready(native, mappings)

    def reconcile(self, native, mappings, *, force=None, retry_expired=False) -> list[dict[str, str]]:
        """Coalesce explicit work and allow the follow-up to finish within the same wait budget."""
        deadline = time.monotonic() + LABEL_WORK_SECONDS
        with self._lock:
            if force is not None:
                self._force = (force, object())
            if self._done.is_set() or force is not None or retry_expired:
                self._queued = True
            self._retry_expired |= retry_expired
            self._start_if_ready(native, mappings)
            done = self._done
        if done.wait(max(0, deadline - time.monotonic())):
            with self._lock:
                followup = self._done
            followup.wait(max(0, deadline - time.monotonic()))
            with self._lock:
                if self._done.is_set() and not self._generation % 2:
                    return self._warnings
        return _label_details({"explorer_label_work_pending"})

    def _start_if_ready(self, native, mappings) -> None:
        # Called under the short scheduler lock. An odd generation is a drive mutation.
        if not self._queued or not self._done.is_set() or self._generation % 2:
            return
        done = self._done = threading.Event()
        try:
            threading.Thread(target=self._run, args=(native, mappings, done, self._retry_expired, self._generation),
                             name="mcclaude-explorer-labels", daemon=True).start()
        except Exception:
            self._warnings = _label_details({"explorer_label_state_unavailable"})
            done.set()
        else:
            self._queued = self._retry_expired = False

    def _same_generation(self, generation: int) -> bool:
        with self._lock:
            return self._generation == generation

    def _run(self, native, mappings, done: threading.Event, retry_expired: bool, generation: int) -> None:
        codes = set()
        try:
            deadline = time.monotonic() + LABEL_WORK_SECONDS
            entries = read_explorer_labels(self.path)
            current, pending = mappings()
            if self._same_generation(generation):
                self._apply_current(native, mappings, current, pending, generation, entries, codes)
            if self._same_generation(generation):
                self._cleanup(native, mappings, current, pending, entries, codes, deadline, retry_expired, generation)
        except Exception:
            # Label I/O includes pywin32 errors and user-controlled JSON decoding.
            codes.add("explorer_label_state_unavailable")
        finally:
            with self._lock:
                self._warnings = _label_details(codes)
                if retry_expired and self._generation != generation:
                    self._queued = self._retry_expired = True
                done.set()
                self._start_if_ready(native, mappings)

    def _save(self, entries: dict[str, ExplorerLabel]) -> None:
        if entries:
            write_private_json(self.path, {"entries": [asdict(entries[target]) for target in sorted(entries)]})
        else:
            self.path.unlink(missing_ok=True)

    def _apply_current(self, native, mappings, mapping, pending, generation, entries, codes) -> None:
        if mapping is None or (pending and pending != mapping):
            return
        target = mapping.explorer_remote
        entry = entries.get(target)
        if entry and entry.logon and entry.logon != self.logon:
            codes.add("explorer_label_ownership_unknown")
            return
        with self._lock:
            request = self._force
            force = request is not None and request[0] == target
        try:
            if not mapping.matches(native.target(mapping.drive)):
                return
            if entry is None and len(entries) >= LABEL_JOURNAL_ENTRIES:
                codes.add("explorer_label_journal_full")
                return
            has_label = native.has_label(target)
        except Exception:
            codes.add("explorer_label_unavailable")
            return
        if entry and entry.logon and not entry.refresh and has_label and not force:
            return
        intent = ExplorerLabel(target, self.logon, mapping.drive)
        if intent != entry:
            entries[target] = intent
            self._save(entries)
        try:
            current, pending = mappings()
            if current != mapping or (pending and pending != mapping):
                return
            if not mapping.matches(native.target(mapping.drive)):
                codes.add("explorer_label_unavailable")
                return
            # Check the committed generation after journal and drive I/O, just before the write.
            if not self._same_generation(generation):
                return
            if not has_label:
                native.set_label(target)
            if not native.notify_label(mapping):
                codes.add("explorer_label_unavailable")
                return
        except Exception:
            codes.add("explorer_label_unavailable")
            return
        entries[target] = replace(intent, refresh=False)
        self._save(entries)
        if force:
            with self._lock:
                if self._force is request:
                    self._force = None

    def _cleanup(self, native, mappings, current, pending, entries, codes, deadline, retry_expired, generation) -> None:
        protected = {mapping.explorer_remote for mapping in (current, pending) if mapping}
        candidates = sorted(entries.keys() - protected)
        if not candidates:
            return
        start = bisect_right(candidates, self._cursor)
        order = candidates[start:] + candidates[:start]
        logons = None
        changed = False
        now = int(time.time())
        for target in order[:LABEL_CLEANUP_BATCH]:
            if time.monotonic() >= deadline:
                break
            self._cursor = target
            entry = entries[target]
            if not entry.logon:
                codes.add("explorer_label_ownership_unknown")
                continue
            if entry.retired and now - entry.retired >= LABEL_RETRY_AGE and not retry_expired:
                codes.add("explorer_label_cleanup_expired")
                continue
            try:
                if entry.logon != self.logon:
                    if logons is None:
                        try:
                            logons = native.active_logons()
                        except Exception:
                            logons = set()
                    if self.logon not in logons or entry.logon in logons:
                        codes.add("explorer_label_ownership_unknown")
                        continue
                if time.monotonic() >= deadline:
                    break
                if any(mapping and mapping.explorer_remote == target for mapping in mappings()):
                    continue
                if entry.matches(native.target(entry.drive)):
                    codes.add("explorer_label_ownership_unknown")
                    continue
                if time.monotonic() >= deadline:
                    break
                if not entry.retired:
                    entries[target] = replace(entry, retired=now)
                    self._save(entries)
                    if time.monotonic() >= deadline:
                        break
                    if entry.matches(native.target(entry.drive)):
                        codes.add("explorer_label_ownership_unknown")
                        continue
                if not self._same_generation(generation):
                    break
                native.remove_label(target)
            except Exception:
                codes.add("explorer_label_cleanup_pending")
            else:
                del entries[target]
                changed = True
        if changed:
            self._save(entries)
        if entries.keys() - protected:
            codes.add("explorer_label_cleanup_pending")
