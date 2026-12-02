"""Local server: python -m notice_ai.evidence_api [--port 8767] [--require-model] [--preload]. Binds 127.0.0.1 only."""
import argparse

import uvicorn

from . import DEFAULT_PORT
from .app import create_app


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=DEFAULT_PORT)
    p.add_argument("--threads", type=int, default=8)
    p.add_argument("--model-dir", default=None)
    p.add_argument("--require-model", action="store_true", help="ready fails while the cross-encoder is unavailable")
    p.add_argument("--preload", action="store_true", help="load the cross-encoder at start (takes the shared lock)")
    a = p.parse_args()
    app = create_app(model_dir=a.model_dir, threads=a.threads, require_model=a.require_model)
    if a.preload:
        print(f"model loaded in {app.state.engine.preload()} ms")
    uvicorn.run(app, host="127.0.0.1", port=a.port, log_level="warning")


if __name__ == "__main__":
    main()
