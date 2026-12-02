"""Cumulative spend per budget scope, kept outside run directories.

A scope is one notice under one prompt profile ("<noticeKey>/<profile>") unless named explicitly.
The per-run check in budget.py only sees the current run; this ledger adds every earlier run, so a
new run or a cache-reusing rerun never starts from zero.

- reserve(): inside one write transaction, spent + active reservations + this reservation must stay
  within the scope limit, so concurrent requests cannot each pass on the same headroom.
- settle(): returned usage replaces the reservation, including incomplete responses that were billed.
- fail_unknown(): a call that returned no usage keeps its full reserved amount as spent. It may or
  may not have been billed; the ledger does not assume it was free.
- charges are keyed by response id (or run:stage), so recording or importing twice counts once.
"""
import sqlite3
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

from .util import read_json

DEFAULT_LIMIT = 1200.0
PASS = "PASS"
BLOCKED = "BLOCKED"

SCHEMA = """
CREATE TABLE IF NOT EXISTS charges (
  event_id TEXT PRIMARY KEY, scope TEXT NOT NULL, run_id TEXT, stage TEXT,
  credits REAL NOT NULL, kind TEXT NOT NULL, note TEXT, recorded_at TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS reservations (
  reservation_id TEXT PRIMARY KEY, scope TEXT NOT NULL, run_id TEXT, stage TEXT,
  reserved REAL NOT NULL, status TEXT NOT NULL, created_at TEXT NOT NULL, closed_at TEXT);
CREATE TABLE IF NOT EXISTS scope_limits (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, limit_credits REAL NOT NULL,
  reason TEXT NOT NULL, set_at TEXT NOT NULL);
"""


def default_scope(notice_key, profile_name):
    return f"{notice_key}/{profile_name}"


def _now():
    return datetime.now(timezone.utc).isoformat()


class Ledger:
    def __init__(self, root):
        self.path = Path(root) / "ledger.sqlite"
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with closing(self._conn()) as c:
            c.executescript(SCHEMA)

    def _conn(self):
        c = sqlite3.connect(self.path, timeout=30, isolation_level=None)
        c.row_factory = sqlite3.Row
        return c

    def _limit(self, c, scope):
        row = c.execute("SELECT limit_credits FROM scope_limits WHERE scope=? ORDER BY seq DESC LIMIT 1",
                        (scope,)).fetchone()
        return row[0] if row else DEFAULT_LIMIT

    def _state(self, c, scope):
        spent = c.execute("SELECT COALESCE(SUM(credits),0) FROM charges WHERE scope=?", (scope,)).fetchone()[0]
        active = c.execute("SELECT COALESCE(SUM(reserved),0) FROM reservations WHERE scope=? AND status='ACTIVE'",
                           (scope,)).fetchone()[0]
        return {"scope": scope, "spentCredits": round(spent, 4), "activeReservedCredits": round(active, 4),
                "limitCredits": self._limit(c, scope)}

    def state(self, scope):
        with closing(self._conn()) as c:
            return self._state(c, scope)

    def check(self, scope, reserved):
        """Read-only preview for prepare/replay. Takes no reservation."""
        st = self.state(scope)
        total = round(st["spentCredits"] + st["activeReservedCredits"] + reserved, 4)
        return dict(st, reservedCredits=reserved, cumulativeWithReservation=total,
                    status=PASS if total <= st["limitCredits"] else BLOCKED, reservationTaken=False)

    def set_limit(self, scope, limit_credits, reason):
        with closing(self._conn()) as c:
            c.execute("INSERT INTO scope_limits (scope, limit_credits, reason, set_at) VALUES (?,?,?,?)",
                      (scope, float(limit_credits), reason, _now()))
            return self._state(c, scope)

    def reserve(self, scope, reservation_id, reserved, run_id=None, stage=None):
        c = self._conn()
        try:
            c.execute("BEGIN IMMEDIATE")
            st = self._state(c, scope)
            total = round(st["spentCredits"] + st["activeReservedCredits"] + reserved, 4)
            ok = total <= st["limitCredits"]
            if ok:
                c.execute("INSERT INTO reservations VALUES (?,?,?,?,?,?,?,NULL)",
                          (reservation_id, scope, run_id, stage, reserved, "ACTIVE", _now()))
            c.execute("COMMIT")
        except BaseException:
            c.execute("ROLLBACK")
            raise
        finally:
            c.close()
        return dict(st, reservedCredits=reserved, cumulativeWithReservation=total,
                    status=PASS if ok else BLOCKED, reservationTaken=ok, reservationId=reservation_id if ok else None)

    def _close(self, reservation_id, status, event_id, credits, kind, note):
        c = self._conn()
        try:
            c.execute("BEGIN IMMEDIATE")
            row = c.execute("SELECT * FROM reservations WHERE reservation_id=?", (reservation_id,)).fetchone()
            if row is None:
                raise KeyError(reservation_id)
            if row["status"] == "ACTIVE":
                c.execute("UPDATE reservations SET status=?, closed_at=? WHERE reservation_id=?",
                          (status, _now(), reservation_id))
                credits = row["reserved"] if credits is None else credits
                c.execute("INSERT OR IGNORE INTO charges VALUES (?,?,?,?,?,?,?,?)",
                          (event_id, row["scope"], row["run_id"], row["stage"], credits, kind, note, _now()))
            c.execute("COMMIT")
        except BaseException:
            c.execute("ROLLBACK")
            raise
        finally:
            c.close()

    def settle(self, reservation_id, event_id, credits):
        self._close(reservation_id, "SETTLED", event_id, credits, "LIVE_USAGE", None)

    def fail_unknown(self, reservation_id, code):
        self._close(reservation_id, "FAILED_NO_USAGE", f"{reservation_id}:failed", None, "FAILED_NO_USAGE",
                    f"{code}: 사용량 미반환. 과금 여부를 모르므로 예약액 전액을 지출로 집계")

    def import_run(self, run_dir, scope=None):
        """Carry over charges of a run made before this ledger existed. Idempotent."""
        run_dir = Path(run_dir)
        result = read_json(run_dir / "result.json")
        scope = scope or default_scope(result["noticeKey"], result["profile"])
        added = []
        with closing(self._conn()) as c:
            for stage in ("stage1", "stage2"):
                m_path = run_dir / stage / "measurement.json"
                pre_path = run_dir / stage / "preflight.json"
                if m_path.exists() and read_json(m_path).get("source") == "LIVE":
                    resp = read_json(run_dir / stage / "response.json")
                    event_id = resp.get("id") or f"{result['runId']}:{stage}"
                    credits, kind = read_json(m_path)["calculatedCredits"], "IMPORTED_LIVE_USAGE"
                elif (run_dir / stage / "error.json").exists() and pre_path.exists():
                    event_id = f"{result['runId']}:{stage}:failed"
                    credits, kind = read_json(pre_path)["reservedCredits"], "IMPORTED_FAILED_NO_USAGE"
                else:
                    continue
                cur = c.execute("INSERT OR IGNORE INTO charges VALUES (?,?,?,?,?,?,?,?)",
                                (event_id, scope, result["runId"], stage, credits, kind, str(run_dir.name), _now()))
                added.append({"stage": stage, "eventId": event_id, "credits": credits,
                              "recorded": cur.rowcount == 1})
            return {"scope": scope, "run": run_dir.name, "entries": added, "state": self._state(c, scope)}
