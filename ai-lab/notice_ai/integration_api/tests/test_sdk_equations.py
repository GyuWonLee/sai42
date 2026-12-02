"""Equation fidelity and fail-closed preview input; no SDK, model or Windows needed."""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
import zipfile

from lxml import etree as E
import pymupdf as fitz
from notice_ai.integration_api import sdk_equations as eq
from notice_ai.integration_api.sdk_worker import prepare_equation_preview


class Equations(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.source, self.target = self.root/'source.hwpx', self.root/'preview.hwpx'

    def tearDown(self):
        self.temp.cleanup()

    def fixture(self, script='{80-70} over {80-70}', *, count=1, asset=False):
        hp, opf = eq.HP, eq.OPF
        section = E.Element('section')
        E.SubElement(section, '{'+hp+'}t').text = 'Unchanged body text'
        for i in range(count):
            equation = E.SubElement(section, '{'+hp+'}equation', id=str(i+100), zOrder=str(i),
                                    font='HYhwpEQ', textWrap='TOP_AND_BOTTOM', textFlow='BOTH_SIDES',
                                    lock='0', dropcapstyle='None')
            E.SubElement(equation,'{'+hp+'}sz',width='24000',height='2500',protect='0')
            E.SubElement(equation,'{'+hp+'}pos',treatAsChar='1',vertOffset='0',horzOffset='0')
            E.SubElement(equation,'{'+hp+'}outMargin',left='0',right='0',top='0',bottom='0')
            E.SubElement(equation,'{'+hp+'}script').text = script
        package = E.Element('{'+opf+'}package')
        E.SubElement(package,'{'+opf+'}manifest')
        with zipfile.ZipFile(self.source,'w') as z:
            z.writestr('mimetype',b'application/hwp+zip')
            z.writestr('Contents/content.hpf',E.tostring(package))
            z.writestr('Contents/section0.xml',E.tostring(section))
            z.writestr('Contents/header.xml',b'<original/>')
            if asset:
                z.writestr('BinData/sdkEquation1.png',b'original asset')

    def test_fraction_keeps_both_minus_signs_and_percentages(self):
        ast = eq.parse('+ LEFT [ 2 TIMES LEFT ( {추정가격의80%상당가격-해당입찰가격} over {추정가격의80%상당가격-추정가격의70%상당가격} RIGHT ) RIGHT ]')
        encoded = json.dumps(ast,ensure_ascii=False)
        for required in ('추정가격의80%상당가격-해당입찰가격', '추정가격의80%상당가격-추정가격의70%상당가격', 'fraction', '×', '+', '[', ']'):
            self.assertIn(required,encoded)

    def test_unsupported_or_incomplete_syntax_is_never_guessed(self):
        for script in ('x^2','sqrt {2}','{2} over','LEFT ( 2 RIGHT ]','{2','2 }','', '2 over 3'):
            with self.subTest(script=script), self.assertRaises(eq.EquationPreviewUnsupported):
                eq.parse(script)

    def test_depth_length_and_token_limits(self):
        for script in ('1'*4097, ' '.join(['2']*257), '{'*18+'2'+'}'*18):
            with self.assertRaises(eq.EquationPreviewUnsupported):
                eq.parse(script)

    def test_preview_replaces_only_equation_and_preserves_source_and_position(self):
        self.fixture()
        before = hashlib.sha256(self.source.read_bytes()).hexdigest()
        with zipfile.ZipFile(self.source) as z:
            original = E.fromstring(z.read('Contents/section0.xml'))
        renderer = Mock(return_value=b'png')
        self.assertEqual(eq.prepare_preview(self.source,self.target,available=lambda _:False,renderer=renderer),1)
        self.assertEqual(before,hashlib.sha256(self.source.read_bytes()).hexdigest())
        with zipfile.ZipFile(self.source) as a, zipfile.ZipFile(self.target) as b:
            for path in ('mimetype','Contents/header.xml'):
                self.assertEqual(a.read(path),b.read(path))
            replaced = E.fromstring(b.read('Contents/section0.xml'))
            pic = replaced.find('{'+eq.HP+'}pic')
            self.assertIsNotNone(pic)
            old = original.find('{'+eq.HP+'}equation')
            for tag in ('sz','pos','outMargin'):
                self.assertEqual(old.find('{'+eq.HP+'}'+tag).attrib,pic.find('{'+eq.HP+'}'+tag).attrib)
            self.assertEqual(replaced.findtext('{'+eq.HP+'}t'),'Unchanged body text')
            self.assertEqual(b.read('BinData/sdkEquation1.png'),b'png')
        renderer.assert_called_once()

    def test_available_native_font_does_not_create_or_rewrite_preview_input(self):
        self.fixture()
        renderer = Mock(side_effect=AssertionError('must not render'))
        self.assertEqual(eq.prepare_preview(self.source,self.target,available=lambda _:True,renderer=renderer),0)
        self.assertFalse(self.target.exists())

    def test_unsupported_equation_writes_no_ready_preview(self):
        self.fixture('sqrt {2}')
        with self.assertRaises(eq.EquationPreviewUnsupported):
            eq.prepare_preview(self.source,self.target,available=lambda _:False)
        self.assertFalse(self.target.exists())

    def test_existing_asset_and_existing_target_are_never_overwritten(self):
        self.fixture(asset=True)
        with self.assertRaises(eq.EquationPreviewUnsupported):
            eq.prepare_preview(self.source,self.target,available=lambda _:False,renderer=lambda _:b'png')
        self.source.unlink()
        self.fixture()
        self.target.write_bytes(b'previous preview')
        with self.assertRaises(FileExistsError):
            eq.prepare_preview(self.source,self.target,available=lambda _:False,renderer=lambda _:b'png')
        self.assertEqual(self.target.read_bytes(),b'previous preview')

    def test_equation_count_and_image_size_limits(self):
        self.fixture(count=65)
        with self.assertRaises(eq.EquationPreviewUnsupported):
            eq.prepare_preview(self.source,self.target,available=lambda _:False,renderer=lambda _:b'png')
        self.assertFalse(self.target.exists())
        self.source.unlink()
        self.fixture()
        with self.assertRaises(eq.EquationPreviewUnsupported):
            eq.prepare_preview(self.source,self.target,available=lambda _:False,renderer=lambda _:b'x'*(10*1024*1024+1))
        self.assertFalse(self.target.exists())

    def test_nonblack_equations_are_not_silently_recolored(self):
        self.fixture()
        with zipfile.ZipFile(self.source) as z:
            entries = {n:z.read(n) for n in z.namelist()}
        root = E.fromstring(entries['Contents/section0.xml'])
        root.find('{'+eq.HP+'}equation').set('textColor','#ff0000')
        entries['Contents/section0.xml'] = E.tostring(root)
        with zipfile.ZipFile(self.source,'w') as z:
            for name,data in entries.items():z.writestr(name,data)
        with self.assertRaises(eq.EquationPreviewUnsupported):
            eq.prepare_preview(self.source,self.target,available=lambda _:False,renderer=lambda _:b'png')

    def test_renderer_has_real_fraction_pixels_without_hancom_fonts(self):
        font = self.root/'test-font.cff'
        font.write_bytes(fitz.Font('helv').buffer)
        data = eq.render_png(eq.parse('2 TIMES LEFT ( {80-70} over {80-70} RIGHT )'),font)
        image = fitz.Pixmap(data)
        self.assertGreater(image.width,100)
        self.assertGreater(image.height,20)
        self.assertGreater(len(set(image.samples)),2)
        with self.assertRaises(eq.EquationPreviewUnsupported):
            eq.render_png(eq.parse('입찰가격'),font)

    def test_missing_fallback_font_is_explicit(self):
        with self.assertRaises(eq.EquationPreviewUnsupported):
            eq.render_png(eq.parse('2'),self.root/'missing.ttf')

    def test_sdk_reopens_only_preview_copy_and_rejects_page_count_change(self):
        module = Mock()
        module.prepare_preview.return_value = 1
        spec = Mock()
        doc = Mock()
        doc.Open.return_value = True
        doc.GetPageCount.side_effect = [5,6]
        with patch('importlib.util.spec_from_file_location',return_value=spec), patch('importlib.util.module_from_spec',return_value=module):
            with self.assertRaisesRegex(ValueError,'LAYOUT_CHANGED'):
                prepare_equation_preview(doc,self.source,self.root)
        doc.Open.assert_called_once_with(str(self.root/'equation-preview.hwpx'),'','')

