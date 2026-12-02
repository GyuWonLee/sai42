"""Stand-in OCR engines for the model-free OCR tests (task 117). Loaded inside the real OCR child process through
the test-only ``engine_factory`` argument of OcrRunner; the behaviour comes from settings["testBehavior"].

Every text here is synthetic. Nothing measures OCR quality.
"""
import os
import time

TEXT_LINES = ("입찰 보증금 W1,000,000원", "제출 기한 2026.11.30 까지", "실적 인정 대상 아님", "인증번호 제2026-0417호")


def _quad(x0, y0, x1, y1):
    return [[x0, y0], [x1, y0], [x1, y1], [x0, y1]]


def ink_bbox(raster, threshold=100):
    """Bounding box of dark pixels (R, G and B below threshold) of an RGB raster; None when there is none."""
    w, h, s = raster["width"], raster["height"], raster["samples"]
    xs, ys = [], []
    for y in range(h):
        row = s[y * w * 3:(y + 1) * w * 3]
        for x in range(w):
            if row[3 * x] < threshold and row[3 * x + 1] < threshold and row[3 * x + 2] < threshold:
                xs.append(x)
                ys.append(y)
    if not xs:
        return None
    return [min(xs), min(ys), max(xs) + 1, max(ys) + 1]


class FakeEngine:
    def __init__(self, paths, settings):
        self.settings, self.calls = settings, 0
        self.behavior = settings.get("testBehavior", "text")

    def __call__(self, raster):
        b, w, h = self.behavior, raster["width"], raster["height"]
        if (w, h) == (256, 64):  # the probe's blank raster: answer at once whatever the behaviour
            return []
        self.calls += 1
        if b == "sleep":
            time.sleep(120)
        if b == "slow":
            time.sleep(float(self.settings.get("testSleep", 1.0)))
        if b == "crash-2" and self.calls == 2:
            raise RuntimeError("synthetic page failure")
        if b == "empty":
            return []
        if b == "symbols":
            return [("@ #", 0.99, _quad(0.1 * w, 0.1 * h, 0.3 * w, 0.2 * h))]
        if b == "ink":
            box = ink_bbox(raster)
            return [] if box is None else [("INK", 0.9, _quad(*box))]
        if b == "noisy":
            print("library chatter on stdout")
            os.write(1, b'{"event": "done", "engine": {"forged": true}}\n')
        n = len(TEXT_LINES)
        return [(t, 0.95, _quad(0.05 * w, (i + 0.1) * h / n, 0.9 * w, (i + 0.8) * h / n)) for i, t in enumerate(TEXT_LINES)]

    def state(self):
        return {"detLoaded": True, "recLoaded": True, "clsLoaded": False, "useCls": self.settings["useCls"]}

    def describe(self):
        return {"fake": self.behavior}


def factory(paths, settings):
    return FakeEngine(paths, settings)


class ClsLoaded(FakeEngine):
    def state(self):
        return dict(super().state(), clsLoaded=True)


def cls_factory(paths, settings):
    return ClsLoaded(paths, settings)
