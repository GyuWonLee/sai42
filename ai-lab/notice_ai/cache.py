"""Response cache keyed by everything that shapes the request and its interpretation.

A file existing is not enough: the stored key material and the stored request must
both equal the current ones. Only completed, JSON-parsable responses are stored.
"""
import json
from datetime import datetime, timezone
from pathlib import Path

from . import ENDPOINT, PIPELINE_VERSION, SCHEMA_VERSION
from .util import read_json, sha256_json, write_json

HIT = "HIT"
MISS = "MISS"
MISMATCH = "MISMATCH"


def response_text(response):
    return "".join(c.get("text", "") for o in response.get("output", []) if o.get("type") == "message"
                   for c in o.get("content", []) if c.get("type") == "output_text")


def key_material(stage, request, profile, manifest, areas):
    return {
        "stage": stage,
        "endpoint": ENDPOINT,
        "model": request["model"],
        "profile": profile["name"],
        "promptVersion": profile["stage1PromptVersion" if stage == "stage1" else "stage2PromptVersion"],
        "schemaVersion": SCHEMA_VERSION,
        "segmentationVersion": profile["segmentation"],
        "areas": sorted(areas),
        "inputManifestSha256": manifest["sha256"],
        "parserVersions": sorted({d["parserVersion"] or "" for d in manifest["documents"]}),
        "options": {"maxOutputTokens": request["max_output_tokens"], "reasoning": request.get("reasoning"),
                    "format": request.get("text")},
        "requestSha256": sha256_json(request),
    }


class ResponseCache:
    def __init__(self, root):
        self.root = Path(root)

    def _path(self, key):
        return self.root / f"{key}.json"

    def lookup(self, material, request):
        key = sha256_json(material)
        path = self._path(key)
        if not path.exists():
            return MISS, key, None
        entry = read_json(path)
        if entry.get("keyMaterial") != material or entry.get("request") != request:
            return MISMATCH, key, None
        if entry.get("response", {}).get("status") != "completed":
            return MISMATCH, key, None
        return HIT, key, entry

    def store(self, material, request, response, measurement, origin):
        if response.get("status") != "completed":
            raise ValueError("incomplete responses are never cached")
        json.loads(response_text(response))  # unparsable output is not a reusable result
        key = sha256_json(material)
        path = self._path(key)
        if path.exists():
            if read_json(path).get("request") != request:
                raise ValueError(f"cache key collision at {path}")
            return key
        write_json(path, {"cacheKey": key, "keyMaterial": material, "request": request, "response": response,
                          "measurement": measurement, "origin": origin, "pipelineVersion": PIPELINE_VERSION,
                          "storedAt": datetime.now(timezone.utc).isoformat()})
        return key
