"""parse_fn used by ParseService only when the operator switched OCR on (create_app). Same keyword contract as
``SubprocessParser.__call__``; with OCR off this module is not in the call path at all.

  PNG/JPEG (content signature = declared format)  -> header size check -> OCR child -> image document
  everything else                                  -> the parser child, unchanged
  PDF with unitsThatMayNeedOcr                     -> + OCR of those pages only (scan-suspected: full page;
                                                      text page with a large image: image regions only)
Text-layer blocks are never replaced and text PDFs are never re-OCR'd.
"""
import time
from pathlib import Path

from ...parse_api.formats import detect, normalize_declared
from .. import policy
from ..models import validate_document
from ..parsing.document import FAILED, UNSUPPORTED
from . import merge
from .imageinfo import image_size
from .runner import READY

IMAGES = ("PNG", "JPEG")
OCR_DOC_STATUSES = ("PARSED", "PARTIAL", "NO_TEXT")


class OcrParseStep:
    def __init__(self, parser, runner, max_pages=policy.OCR_MAX_PAGES):
        self.parser, self.runner, self.max_pages = parser, runner, max_pages

    def _engine(self):
        return self.runner.describe()

    def __call__(self, path, *, parse_result_id, document_id, content_version, document_domain, file_sha256,
                 declared_format, requested_outputs, checkpoint=None, clock=time.monotonic):
        checkpoint = checkpoint or (lambda stage, progress: None)
        kw = dict(parse_result_id=parse_result_id, document_id=document_id, content_version=content_version,
                  document_domain=document_domain, file_sha256=file_sha256, declared_format=declared_format,
                  requested_outputs=requested_outputs)
        detected = detect(path)
        if detected in IMAGES and normalize_declared(declared_format) == detected:
            return self._image(Path(path), detected, kw, checkpoint)
        doc = self.parser(path, checkpoint=checkpoint, clock=clock, **kw)
        if detected != "PDF" or doc["documentStatus"] not in OCR_DOC_STATUSES:
            return doc
        if not doc["extensions"]["parseApi"]["ocr"].get("unitsThatMayNeedOcr"):
            return merge.not_attempted(doc, self.runner.mode, "NO_UNITS_NEED_OCR")
        if not self.runner.ready():
            p = self.runner.probe()
            return merge.not_attempted(doc, self.runner.mode, "OCR_NOT_READY", {"probeReason": p.get("reason")})
        targets, skipped = merge.plan_pdf(doc, self.max_pages)
        result = None
        if targets:
            result = self.runner.run("PDF", path, [{k: t[k] for k in ("page", "mode", "textBoxes")} for t in targets],
                                     Path(path).parent, checkpoint)
        out = merge.merge_pdf(doc, targets, skipped, result, self.runner.mode, self._engine())
        validate_document(out)
        return out

    def _image(self, path, fmt, kw, checkpoint):
        checkpoint("VALIDATING", None)
        probe = self.runner.probe()
        meta = merge.image_meta(detected=fmt, libraries=probe.get("libraries") or {}, **kw)
        if not self.runner.ready():
            p = self.runner.probe()
            meta["parser_libraries"] = p.get("libraries") or {}
            doc = merge.image_not_read(meta, UNSUPPORTED, "OCR_NOT_READY",
                                       "OCR이 켜졌지만 사용할 수 없습니다(모델·환경 확인 필요). 다른 형식 처리에는 영향이 없습니다.",
                                       self.runner.mode)
            doc["extensions"]["parseApi"]["ocr"]["detail"] = {"probeReason": p.get("reason")}
            return doc
        size = image_size(path, fmt)
        if size is None:
            return merge.image_not_read(meta, FAILED, "IMAGE_HEADER_UNREADABLE", "이미지 크기를 읽지 못했습니다(손상 가능).",
                                        self.runner.mode, ocr_status=merge.NOT_ATTEMPTED)
        if size[0] * size[1] > self.runner.settings["maxImagePixels"]:
            doc = merge.image_not_read(meta, FAILED, "IMAGE_PIXEL_LIMIT_EXCEEDED",
                                       "이미지 픽셀 수가 로컬 상한을 넘어 디코딩하지 않았습니다.", self.runner.mode,
                                       ocr_status=merge.NOT_ATTEMPTED)
            doc["extensions"]["parseApi"]["ocr"]["detail"] = {"widthPx": size[0], "heightPx": size[1],
                                                              "maxImagePixels": self.runner.settings["maxImagePixels"]}
            return doc
        checkpoint("PARSING", {"step": "OCR", "pagesDone": 0, "pagesTotal": 1})
        result = self.runner.run("IMAGE", path, [{"page": 1, "mode": "FULL_IMAGE"}], path.parent, checkpoint)
        out = merge.image_document(meta, result, self.runner.mode, self._engine())
        validate_document(out)
        return out
