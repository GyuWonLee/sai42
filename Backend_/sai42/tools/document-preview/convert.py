"""File-to-file converter. Caller owns input and successful output; no queue/cache/DB.

Exit 0: validated PDF; 2: permanent document failure; 3: retryable failure;
4: configuration/caller error. JSON diagnostics never include paths or content.
"""
import argparse
from contextlib import contextmanager
from dataclasses import dataclass
import json
import os
from pathlib import Path
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time
import zipfile
import zlib
import xml.etree.ElementTree as ET

try:
    import pymupdf as fitz
    import psutil
except (ImportError, OSError):
    fitz = psutil = None

MAX_BYTES = 50 * 1024 * 1024
MAX_ZIP_BYTES = 256 * 1024 * 1024
MAX_PAGES = 500
TIMEOUT_SECONDS = 120
MAX_RSS = 2 * 1024**3
SCHEMA = "document-pdf-converter.v1"


class ConversionError(Exception):
    def __init__(self, exit_code, code):
        super().__init__(code)
        self.exit_code = exit_code
        self.code = code


@dataclass(frozen=True)
class Configuration:
    executable: Path
    template: Path
    java_home: Path | None


def native_path(path):
    path = str(Path(path).resolve())
    return ("\\\\?\\" + path) if os.name == "nt" else path


def remove_workspace(work, parent):
    work, parent = work.resolve(), parent.resolve()
    if work.parent != parent or not work.name.startswith("lo-preview-"):
        raise ConversionError(4, "UNSAFE_CLEANUP_PATH")
    if os.name != "nt":
        # A copied read-only directory needs owner access before rmtree can walk it.
        # Never follow or chmod a link out of this private workspace.
        for directory, children, _ in os.walk(work, topdown=True, followlinks=False):
            for name in children:
                child = Path(directory) / name
                if not child.is_symlink():
                    child.chmod(child.stat().st_mode | stat.S_IRWXU)

    def writable_retry(function, path, error):
        target = Path(str(path).removeprefix("\\\\?\\")).resolve()
        if not target.is_relative_to(work):
            raise ConversionError(4, "UNSAFE_CLEANUP_PATH")
        os.chmod(path, stat.S_IWRITE | stat.S_IREAD | stat.S_IEXEC)
        function(path)

    shutil.rmtree(native_path(work), onerror=writable_retry)


@contextmanager
def workspace(parent):
    parent = Path(parent).resolve()
    work = Path(tempfile.mkdtemp(prefix="lo-preview-", dir=parent)).resolve()
    try:
        yield work
    finally:
        try:
            remove_workspace(work, parent)
        except ConversionError:
            raise
        except OSError as error:
            raise ConversionError(3, "CLEANUP_FAILED") from error


def load_configuration():
    if fitz is None or psutil is None:
        raise ConversionError(4, "DEPENDENCY_MISSING")
    executable = os.environ.get("DOCUMENT_PREVIEW_SOFFICE", "")
    template = os.environ.get("DOCUMENT_PREVIEW_PROFILE_TEMPLATE", "")
    if not executable or not template:
        raise ConversionError(4, "CONVERTER_NOT_CONFIGURED")
    executable, template = Path(executable), Path(template)
    if not executable.is_absolute() or not template.is_absolute():
        raise ConversionError(4, "ABSOLUTE_PATH_REQUIRED")
    if not executable.is_file() or not os.access(executable, os.X_OK):
        raise ConversionError(4, "EXECUTABLE_UNAVAILABLE")
    if not template.is_dir():
        raise ConversionError(4, "PROFILE_UNAVAILABLE")
    java_home = os.environ.get("DOCUMENT_PREVIEW_JAVA_HOME")
    if java_home:
        java_home = Path(java_home)
        java = java_home / "bin" / ("java.exe" if os.name == "nt" else "java")
        if not java_home.is_absolute() or not java.is_file():
            raise ConversionError(4, "JAVA_UNAVAILABLE")
    return Configuration(executable.resolve(), template.resolve(), java_home)


def validate_source(source):
    if source.suffix.lower() not in {".docx", ".hwpx"}:
        raise ConversionError(2, "UNSUPPORTED_FORMAT")
    size = source.stat().st_size
    if size == 0:
        raise ConversionError(2, "INVALID_DOCUMENT")
    if size > MAX_BYTES:
        raise ConversionError(2, "INPUT_SIZE_EXCEEDED")
    try:
        with zipfile.ZipFile(source) as archive:
            entries = archive.infolist()
            if len(entries) > 10000 or sum(item.file_size for item in entries) > MAX_ZIP_BYTES:
                raise ConversionError(2, "ARCHIVE_LIMIT_EXCEEDED")
            if any(item.flag_bits & 1 for item in entries):
                raise ConversionError(2, "INVALID_DOCUMENT")
            names = set(archive.namelist())
            required = {"[Content_Types].xml", "word/document.xml"} if source.suffix.lower() == ".docx" else {"mimetype", "Contents/content.hpf"}
            if not required.issubset(names):
                raise ConversionError(2, "INVALID_DOCUMENT")
            if source.suffix.lower() == ".hwpx" and archive.read("mimetype").strip() != b"application/hwp+zip":
                raise ConversionError(2, "INVALID_DOCUMENT")
            if archive.testzip() is not None:
                raise ConversionError(2, "INVALID_DOCUMENT")
            for name in required - {"mimetype"}:
                ET.fromstring(archive.read(name))
    except (zipfile.BadZipFile, EOFError, NotImplementedError, zlib.error, ET.ParseError) as error:
        raise ConversionError(2, "INVALID_DOCUMENT") from error


def validate_pdf(path):
    # Native parser diagnostics must not escape the machine-readable CLI contract.
    fitz.TOOLS.mupdf_display_errors(False)
    fitz.TOOLS.mupdf_display_warnings(False)
    if not path.is_file() or path.stat().st_size == 0:
        raise ConversionError(3, "INVALID_PDF_OUTPUT")
    if path.stat().st_size > MAX_BYTES:
        raise ConversionError(2, "OUTPUT_SIZE_EXCEEDED")
    try:
        # Parse bounded bytes so malformed PDFs cannot leave a Windows file handle
        # open while the failed job's workspace is being removed.
        with fitz.open(stream=path.read_bytes(), filetype="pdf") as pdf:
            if pdf.needs_pass or len(pdf) == 0:
                raise ConversionError(3, "INVALID_PDF_OUTPUT")
            if len(pdf) > MAX_PAGES:
                raise ConversionError(2, "PAGE_LIMIT_EXCEEDED")
            for page in pdf:
                page.get_displaylist()
            return len(pdf)
    except ConversionError:
        raise
    except Exception as error:
        raise ConversionError(3, "INVALID_PDF_OUTPUT") from error


def stop_processes(proc, profile):
    candidates = []
    try:
        parent = psutil.Process(proc.pid)
        candidates = parent.children(recursive=True) + [parent]
    except psutil.NoSuchProcess:
        pass
    if os.name != "nt":
        # Popen creates this job's new session. Include detached wrapper children.
        try:
            os.killpg(proc.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    for item in psutil.process_iter(["name", "cmdline"]):
        try:
            if (item.info["name"] or "").lower().startswith("soffice") and any(
                profile.as_uri() in arg for arg in (item.info["cmdline"] or [])
            ):
                candidates.append(item)
        except (psutil.AccessDenied, psutil.NoSuchProcess):
            pass
    for item in reversed(candidates):
        try:
            item.kill()
        except psutil.NoSuchProcess:
            pass
    proc.wait(timeout=5)
    _, alive = psutil.wait_procs(candidates, timeout=5)
    if alive:
        raise ConversionError(3, "CLEANUP_FAILED")


def run_converter(source, work, config, timeout):
    profile = work / "profile"
    shutil.copytree(native_path(config.template), native_path(profile),
                    ignore=shutil.ignore_patterns(".lock", "lock", "bundled", "shared"))
    local_source = work / ("source" + source.suffix.lower())
    shutil.copyfile(source, local_source)
    env = dict(os.environ)
    if config.java_home:
        env["JAVA_HOME"] = str(config.java_home)
        env["PATH"] = str(config.java_home / "bin") + os.pathsep + env.get("PATH", "")
    env["JAVA_TOOL_OPTIONS"] = '-Duser.home="' + str(work) + '"'
    for name in ("HOME", "USERPROFILE", "TMP", "TEMP"):
        env[name] = str(work)
    for name, directory in (("XDG_CACHE_HOME", "cache"), ("XDG_CONFIG_HOME", "config"), ("XDG_DATA_HOME", "data")):
        target = work / directory
        target.mkdir()
        env[name] = str(target)
    command = [str(config.executable), "-env:UserInstallation=" + profile.as_uri(), "--headless",
               "--norestore", "--nodefault", "--convert-to", "pdf:writer_pdf_Export",
               "--outdir", str(work), str(local_source)]
    options = {"start_new_session": True} if os.name != "nt" else {"creationflags": subprocess.CREATE_NO_WINDOW}
    proc = subprocess.Popen(command, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, **options)
    start = time.monotonic()
    try:
        while proc.poll() is None:
            if time.monotonic() - start > timeout:
                raise ConversionError(3, "TIMEOUT")
            try:
                processes = [psutil.Process(proc.pid)] + psutil.Process(proc.pid).children(recursive=True)
                if sum(p.memory_info().rss for p in processes if p.is_running()) > MAX_RSS:
                    raise ConversionError(3, "RESOURCE_EXHAUSTED")
            except psutil.NoSuchProcess:
                pass
            time.sleep(0.1)
        if proc.returncode != 0:
            # Unknown importer errors are NOT proof that the input is corrupt.
            raise ConversionError(3, "CONVERTER_FAILURE")
    finally:
        stop_processes(proc, profile)
    return work / "source.pdf"


def convert(source, output, timeout=TIMEOUT_SECONDS):
    source, output = Path(source).resolve(), Path(output).resolve()
    published_identity = None
    try:
        if output.exists():
            raise ConversionError(4, "OUTPUT_EXISTS")
        validate_source(source)
        config = load_configuration()
        if not 0 < timeout <= TIMEOUT_SECONDS:
            raise ConversionError(4, "INVALID_ARGUMENT")
        output.parent.mkdir(parents=True, exist_ok=True)
        with workspace(output.parent) as work:
            pdf = run_converter(source, work, config, timeout)
            pages = validate_pdf(pdf)
            try:
                # Same filesystem: atomic publication without replacing another job's file.
                os.link(native_path(pdf), native_path(output))
            except FileExistsError as error:
                raise ConversionError(4, "OUTPUT_EXISTS") from error
            info = output.stat()
            published_identity = (info.st_dev, info.st_ino)
        return pages
    except BaseException:
        if published_identity is not None:
            try:
                info = output.stat()
                if (info.st_dev, info.st_ino) == published_identity:
                    output.unlink()
            except FileNotFoundError:
                pass
        raise


class ArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        raise ConversionError(4, "INVALID_ARGUMENT")


def result(exit_code, code, **extra):
    return {"schemaVersion": SCHEMA, "status": "SUCCEEDED" if exit_code == 0 else "FAILED",
            "code": code, "exitCode": exit_code, "retryable": exit_code == 3, **extra}


def main(argv=None):
    try:
        parser = ArgumentParser(description=__doc__)
        parser.add_argument("--input")
        parser.add_argument("--output")
        parser.add_argument("--check", action="store_true")
        parser.add_argument("--timeout-seconds", type=float, default=TIMEOUT_SECONDS)
        args = parser.parse_args(argv)
        if args.check:
            if args.input or args.output:
                raise ConversionError(4, "INVALID_ARGUMENT")
            load_configuration()
            payload = result(0, "CONFIGURATION_OK")
        else:
            if not args.input or not args.output:
                raise ConversionError(4, "INVALID_ARGUMENT")
            pages = convert(args.input, args.output, args.timeout_seconds)
            payload = result(0, "OK", pages=pages)
        print(json.dumps(payload, separators=(",", ":")))
        return 0
    except ConversionError as error:
        payload = result(error.exit_code, error.code)
    except OSError:
        payload = result(3, "IO_FAILURE")
    except Exception:
        payload = result(3, "INTERNAL_FAILURE")
    print(json.dumps(payload, separators=(",", ":")), file=sys.stderr)
    return payload["exitCode"]


if __name__ == "__main__":
    def cancelled(signum, frame):
        raise ConversionError(3, "CANCELLED")
    signal.signal(signal.SIGTERM, cancelled)
    signal.signal(signal.SIGINT, cancelled)
    raise SystemExit(main())
