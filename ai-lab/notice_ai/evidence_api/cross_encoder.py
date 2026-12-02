"""Local bge-reranker-v2-m3 cross-encoder on CPU, loaded only from the existing ai-lab/models/reranker files.

Input as in the 10/13-10/14 experiments and the official normal-reranker example: tokenizer(query, passage),
AutoModelForSequenceClassification, one raw logit per pair, no sigmoid. Differences recorded in `info()`:
truncation is "only_second" so the query is never cut (the experiments used truncation=True), and texts are
NFC + whitespace-collapsed first. No download: local_files_only. Nothing is loaded at import time.
"""
import importlib.util
import json
import time
from pathlib import Path

from .bm25 import normalize

AI_LAB = Path(__file__).resolve().parents[2]
DEFAULT_MODEL_DIR = AI_LAB / "models" / "reranker"
MODEL_ID = "BAAI/bge-reranker-v2-m3"
PINNED_REVISION = "953dc6f6f85a1b2dbfca4c34a2796e7dde08d41e"  # scripts/download_models.py
REQUIRED_FILES = ("config.json", "model.safetensors", "tokenizer.json", "tokenizer_config.json",
                  "special_tokens_map.json", "sentencepiece.bpe.model")
MAX_LENGTH = 512
BATCH_SIZE = 4

UNAVAILABLE, NOT_LOADED, LOADED = "UNAVAILABLE", "AVAILABLE_NOT_LOADED", "LOADED"


class ScoringTimeout(Exception):
    pass


def _revision(model_dir):
    meta = Path(model_dir) / ".cache/huggingface/download/config.json.metadata"
    try:
        return meta.read_text(encoding="utf-8").splitlines()[0].strip()
    except (OSError, IndexError):
        return None


def _safetensors_etag(model_dir):
    meta = Path(model_dir) / ".cache/huggingface/download/model.safetensors.metadata"
    try:
        return meta.read_text(encoding="utf-8").splitlines()[1].strip()
    except (OSError, IndexError):
        return None


class CrossEncoder:
    def __init__(self, model_dir=DEFAULT_MODEL_DIR, threads=8):
        self.model_dir, self.threads = Path(model_dir), threads
        self.tok = self.model = self.torch = None
        self.load_ms = None
        self.versions = {}

    def check(self):
        """Readiness without loading: files, config, pinned revision, importable runtime."""
        reasons = []
        if not self.model_dir.is_dir():
            return {"state": UNAVAILABLE, "reasons": ["MODEL_DIR_NOT_FOUND"]}
        missing = [f for f in REQUIRED_FILES if not (self.model_dir / f).is_file()]
        if missing:
            reasons.append("MODEL_FILES_MISSING:" + ",".join(missing))
        try:
            cfg = json.loads((self.model_dir / "config.json").read_text(encoding="utf-8"))
            if cfg.get("architectures") != ["XLMRobertaForSequenceClassification"] or len(cfg.get("id2label", {})) != 1:
                reasons.append("MODEL_CONFIG_UNEXPECTED")
        except (OSError, ValueError):
            reasons.append("MODEL_CONFIG_UNREADABLE")
        if _revision(self.model_dir) != PINNED_REVISION:
            reasons.append("MODEL_REVISION_UNVERIFIED")
        for mod in ("torch", "transformers"):
            if importlib.util.find_spec(mod) is None:
                reasons.append(f"RUNTIME_MISSING:{mod}")
        if reasons:
            return {"state": UNAVAILABLE, "reasons": reasons}
        return {"state": LOADED if self.model is not None else NOT_LOADED, "reasons": []}

    def load(self):
        if self.model is not None:
            return 0.0
        started = time.perf_counter()
        import torch
        import transformers
        from transformers import AutoModelForSequenceClassification, AutoTokenizer
        torch.set_num_threads(self.threads)
        tok = AutoTokenizer.from_pretrained(self.model_dir, local_files_only=True)
        model = AutoModelForSequenceClassification.from_pretrained(self.model_dir, local_files_only=True,
                                                                   dtype=torch.float32)
        model.eval()
        self.torch, self.tok, self.model = torch, tok, model
        self.versions = {"torch": torch.__version__, "transformers": transformers.__version__,
                         "tokenizerClass": type(tok).__name__}
        self.load_ms = round((time.perf_counter() - started) * 1000, 1)
        return self.load_ms

    def info(self):
        return {"modelId": MODEL_ID, "revision": _revision(self.model_dir), "pinnedRevision": PINNED_REVISION,
                "safetensorsEtag": _safetensors_etag(self.model_dir), "localPath": "ai-lab/models/reranker",
                "tokenizer": "tokenizer.json from the same directory", "dtype": "float32", "device": "cpu",
                "cpuThreads": self.threads, "maxLength": MAX_LENGTH, "truncation": "only_second (candidate tail)",
                "batchSize": BATCH_SIZE, "preprocessing": "NFC, whitespace collapsed", "output": "raw logit, no sigmoid",
                **self.versions}

    def query_tokens(self, query):
        return len(self.tok(normalize(query))["input_ids"])

    def pair_tokens(self, query, text):
        return len(self.tok(normalize(query), normalize(text), truncation=False)["input_ids"])

    def score(self, query, texts, deadline):
        """Raw logits in input order. Raises ScoringTimeout between batches once the deadline has passed."""
        q = normalize(query)
        out = []
        for i in range(0, len(texts), BATCH_SIZE):
            if time.perf_counter() > deadline:
                raise ScoringTimeout()
            chunk = [normalize(t) for t in texts[i:i + BATCH_SIZE]]
            enc = self.tok([q] * len(chunk), chunk, padding=True, truncation="only_second", max_length=MAX_LENGTH,
                           return_tensors="pt")
            with self.torch.inference_mode():
                logits = self.model(**enc).logits.view(-1).float()
            out += [round(float(x), 6) for x in logits]
        if time.perf_counter() > deadline:
            raise ScoringTimeout()
        return out
