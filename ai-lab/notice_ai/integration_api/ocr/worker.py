"""OCR child process (task-108 environment: RapidOCR 3.10.0, ONNX Runtime 1.31.1, PyMuPDF, Pillow, NumPy).

  python -m notice_ai.integration_api.ocr.worker probe --job PROBE.json
  python -m notice_ai.integration_api.ocr.worker run --job JOB.json --out-dir DIR

Protocol (ocr-worker-protocol-1):
  * the protocol stream is a private copy of the original stdout; fd 1 (and the Windows standard output handle)
    is pointed at stderr before any library is imported, so library prints/logs never mix into it.
  * events: {"event": "probe", ...} | {"event": "progress", "pagesDone", "pagesTotal"} | {"event": "done"} |
    {"event": "error", "code", "exception"}. No OCR text, path or URL is printed.
  * every target page is written to DIR/page-NNNN.json (tmp + rename) as soon as it is finished, so a parent that
    kills the child at the hard timeout still has the finished pages.
  * the network is refused inside the child (socket connect / getaddrinfo / RapidOCR DownloadFile): a missing model
    or dictionary can never turn into a download. Models are given by path and SHA256-checked before loading.
  * exit 0 = done; 4 = models unusable; 2 = unexpected error. --parent-pid: exit when the API process is gone.
Module import is stdlib-only (geometry is tested without the OCR libraries).
"""
import argparse
import hashlib
import json
import os
import sys
import time
from pathlib import Path

from ..parser_worker import _exit_when_parent_gone
from . import OCR_PROTOCOL


class ModelProblem(Exception):
    def __init__(self, code, role):
        super().__init__(code)
        self.code, self.role = code, role


# ---- geometry (pure) -------------------------------------------------------------------------------------------
def apply_matrix(point, m):
    """point (x, y) times a PyMuPDF-style matrix (a, b, c, d, e, f)."""
    x, y = point
    a, b, c, d, e, f = m
    return x * a + y * c + e, x * b + y * d + f


def px_to_pt(bbox_px, zoom, clip_origin=(0.0, 0.0), derotation=(1, 0, 0, 1, 0, 0)):
    """Rendered-pixel bbox -> unrotated PDF points, origin top-left (the PDF_BLOCK coordinate system).

    The render shows the page as displayed (rotation applied); a clip is given in that displayed space. Pixel /
    zoom + clip origin is the displayed-page point; the page's derotation matrix maps it to the unrotated page."""
    x0, y0, x1, y1 = bbox_px
    pts = [apply_matrix((clip_origin[0] + x / zoom, clip_origin[1] + y / zoom), derotation)
           for x, y in ((x0, y0), (x1, y0), (x0, y1), (x1, y1))]
    xs, ys = [p[0] for p in pts], [p[1] for p in pts]
    return [round(min(xs), 2), round(min(ys), 2), round(max(xs), 2), round(max(ys), 2)]


def quad_bbox(quad):
    xs, ys = [float(p[0]) for p in quad], [float(p[1]) for p in quad]
    return [min(xs), min(ys), max(xs), max(ys)]


def fit_zoom(width_pt, height_pt, zoom, max_pixels):
    """Largest zoom <= the requested one whose render stays within max_pixels."""
    px = width_pt * zoom * height_pt * zoom
    if px <= max_pixels:
        return zoom, False
    return zoom * (max_pixels / px) ** 0.5 * 0.999, True


def center_inside(bbox, boxes):
    cx, cy = (bbox[0] + bbox[2]) / 2, (bbox[1] + bbox[3]) / 2
    return any(b[0] <= cx <= b[2] and b[1] <= cy <= b[3] for b in boxes)


# ---- child plumbing --------------------------------------------------------------------------------------------
def protocol_stream():
    """Private copy of stdout for protocol lines; fd 1 / STD_OUTPUT_HANDLE now go to stderr."""
    fd = os.dup(1)
    os.dup2(2, 1)
    if sys.platform == "win32":
        import ctypes
        import msvcrt
        ctypes.windll.kernel32.SetStdHandle(-11, msvcrt.get_osfhandle(2))  # STD_OUTPUT_HANDLE
    sys.stdout = sys.stderr
    return os.fdopen(fd, "w", encoding="ascii", buffering=1)


def refuse_network():
    import socket

    def refuse(*_a, **_k):
        raise OSError("network disabled in the OCR child")

    socket.socket.connect = refuse
    socket.socket.connect_ex = refuse
    socket.create_connection = refuse
    socket.getaddrinfo = refuse


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def check_models(models):
    """{role: [file name, sha256]} under models['dir'] -> {role: path}. Raises ModelProblem."""
    out = {}
    for role, (name, want) in models["files"].items():
        path = Path(models["dir"]) / name
        if not path.is_file():
            raise ModelProblem("OCR_MODEL_MISSING", role)
        if sha256_file(path) != want:
            raise ModelProblem("OCR_MODEL_HASH_MISMATCH", role)
        out[role] = path
    return out


def library_versions():
    from importlib.metadata import PackageNotFoundError, version
    out = {}
    for name in ("rapidocr", "onnxruntime", "pymupdf", "pillow", "numpy", "opencv-python-headless"):
        try:
            out[name] = version(name)
        except PackageNotFoundError:
            out[name] = None
    return out


# ---- engine ----------------------------------------------------------------------------------------------------
class RapidEngine:
    """RapidOCR with the two local models, use_cls false, fixed thread counts. Callable on an RGB raster:
    {"width", "height", "samples": bytes} -> [(text, score, quad_px)]."""

    def __init__(self, paths, settings):
        os.environ.setdefault("CV_IO_MAX_IMAGE_PIXELS", str(settings["maxImagePixels"]))
        from rapidocr import EngineType, ModelType, OCRVersion, RapidOCR
        from rapidocr.utils import download_file

        def no_download(*_a, **_k):
            raise OSError("model download disabled in the OCR child")

        download_file.DownloadFile.run = staticmethod(no_download)
        import cv2
        cv2.setNumThreads(1)
        self.params = {
            "Global.log_level": "warning", "Global.use_cls": bool(settings["useCls"]),
            "Global.model_root_dir": str(Path(paths["det"]).parent),
            "Det.engine_type": EngineType.ONNXRUNTIME, "Det.ocr_version": OCRVersion.PPOCRV5,
            "Det.model_type": ModelType.MOBILE, "Det.lang_type": "ch", "Det.model_path": str(paths["det"]),
            "Rec.engine_type": EngineType.ONNXRUNTIME, "Rec.ocr_version": OCRVersion.PPOCRV5,
            "Rec.model_type": ModelType.MOBILE, "Rec.lang_type": "korean", "Rec.model_path": str(paths["rec"]),
            "EngineConfig.onnxruntime.intra_op_num_threads": int(settings["threads"]),
            "EngineConfig.onnxruntime.inter_op_num_threads": 1,
        }
        self.use_cls = bool(settings["useCls"])
        self._e = RapidOCR(params=self.params)

    def __call__(self, raster):
        import numpy as np
        img = np.frombuffer(raster["samples"], dtype=np.uint8).reshape(raster["height"], raster["width"], 3)
        res = self._e(img, use_cls=self.use_cls)
        if res is None or getattr(res, "boxes", None) is None or getattr(res, "txts", None) is None:
            return []
        return [(str(t), float(s), [[float(x), float(y)] for x, y in q]) for q, t, s in zip(res.boxes, res.txts, res.scores)]

    def load(self):
        """Load det and rec now (RapidOCR loads lazily); the direction classifier is never loaded here."""
        self._e._load_det_model()
        self._e._load_rec_model()

    def state(self):
        """What was actually loaded (checked after the work, not assumed from the settings)."""
        return {"detLoaded": self._e.text_det is not None, "recLoaded": self._e.text_rec is not None,
                "clsLoaded": self._e.text_cls is not None, "useCls": self._e.use_cls}

    def describe(self):
        return {k: (v.value if hasattr(v, "value") else (Path(v).name if k.endswith(("model_path", "root_dir")) else v))
                for k, v in self.params.items()}


def rapid_factory(paths, settings):
    return RapidEngine(paths, settings)


def _load_factory(spec):
    if not spec:
        return rapid_factory
    import importlib
    mod, attr = spec.split(":")
    return getattr(importlib.import_module(mod), attr)


# ---- work ------------------------------------------------------------------------------------------------------
def _raster_from_pixmap(pix):
    return {"width": pix.width, "height": pix.height, "samples": bytes(pix.samples)}


def _lines(engine, raster):
    out = []
    for text, score, quad in engine(raster):
        if text.strip():
            out.append((text.strip(), score, quad))  # outer whitespace only; the text itself is never edited
    return out


def ocr_pdf_page(doc, target, engine, settings):
    import pymupdf
    page = doc[target["page"] - 1]
    rot_m, derot = page.rotation_matrix, page.derotation_matrix
    derot_t = (derot.a, derot.b, derot.c, derot.d, derot.e, derot.f)
    if target["mode"] == "FULL_PAGE":
        clips = [None]
    else:  # IMAGE_REGIONS: image bboxes are unrotated page coordinates; clip in displayed space
        area = abs(page.rect)
        clips = []
        for info in page.get_image_info():
            r = (pymupdf.Rect(info["bbox"]) * rot_m) & page.rect
            if not r.is_empty and area and abs(r) / area >= settings["minRegionRatio"]:
                clips.append(r)
    regions, lines, dropped = [], [], []
    for ri, clip in enumerate(clips, 1):
        box = clip or page.rect
        zoom, scaled = fit_zoom(box.width, box.height, settings["dpi"] / 72.0, settings["maxRenderPixels"])
        pix = page.get_pixmap(matrix=pymupdf.Matrix(zoom, zoom), clip=clip, colorspace=pymupdf.csRGB, alpha=False)
        origin = (clip.x0, clip.y0) if clip is not None else (0.0, 0.0)
        regions.append({"region": ri, "clipDisplayedPt": [round(v, 2) for v in (clip or page.rect)],
                        "zoom": round(zoom, 6), "renderPx": [pix.width, pix.height], "scaledDown": scaled})
        for text, score, quad in _lines(engine, _raster_from_pixmap(pix)):
            bpx = quad_bbox(quad)
            line = {"region": ri, "text": text, "engineScore": round(score, 4),
                    "bboxPx": [round(v, 2) for v in bpx], "bbox": px_to_pt(bpx, zoom, origin, derot_t)}
            if target["mode"] == "IMAGE_REGIONS" and center_inside(line["bbox"], target.get("textBoxes", [])):
                dropped.append(dict(line, reason="CENTER_INSIDE_TEXT_LAYER_BLOCK"))
                continue
            lines.append(line)
    return {"rotation": page.rotation, "pageSizePt": [round(page.rect.width, 2), round(page.rect.height, 2)],
            "regions": regions, "lines": lines, "droppedOverlap": dropped}


def decode_image(path, max_pixels):
    """(raster, exif orientation, decoder). Pillow as in task 108; PyMuPDF only where Pillow is absent (the
    model-free CI interpreter). Both refuse an image above max_pixels before converting it."""
    try:
        from PIL import Image
    except ImportError:
        import pymupdf
        pix = pymupdf.Pixmap(str(path))
        if pix.width * pix.height > max_pixels:
            raise ValueError("IMAGE_PIXEL_LIMIT_EXCEEDED")
        if pix.alpha:
            pix = pymupdf.Pixmap(pix, 0)
        if pix.colorspace is None or pix.colorspace.n != 3:
            pix = pymupdf.Pixmap(pymupdf.csRGB, pix)
        return _raster_from_pixmap(pix), None, "pymupdf"
    Image.MAX_IMAGE_PIXELS = max_pixels  # Pillow's own bomb guard, same limit as the header check
    with Image.open(path) as im:
        w, h = im.size
        if w * h > max_pixels:
            raise ValueError("IMAGE_PIXEL_LIMIT_EXCEEDED")
        orientation = im.getexif().get(0x0112)
        rgb = im.convert("RGB")
        return {"width": w, "height": h, "samples": rgb.tobytes()}, orientation, "pillow"


def ocr_image(path, engine, settings):
    raster, orientation, decoder = decode_image(path, settings["maxImagePixels"])
    w, h = raster["width"], raster["height"]
    lines = [{"region": 1, "text": t, "engineScore": round(s, 4), "bboxPx": [round(v, 2) for v in quad_bbox(q)],
              "bbox": [round(v, 2) for v in quad_bbox(q)]} for t, s, q in _lines(engine, raster)]
    return {"rotation": 0, "image": {"widthPx": w, "heightPx": h, "exifOrientation": orientation, "decoder": decoder},
            "regions": [{"region": 1, "renderPx": [w, h], "zoom": 1.0, "scaledDown": False}],
            "lines": lines, "droppedOverlap": []}


def _write(out_dir, page, body):
    path = Path(out_dir) / f"page-{page:04d}.json"
    tmp = path.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(body, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    os.replace(tmp, path)


def run_targets(job, engine, out_dir, emit=lambda ev: None, clock=time.monotonic):
    """OCR every target in order; one page file per target. Pages after the soft budget are written as
    NOT_PROCESSED; a page that raises is FAILED and the next page still runs."""
    s = job["settings"]
    started, total = clock(), len(job["targets"])
    doc = None
    if job["kind"] == "PDF":
        import pymupdf
        doc = pymupdf.open(job["path"])
    try:
        for i, t in enumerate(job["targets"]):
            base = {"page": t["page"], "mode": t["mode"]}
            if clock() - started > s["timeBudgetSeconds"]:
                _write(out_dir, t["page"], dict(base, outcome="NOT_PROCESSED", reason="OCR_TIME_BUDGET_EXCEEDED"))
                continue
            t0 = clock()
            try:
                body = ocr_pdf_page(doc, t, engine, s) if doc is not None else ocr_image(job["path"], engine, s)
                body = dict(base, outcome="DONE", **body)
            except Exception as ex:  # one page: recorded, the others continue
                reason = str(ex) if str(ex) == "IMAGE_PIXEL_LIMIT_EXCEEDED" else "OCR_PAGE_FAILED"
                body = dict(base, outcome="FAILED", reason=reason, exception=type(ex).__name__)
            body["seconds"] = round(clock() - t0, 3)
            _write(out_dir, t["page"], body)
            emit({"event": "progress", "pagesDone": i + 1, "pagesTotal": total})
    finally:
        if doc is not None:
            doc.close()


def main(argv=None):
    ap = argparse.ArgumentParser(prog="ocr_worker")
    ap.add_argument("command", choices=["probe", "run"])
    ap.add_argument("--job", required=True)
    ap.add_argument("--out-dir")
    ap.add_argument("--parent-pid", type=int, default=None)
    ap.add_argument("--engine-factory", default=None, help="tests only: module:callable(paths, settings)")
    args = ap.parse_args(argv)
    out = protocol_stream()

    def emit(obj):
        out.write(json.dumps(obj, ensure_ascii=True) + "\n")
        out.flush()

    _exit_when_parent_gone(args.parent_pid)
    refuse_network()
    with open(args.job, encoding="utf-8") as f:
        job = json.load(f)
    try:
        paths = check_models(job["models"])
    except ModelProblem as p:
        emit({"event": "error", "code": p.code, "role": p.role})
        return 4
    try:
        engine = _load_factory(args.engine_factory)(paths, job["settings"])
        if args.command == "probe":
            if hasattr(engine, "load"):
                engine.load()
            engine({"width": 256, "height": 64, "samples": b"\xff" * (256 * 64 * 3)})  # one call on a blank raster
            state = engine.state() if hasattr(engine, "state") else {}
            emit({"event": "probe", "protocol": OCR_PROTOCOL, "python": sys.version.split()[0],
                  "libraries": library_versions(), "engine": state,
                  "config": engine.describe() if hasattr(engine, "describe") else {}})
            return 0
        run_targets(job, engine, args.out_dir, emit)
        state = engine.state() if hasattr(engine, "state") else {}
        emit({"event": "done", "engine": state})
        return 0
    except Exception as ex:
        emit({"event": "error", "code": "OCR_WORKER_ERROR", "exception": type(ex).__name__})
        return 2


if __name__ == "__main__":
    sys.exit(main())
