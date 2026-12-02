"""Shared CPU-model lock of the 2026-11-02 parallel tasks (00_공통기준.md, 병렬 자원 규칙).

Created atomically (O_CREAT|O_EXCL) with task name, PID and start time; removed in `finally` by its owner
only. A lock held by someone else is never removed on age alone.
"""
import json
import os
from datetime import datetime, timezone
from pathlib import Path

AI_LAB = Path(__file__).resolve().parents[2]
DEFAULT_LOCK = AI_LAB / "parallel-resource-20261102.lock"
TASK_NAME = "101-evidence-rerank"


class ResourceBusy(Exception):
    def __init__(self, holder):
        super().__init__("resource lock held")
        self.holder = holder


class ResourceLock:
    def __init__(self, path=DEFAULT_LOCK, task=TASK_NAME, purpose="CPU_RERANKER"):
        self.path, self.task, self.purpose = Path(path), task, purpose
        self.token = None

    def holder(self):
        try:
            return json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return None

    def __enter__(self):
        self.token = {"task": self.task, "pid": os.getpid(), "purpose": self.purpose,
                      "startedAt": datetime.now(timezone.utc).isoformat()}
        try:
            fd = os.open(self.path, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        except FileExistsError:
            raise ResourceBusy(self.holder())
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(self.token, f, ensure_ascii=False)
        return self

    def __exit__(self, *exc):
        # Remove only our own lock: the file must still hold exactly what we wrote.
        if self.holder() == self.token:
            self.path.unlink()
        self.token = None
        return False
