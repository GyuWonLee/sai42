import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import sys
import tempfile
import unittest
from unittest.mock import patch, MagicMock
import zipfile

spec = importlib.util.spec_from_file_location("preview_convert", Path(__file__).with_name("convert.py"))
worker = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = worker
spec.loader.exec_module(worker)


class ConverterTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(dir=os.environ.get("PREVIEW_TEST_TMPDIR", Path.cwd()))
        self.root = Path(self.temp.name)
        self.addCleanup(self.temp.cleanup)
        self.source = self.root / "private-document.docx"
        self.output = self.root / "private-result.pdf"
        self.make_source(self.source)
        self.template = self.root / "template"
        self.template.mkdir()
        self.config = worker.Configuration(Path(sys.executable), self.template, None)

    def make_source(self, path):
        with zipfile.ZipFile(path, "w") as archive:
            if path.suffix == ".hwpx":
                archive.writestr("mimetype", b"application/hwp+zip")
                archive.writestr("Contents/content.hpf", b"<package/>")
            else:
                archive.writestr("[Content_Types].xml", b"<Types/>")
                archive.writestr("word/document.xml", b"<document/>")

    def make_pdf(self, path, pages=1):
        with worker.fitz.open() as pdf:
            for _ in range(pages):
                pdf.new_page().insert_text((30, 30), "fixture")
            pdf.save(path)
        return path

    def fake_run(self, source, work, config, timeout):
        return self.make_pdf(work / "source.pdf")

    def assert_failure(self, code, exit_code, function):
        with self.assertRaises(worker.ConversionError) as caught:
            function()
        self.assertEqual(caught.exception.code, code)
        self.assertEqual(caught.exception.exit_code, exit_code)

    def cli(self, *arguments):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            status = worker.main(list(arguments))
        payload = json.loads((out if status == 0 else err).getvalue())
        self.assertEqual(payload["exitCode"], status)
        self.assertEqual(payload["retryable"], status == 3)
        self.assertEqual(payload["schemaVersion"], "document-pdf-converter.v1")
        self.assertNotIn(str(self.source), out.getvalue() + err.getvalue())
        return status, payload

    def test_docx_source(self):
        worker.validate_source(self.source)

    def test_hwpx_source(self):
        source = self.root / "source.hwpx"
        self.make_source(source)
        worker.validate_source(source)

    def test_unsupported_format(self):
        self.assert_failure("UNSUPPORTED_FORMAT", 2, lambda: worker.convert(self.root / "x.hwp", self.output))

    def test_empty_source(self):
        self.source.write_bytes(b"")
        self.assert_failure("INVALID_DOCUMENT", 2, lambda: worker.convert(self.source, self.output))

    def test_corrupt_zip(self):
        self.source.write_bytes(b"private document body must not appear in diagnostics")
        status, payload = self.cli("--input", str(self.source), "--output", str(self.output))
        self.assertEqual((status, payload["code"]), (2, "INVALID_DOCUMENT"))

    def test_wrong_archive_structure(self):
        with zipfile.ZipFile(self.source, "w") as archive:
            archive.writestr("unrelated.txt", "not a document")
        self.assert_failure("INVALID_DOCUMENT", 2, lambda: worker.validate_source(self.source))

    def test_broken_xml_is_permanent(self):
        with zipfile.ZipFile(self.source, "w") as archive:
            archive.writestr("[Content_Types].xml", "<Types/>")
            archive.writestr("word/document.xml", "<broken")
        self.assert_failure("INVALID_DOCUMENT", 2, lambda: worker.validate_source(self.source))

    def test_wrong_hwpx_mime(self):
        source = self.root / "source.hwpx"
        with zipfile.ZipFile(source, "w") as archive:
            archive.writestr("mimetype", "wrong")
            archive.writestr("Contents/content.hpf", "package")
        self.assert_failure("INVALID_DOCUMENT", 2, lambda: worker.validate_source(source))

    def test_source_size_limit(self):
        with patch.object(worker, "MAX_BYTES", 1):
            self.assert_failure("INPUT_SIZE_EXCEEDED", 2, lambda: worker.validate_source(self.source))

    def test_archive_expansion_limit(self):
        with patch.object(worker, "MAX_ZIP_BYTES", 1):
            self.assert_failure("ARCHIVE_LIMIT_EXCEEDED", 2, lambda: worker.validate_source(self.source))

    def test_missing_source_is_retryable_io(self):
        self.source.unlink()
        status, payload = self.cli("--input", str(self.source), "--output", str(self.output))
        self.assertEqual((status, payload["code"]), (3, "IO_FAILURE"))

    def test_existing_output_never_removed(self):
        self.output.write_bytes(b"preserve")
        self.assert_failure("OUTPUT_EXISTS", 4, lambda: worker.convert(self.source, self.output))
        self.assertEqual(self.output.read_bytes(), b"preserve")

    def test_output_race_never_overwrites_other_job(self):
        def racing_run(*args):
            self.output.write_bytes(b"other-job")
            return self.fake_run(*args)
        with patch.object(worker, "load_configuration", return_value=self.config), patch.object(worker, "run_converter", side_effect=racing_run):
            self.assert_failure("OUTPUT_EXISTS", 4, lambda: worker.convert(self.source, self.output))
        self.assertEqual(self.output.read_bytes(), b"other-job")
        self.assertEqual(list(self.root.glob("lo-preview-*")), [])

    def test_success_preserves_source_and_removes_workspace(self):
        before = self.source.read_bytes()
        with patch.object(worker, "load_configuration", return_value=self.config), patch.object(worker, "run_converter", side_effect=self.fake_run):
            self.assertEqual(worker.convert(self.source, self.output), 1)
        self.assertEqual(self.source.read_bytes(), before)
        self.assertTrue(self.output.read_bytes().startswith(b"%PDF-"))
        self.assertEqual(list(self.root.glob("lo-preview-*")), [])

    def test_cleanup_failure_rolls_back_published_pdf(self):
        original = worker.remove_workspace
        def failing_cleanup(work, parent):
            original(work, parent)
            raise OSError("private path and content must not be logged")
        with patch.object(worker, "load_configuration", return_value=self.config), patch.object(worker, "run_converter", side_effect=self.fake_run), patch.object(worker, "remove_workspace", side_effect=failing_cleanup):
            status, payload = self.cli("--input", str(self.source), "--output", str(self.output))
        self.assertEqual((status, payload["code"]), (3, "CLEANUP_FAILED"))
        self.assertFalse(self.output.exists())

    def test_failed_validation_has_no_output(self):
        def broken_run(source, work, config, timeout):
            path = work / "source.pdf"
            path.write_bytes(b"%PDF-broken")
            return path
        with patch.object(worker, "load_configuration", return_value=self.config), patch.object(worker, "run_converter", side_effect=broken_run):
            self.assert_failure("INVALID_PDF_OUTPUT", 3, lambda: worker.convert(self.source, self.output))
        self.assertFalse(self.output.exists())
        self.assertEqual(list(self.root.glob("lo-preview-*")), [])

    def test_missing_pdf_is_retryable(self):
        self.assert_failure("INVALID_PDF_OUTPUT", 3, lambda: worker.validate_pdf(self.output))

    def test_page_limit_is_permanent(self):
        self.make_pdf(self.output, 2)
        with patch.object(worker, "MAX_PAGES", 1):
            self.assert_failure("PAGE_LIMIT_EXCEEDED", 2, lambda: worker.validate_pdf(self.output))

    def test_pdf_size_limit_is_permanent(self):
        self.make_pdf(self.output)
        with patch.object(worker, "MAX_BYTES", 1):
            self.assert_failure("OUTPUT_SIZE_EXCEEDED", 2, lambda: worker.validate_pdf(self.output))

    def test_image_only_pdf_allowed(self):
        with worker.fitz.open() as pdf:
            pdf.new_page().draw_rect(worker.fitz.Rect(10, 10, 40, 40))
            pdf.save(self.output)
        self.assertEqual(worker.validate_pdf(self.output), 1)

    def test_readonly_workspace_removed(self):
        with worker.workspace(self.root) as work:
            directory = work / "Documents"
            directory.mkdir()
            (directory / "file").write_bytes(b"fixture")
            os.chmod(directory, stat.S_IREAD)
        self.assertFalse(work.exists())

    def test_invalid_cleanup_path_rejected(self):
        self.assert_failure("UNSAFE_CLEANUP_PATH", 4, lambda: worker.remove_workspace(self.template, self.root))
        self.assertTrue(self.template.exists())

    def test_unknown_import_error_remains_retryable(self):
        proc = MagicMock()
        proc.poll.return_value = 0
        proc.returncode = 1
        work = self.root / "work"
        work.mkdir()
        with patch.object(worker.subprocess, "Popen", return_value=proc), patch.object(worker, "stop_processes") as stop:
            self.assert_failure("CONVERTER_FAILURE", 3, lambda: worker.run_converter(self.source, work, self.config, 120))
            stop.assert_called_once()

    def test_timeout_stops_only_job(self):
        proc = MagicMock()
        proc.poll.return_value = None
        work = self.root / "work"
        work.mkdir()
        with patch.object(worker.subprocess, "Popen", return_value=proc), patch.object(worker.time, "monotonic", side_effect=[0, 121]), patch.object(worker, "stop_processes") as stop:
            self.assert_failure("TIMEOUT", 3, lambda: worker.run_converter(self.source, work, self.config, 120))
            stop.assert_called_once()

    def test_memory_limit_is_retryable(self):
        proc = MagicMock()
        proc.poll.return_value = None
        measured = MagicMock()
        measured.children.return_value = []
        measured.is_running.return_value = True
        measured.memory_info.return_value.rss = worker.MAX_RSS + 1
        work = self.root / "work"
        work.mkdir()
        with patch.object(worker.subprocess, "Popen", return_value=proc), patch.object(worker.psutil, "Process", return_value=measured), patch.object(worker, "stop_processes"):
            self.assert_failure("RESOURCE_EXHAUSTED", 3, lambda: worker.run_converter(self.source, work, self.config, 120))

    def test_environment_logs_stay_inside_job(self):
        proc = MagicMock()
        proc.poll.return_value = 0
        proc.returncode = 0
        work = self.root / "work"
        work.mkdir()
        with patch.object(worker.subprocess, "Popen", return_value=proc) as popen, patch.object(worker, "stop_processes"):
            worker.run_converter(self.source, work, self.config, 120)
        env = popen.call_args.kwargs["env"]
        for name in ("HOME", "USERPROFILE", "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME"):
            self.assertTrue(Path(env[name]).is_relative_to(work))
        self.assertEqual(popen.call_args.kwargs["stdout"], worker.subprocess.DEVNULL)
        self.assertEqual(popen.call_args.kwargs["stderr"], worker.subprocess.DEVNULL)

    def test_missing_configuration(self):
        with patch.dict(os.environ, {"DOCUMENT_PREVIEW_SOFFICE": "", "DOCUMENT_PREVIEW_PROFILE_TEMPLATE": ""}):
            status, payload = self.cli("--check")
        self.assertEqual((status, payload["code"]), (4, "CONVERTER_NOT_CONFIGURED"))

    def test_relative_configuration_rejected(self):
        with patch.dict(os.environ, {"DOCUMENT_PREVIEW_SOFFICE": "soffice", "DOCUMENT_PREVIEW_PROFILE_TEMPLATE": "profile"}):
            self.assert_failure("ABSOLUTE_PATH_REQUIRED", 4, worker.load_configuration)

    def test_missing_dependency(self):
        with patch.object(worker, "psutil", None):
            status, payload = self.cli("--check")
        self.assertEqual((status, payload["code"]), (4, "DEPENDENCY_MISSING"))

    def test_invalid_cli_does_not_echo_private_arguments(self):
        status, payload = self.cli("--unknown", str(self.source))
        self.assertEqual((status, payload["code"]), (4, "INVALID_ARGUMENT"))

    def test_missing_cli_arguments(self):
        status, payload = self.cli("--input", str(self.source))
        self.assertEqual((status, payload["code"]), (4, "INVALID_ARGUMENT"))

    def test_configuration_check_and_file_arguments_are_exclusive(self):
        status, payload = self.cli("--check", "--input", str(self.source))
        self.assertEqual((status, payload["code"]), (4, "INVALID_ARGUMENT"))

    def test_check_success(self):
        with patch.object(worker, "load_configuration", return_value=self.config):
            status, payload = self.cli("--check")
        self.assertEqual((status, payload["code"]), (0, "CONFIGURATION_OK"))

    def test_success_cli_one_json_record(self):
        with patch.object(worker, "load_configuration", return_value=self.config), patch.object(worker, "run_converter", side_effect=self.fake_run):
            status, payload = self.cli("--input", str(self.source), "--output", str(self.output))
        self.assertEqual(status, 0)
        self.assertEqual(payload["pages"], 1)

    def test_invalid_timeout_rejected(self):
        with patch.object(worker, "load_configuration", return_value=self.config):
            self.assert_failure("INVALID_ARGUMENT", 4, lambda: worker.convert(self.source, self.output, 121))

    def test_unexpected_exception_is_sanitized(self):
        with patch.object(worker, "convert", side_effect=RuntimeError("private document body")):
            status, payload = self.cli("--input", str(self.source), "--output", str(self.output))
        self.assertEqual((status, payload["code"]), (3, "INTERNAL_FAILURE"))


if __name__ == "__main__":
    unittest.main()
