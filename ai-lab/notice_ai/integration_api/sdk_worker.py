"""Isolated SDK child. Invoked by absolute ASCII script path, never imported by the API.

Only stdlib/olefile until input validation succeeds. No SDK or license in source packages.
stdout is a stage protocol with no paths, document text or license diagnostics.
"""
import argparse
import json
import os
from pathlib import Path
import sys


def emit(stage, **data):
    print(json.dumps(dict(stage=stage, **data)), flush=True)


def validate_hwp(path):
    import olefile
    try:
        with olefile.OleFileIO(path) as ole:
            if not ole.exists("FileHeader"):
                return "NOT_HWP5"
            header = ole.openstream("FileHeader").read(256)
            if len(header) < 40 or header[:17] != b"HWP Document File" or header[35] != 5:
                return "NOT_HWP5"
            flags = int.from_bytes(header[36:40], "little")
            if flags & 2:
                return "HWP_ENCRYPTED_UNSUPPORTED"
            if flags & 4:
                return "HWP_DISTRIBUTION_UNSUPPORTED"
            if not ole.exists("BodyText") or not ole.exists("DocInfo"):
                return "HWP_DAMAGED_CONTAINER"
            emit("validated", version=".".join(map(str, header[32:36][::-1])))
    except Exception:
        return "HWP_DAMAGED_CONTAINER"
    return None


def main():
    ap = argparse.ArgumentParser()
    for name in ("bin", "license", "input", "output"):
        ap.add_argument("--" + name, required=True)
    ap.add_argument('--preview-output')
    a = ap.parse_args()
    reason = validate_hwp(a.input)
    if reason:
        emit("rejected", code=reason)
        return 30
    bindir = Path(a.bin).resolve()
    os.environ["SDK_BIN"] = str(bindir)
    os.environ["PATH"] = str(bindir) + os.pathsep + os.environ.get("PATH", "")
    os.chdir(bindir)
    dll_handle = os.add_dll_directory(str(bindir))  # retain until process exit
    sys.path.insert(0, str(bindir))
    emit("loading")
    import hwpsdk
    if Path(hwpsdk.__file__).resolve() != bindir / "hwpsdk.py":
        return 21
    emit("initialize_start")
    app = hwpsdk.Application
    app.SetLicensePath(a.license)
    rc = app.Initialize()
    emit("initialized", result=int(rc))
    if rc <= 0:
        return 10  # no GetLastErrorCode / Finalize after failed Initialize
    obj = doc = None
    try:
        obj = app.GetHwpObject()
        if not obj.hwpobj:
            return 11
        doc = obj.CreateDocument()
        if not doc.hwpdoc:
            return 12
        emit("open_start")
        if not doc.Open(a.input, "", ""):
            return 13
        emit("opened")
        # Keep the original SDK HWPX for parsing. Equation fallback is preview-only.
        if not doc.SaveAs(a.output, "HWPX", ""):
            return 14
        emit("saved")
        if a.preview_output:
            try:
                prepare_equation_preview(doc, Path(a.output), Path(a.preview_output).parent)
                render_preview(doc, Path(a.preview_output))
            except Exception as error:
                emit('preview_unavailable', type=type(error).__name__)
        return 0
    finally:
        try:
            if doc is not None and doc.hwpdoc:
                try:
                    doc.Clear()
                    emit("cleared")
                finally:
                    obj.ReleaseDocument(doc)
                    emit("released_document")
        finally:
            app.Finalize()
            emit("finalized")


def prepare_equation_preview(doc, original, folder):
    import importlib.util
    spec = importlib.util.spec_from_file_location('sdk_equations', Path(__file__).with_name('sdk_equations.py'))
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    preview_input = folder / 'equation-preview.hwpx'
    count = module.prepare_preview(original, preview_input)
    if count:
        pages = doc.GetPageCount()
        doc.Clear()
        if not doc.Open(str(preview_input), '', '') or doc.GetPageCount() != pages:
            raise ValueError('EQUATION_PREVIEW_LAYOUT_CHANGED')
        emit('preview_equations_rendered', count=count)


def render_preview(doc, target):
    """Native SDK raster pages, never LibreOffice reflow; text remains in HWPX."""
    import ctypes
    import pymupdf as fitz
    count=doc.GetPageCount()
    if not 1<=count<=500:raise ValueError('PREVIEW_PAGE_LIMIT')
    images=target.parent/'preview-pages';images.mkdir()
    pdf=fitz.open()
    try:
        for index in range(count):
            image=images/('page-'+str(index)+'.png')
            if not doc.CreatePageImage(ctypes.c_wchar_p(str(image)),index,110,24,ctypes.c_wchar_p('PNG'),0):
                raise ValueError('SDK_PREVIEW_FAILED')
            pix=fitz.Pixmap(image);page=pdf.new_page(width=pix.width*72/110,height=pix.height*72/110)
            page.insert_image(page.rect,filename=str(image));image.unlink()
        pdf.save(target,deflate=True)
    finally:pdf.close()
    if target.stat().st_size>50*1024*1024:raise ValueError('PREVIEW_SIZE_LIMIT')
    emit('preview_saved',pages=count)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as ex:
        emit("exception", type=type(ex).__name__)
        sys.exit(20)
