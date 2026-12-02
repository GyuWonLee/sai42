"""Local server: python -m notice_ai.integration_api [--port 8768] [--data-dir DIR] [--parser-python EXE]
                                                    [--model-dir DIR] [--require-model] [--preload]

Binds 127.0.0.1 only (no option to change it). Run with the task-101 interpreter; parsing runs in a child started
with --parser-python (default: the task-102 environment). When --port is not given and 8768 is taken, a free
port is chosen and printed. No GMS, OCR or Docling PDF call.
"""
import argparse
import logging
import socket
from pathlib import Path

import uvicorn

from . import DEFAULT_PORT, policy
from .app import create_app

HOST = "127.0.0.1"


def _free(port):
    with socket.socket() as s:
        try:
            s.bind((HOST, port))
            return True
        except OSError:
            return False


def main(argv=None):
    ap = argparse.ArgumentParser(prog="python -m notice_ai.integration_api")
    ap.add_argument("--port", type=int, default=None)
    ap.add_argument("--data-dir", default=str(policy.DEFAULT_DATA_DIR))
    ap.add_argument("--parser-python", default=None, help=f"default: ${policy.PARSER_PYTHON_ENV} or task-102 venv")
    ap.add_argument("--model-dir", default=None, help="cross-encoder files (default ai-lab/models/reranker)")
    ap.add_argument("--require-model", action="store_true", help="/health/ready 503 while the cross-encoder is unavailable")
    ap.add_argument("--preload", action="store_true", help="load the cross-encoder at start (shared CPU lock)")
    args = ap.parse_args(argv)
    port = args.port
    if port is None:
        port = DEFAULT_PORT
        if not _free(port):
            with socket.socket() as s:
                s.bind((HOST, 0))
                port = s.getsockname()[1]
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(message)s")
    print(f"PORT {port}", flush=True)
    app = create_app(Path(args.data_dir), parser_python=args.parser_python, model_dir=args.model_dir,
                     require_model=args.require_model, preload_model=args.preload)
    uvicorn.run(app, host=HOST, port=port, log_level="info", access_log=False)


if __name__ == "__main__":
    main()
