"""Parser child process (runs with the task-102 interpreter; no FastAPI, no network).

  python -m notice_ai.integration_api.parser_worker probe
  python -m notice_ai.integration_api.parser_worker parse --job JOB.json --out RESULT.json

Protocol (worker-protocol-1):
  * stdout carries JSON lines only: {"event": "progress", "stage", "progress"}, {"event": "done"},
    {"event": "error", "exception": <type name>} or, for probe, {"event": "probe", ...}.
  * The result is written to RESULT.json.tmp and renamed, so the parent never reads a half-written file.
  * stdin is DEVNULL. With --parent-pid the child exits as soon as that process ends (no orphans).
  * Exit 0 = result written; 2 = unexpected error (no result). The parent kills the child on cancel/timeout.
No file text, path or URL is printed.
"""
import argparse
import json
import os
import sys
import threading

WORKER_PROTOCOL = "worker-protocol-1"


def _emit(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=True) + "\n")
    sys.stdout.flush()


def _exit_when_parent_gone(parent_pid):
    """Exit when the API process is gone. Not via stdin: on Windows a thread blocked reading the stdin pipe made a
    later Docling conversion hang (observed: DOCX stuck until the 180 s kill), so stdin is DEVNULL and the parent is
    watched by process handle (Windows) or by re-parenting (POSIX)."""
    if not parent_pid:
        return
    if sys.platform == "win32":
        import ctypes
        k32 = ctypes.windll.kernel32
        handle = k32.OpenProcess(0x00100000, False, parent_pid)  # SYNCHRONIZE

        def watch():
            if handle:
                k32.WaitForSingleObject(handle, 0xFFFFFFFF)  # INFINITE
            os._exit(3)
    else:
        def watch():
            import time
            while os.getppid() == parent_pid:
                time.sleep(1.0)
            os._exit(3)
    threading.Thread(target=watch, daemon=True).start()


def main(argv=None):
    ap = argparse.ArgumentParser(prog="parser_worker")
    ap.add_argument("command", choices=["probe", "parse"])
    ap.add_argument("--job")
    ap.add_argument("--out")
    ap.add_argument("--parent-pid", type=int, default=None)
    args = ap.parse_args(argv)
    _exit_when_parent_gone(args.parent_pid)
    from . import parsing
    if args.command == "probe":
        _emit({"event": "probe", "protocol": WORKER_PROTOCOL, "python": sys.version.split()[0],
               "formats": parsing.probe(), "libraries": parsing.library_versions()})
        return 0
    with open(args.job, encoding="utf-8") as f:
        job = json.load(f)

    def checkpoint(stage, progress=None):
        _emit({"event": "progress", "stage": stage, "progress": progress})

    try:
        doc = parsing.parse_document(job["path"], checkpoint=checkpoint, **job["arguments"])
    except Exception as ex:
        _emit({"event": "error", "exception": type(ex).__name__})
        return 2
    tmp = args.out + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(doc, f, ensure_ascii=False, separators=(",", ":"))
    os.replace(tmp, args.out)
    _emit({"event": "done"})
    return 0


if __name__ == "__main__":
    sys.exit(main())
