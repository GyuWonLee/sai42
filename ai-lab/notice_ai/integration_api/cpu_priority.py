"""Interactive chat searches go before background warm-up on the shared CPU embedding model.

Searches mark themselves as interactive; the warm-up waits between its small batches while any is running, so a
live question waits for at most the batch already in progress.
"""
import contextlib
import threading
import time

_lock = threading.Lock()
_live = 0


@contextlib.contextmanager
def interactive():
    global _live
    with _lock:
        _live += 1
    try:
        yield
    finally:
        with _lock:
            _live -= 1


def busy():
    return _live > 0


def yield_to_interactive(max_wait=30.0, step=0.05):
    """Block a background task while interactive searches run (bounded, so the warm-up never stalls forever)."""
    deadline = time.monotonic() + max_wait
    while _live > 0 and time.monotonic() < deadline:
        time.sleep(step)
