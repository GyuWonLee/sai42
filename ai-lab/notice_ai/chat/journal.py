"""SQLite development execution journal. Not a replacement for BE authentication.

Reservation survives crashes. Unknown calls retain their entire reservation and
are never retried automatically. Units are conservative token bounds, not money.
"""
import hashlib
import json
import sqlite3
from contextlib import contextmanager
from datetime import datetime, timezone


class Journal:
    def __init__(self, path):
        self.path = path
        with self.connect() as c:
            c.executescript('''
              CREATE TABLE IF NOT EXISTS calls(
                conversation TEXT NOT NULL, client TEXT NOT NULL, user TEXT NOT NULL,
                company TEXT NOT NULL, day TEXT NOT NULL, hash TEXT NOT NULL,
                state TEXT NOT NULL, reserved INTEGER NOT NULL, used INTEGER,
                result TEXT, PRIMARY KEY(conversation,client));
            ''')

    @contextmanager
    def connect(self):
        connection = sqlite3.connect(self.path, timeout=10)
        try:
            with connection:
                yield connection
        finally:
            connection.close()

    def reserve(self, conversation, client, user, company, content,
                units=25000, user_limit=100000, company_limit=500000):
        if not 1 <= units <= 25000:
            raise ValueError("reservation limit")
        digest = hashlib.sha256(content.encode()).hexdigest()
        day = datetime.now(timezone.utc).date().isoformat()
        with self.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            row = c.execute("SELECT user,company,hash,state,result FROM calls WHERE conversation=? AND client=?",
                            (conversation,client)).fetchone()
            if row:
                if row[:3] != (user,company,digest):
                    raise ValueError("IDEMPOTENCY_CONFLICT")
                return {"created":False,"state":row[3],"result":json.loads(row[4]) if row[4] else None}
            for column, value, limit in (("user",user,user_limit),("company",company,company_limit)):
                total = c.execute(f"SELECT COALESCE(SUM(COALESCE(used,reserved)),0) FROM calls WHERE {column}=? AND day=?",
                                  (value,day)).fetchone()[0]
                if total+units > limit:
                    raise ValueError("BUDGET_HOLD")
            if c.execute("SELECT 1 FROM calls WHERE conversation=? AND state='RESERVED'",(conversation,)).fetchone():
                raise ValueError("CONVERSATION_BUSY")
            c.execute("INSERT INTO calls VALUES(?,?,?,?,?,?,'RESERVED',?,NULL,NULL)",
                      (conversation,client,user,company,day,digest,units))
        return {"created":True,"state":"RESERVED","result":None}

    def finish(self, conversation, client, state, result=None, used=None):
        if state not in {"COMPLETED","FAILED","CANCELLED","UNKNOWN"}:
            raise ValueError("state")
        with self.connect() as c:
            c.execute("BEGIN IMMEDIATE")
            row = c.execute("SELECT reserved FROM calls WHERE conversation=? AND client=? AND state='RESERVED'",
                            (conversation,client)).fetchone()
            if not row:
                raise ValueError("INVALID_TRANSITION")
            if used is not None and not 0 <= used <= row[0]:
                raise ValueError("USAGE_BOUND_EXCEEDED")
            c.execute("UPDATE calls SET state=?, result=?,used=? WHERE conversation=? AND client=?",
                      (state,json.dumps(result) if result is not None else None,used,conversation,client))

    def recover(self):
        with self.connect() as c:
            # Exclusive startup operation; never run while another worker owns calls.
            c.execute("UPDATE calls SET state='UNKNOWN' WHERE state='RESERVED'")
