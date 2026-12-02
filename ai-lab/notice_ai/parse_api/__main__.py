"""Local server: python -m notice_ai.parse_api [--port 8766] [--data-dir DIR]

Binds 127.0.0.1 only (no option to change it). No OCR, no model call, no paid API.
"""
import argparse
from pathlib import Path

import uvicorn

from . import policy
from .app import DEFAULT_DATA_DIR, create_app

HOST = "127.0.0.1"


def main(argv=None):
    ap = argparse.ArgumentParser(prog="python -m notice_ai.parse_api")
    ap.add_argument("--port", type=int, default=policy.DEFAULT_PORT)
    ap.add_argument("--data-dir", default=str(DEFAULT_DATA_DIR))
    args = ap.parse_args(argv)
    uvicorn.run(create_app(Path(args.data_dir)), host=HOST, port=args.port, log_level="info", access_log=False)


if __name__ == "__main__":
    main()
