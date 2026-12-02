"""Offline preview fallback for a small, explicit HWP equation grammar.

The parsed HWPX is never changed. Only a separate SDK preview input replaces
equations whose Hancom equation font is absent. Unsupported syntax fails the
preview instead of publishing a visually incomplete equation as a ready PDF.
"""
from copy import deepcopy
from dataclasses import dataclass
import os
from pathlib import Path
import re
import zipfile

HP = 'http://www.hancom.co.kr/hwpml/2011/paragraph'
HC = 'http://www.hancom.co.kr/hwpml/2011/core'
OPF = 'http://www.idpf.org/2007/opf/'
EQUATION_FONTS = {'hyhwpeq': 'HYHWPEQ.TTF', 'hancomeqn': 'HancomEQN.TTF'}


class EquationPreviewUnsupported(ValueError):
    pass


def parse(script):
    if not isinstance(script, str) or not 0 < len(script) <= 4096:
        raise EquationPreviewUnsupported('EQUATION_SIZE_LIMIT')
    tokens = re.findall(r'LEFT|RIGHT|TIMES|over|[{}()\[\]]|[^\s{}()\[\]]+', script)
    if len(tokens) > 256:
        raise EquationPreviewUnsupported('EQUATION_TOKEN_LIMIT')
    pos = 0

    def expression(stop=None, depth=0):
        nonlocal pos
        if depth > 16:
            raise EquationPreviewUnsupported('EQUATION_DEPTH_LIMIT')
        nodes = []
        while pos < len(tokens) and tokens[pos] != stop:
            token = tokens[pos]
            pos += 1
            if token == '{':
                value = expression('}', depth + 1)
                if pos >= len(tokens) or tokens[pos] != '}':
                    raise EquationPreviewUnsupported('UNCLOSED_GROUP')
                pos += 1
                if pos < len(tokens) and tokens[pos] == 'over':
                    pos += 1
                    if pos >= len(tokens) or tokens[pos] != '{':
                        raise EquationPreviewUnsupported('FRACTION_DENOMINATOR_REQUIRED')
                    pos += 1
                    denominator = expression('}', depth + 1)
                    if pos >= len(tokens) or tokens[pos] != '}':
                        raise EquationPreviewUnsupported('UNCLOSED_FRACTION')
                    pos += 1
                    value = ('fraction', value, denominator)
                nodes.append(value)
            elif token == 'LEFT':
                if pos >= len(tokens) or tokens[pos] not in ('(', '['):
                    raise EquationPreviewUnsupported('DELIMITER_REQUIRED')
                opening = tokens[pos]
                pos += 1
                value = expression('RIGHT', depth + 1)
                if pos >= len(tokens) or tokens[pos] != 'RIGHT':
                    raise EquationPreviewUnsupported('RIGHT_REQUIRED')
                pos += 1
                closing = ')' if opening == '(' else ']'
                if pos >= len(tokens) or tokens[pos] != closing:
                    raise EquationPreviewUnsupported('DELIMITER_MISMATCH')
                pos += 1
                nodes.append(('delimited', opening, value, closing))
            elif token == 'TIMES':
                nodes.append(('text', '×'))
            elif re.fullmatch(r'[가-힣0-9%=+\-`.,:]+', token):
                nodes.append(('text', token.replace('`', ' ')))
            else:
                raise EquationPreviewUnsupported('UNSUPPORTED_EQUATION_TOKEN')
        if not nodes:
            raise EquationPreviewUnsupported('EMPTY_EXPRESSION')
        return ('sequence', nodes)

    result = expression()
    if pos != len(tokens):
        raise EquationPreviewUnsupported('TRAILING_EQUATION_TOKEN')
    return result


def font_available(family):
    filename = EQUATION_FONTS.get(family.casefold())
    if filename is None:
        return True  # Other equation fonts remain the native SDK's responsibility.
    fonts = Path(os.environ.get('WINDIR', 'C:/Windows')) / 'Fonts'
    if (fonts / filename).is_file():
        return True
    if os.name != 'nt':
        return False
    import winreg
    for hive in (winreg.HKEY_LOCAL_MACHINE, winreg.HKEY_CURRENT_USER):
        try:
            with winreg.OpenKey(hive, r'SOFTWARE\Microsoft\Windows NT\CurrentVersion\Fonts') as key:
                for i in range(winreg.QueryInfoKey(key)[1]):
                    name, value, _ = winreg.EnumValue(key, i)
                    if family.casefold() not in name.casefold() or not isinstance(value, str):
                        continue
                    path = Path(os.path.expandvars(value))
                    if (path if path.is_absolute() else fonts / path).is_file():
                        return True
        except FileNotFoundError:
            pass
    return False


@dataclass
class Box:
    width: float
    height: float
    baseline: float
    operations: list


def _shift(operations, x, y):
    return [(kind, a + x, b + y, *rest) for kind, a, b, *rest in operations]


def layout(node, font, size=12):
    kind = node[0]
    if kind == 'text':
        for char in node[1]:
            if not char.isspace() and not font.has_glyph(ord(char)):
                raise EquationPreviewUnsupported('FALLBACK_FONT_MISSING_GLYPH')
        return Box(font.text_length(node[1], fontsize=size) + 1, size * 1.2, size,
                   [('text', 0, size, node[1], size)])
    if kind == 'fraction':
        a, b = layout(node[1], font, size * .8), layout(node[2], font, size * .8)
        gap = size * .16
        width = max(a.width, b.width) + size * .4
        bar = a.height + gap
        ops = _shift(a.operations, (width - a.width) / 2, 0)
        ops += [('line', 0, bar, width, 0)]
        ops += _shift(b.operations, (width - b.width) / 2, bar + gap)
        return Box(width, a.height + b.height + 2 * gap, bar + size * .25, ops)
    if kind == 'delimited':
        inner = layout(node[2], font, size)
        width = size * .4
        return Box(inner.width + 2 * width + 2, inner.height + 2, inner.baseline + 1,
                   [('delimiter', 0, 0, node[1], width, inner.height + 2)]
                   + _shift(inner.operations, width + 1, 1)
                   + [('delimiter', width + inner.width + 2, 0, node[3], width, inner.height + 2)])
    parts = [layout(child, font, size) for child in node[1]]
    baseline = max(p.baseline for p in parts)
    below = max(p.height - p.baseline for p in parts)
    ops, x = [], 0
    for part in parts:
        ops += _shift(part.operations, x, baseline - part.baseline)
        x += part.width + size * .12
    return Box(x, baseline + below, baseline, ops)


def render_png(ast, font_path=None):
    import pymupdf as fitz
    font_path = Path(font_path) if font_path else Path(os.environ.get('WINDIR', 'C:/Windows')) / 'Fonts/malgun.ttf'
    if not font_path.is_file():
        raise EquationPreviewUnsupported('FALLBACK_FONT_UNAVAILABLE')
    font = fitz.Font(fontfile=str(font_path))
    box = layout(ast, font)
    if box.width > 1500 or box.height > 500 or box.width * box.height > 200000:
        raise EquationPreviewUnsupported('EQUATION_RENDER_LIMIT')
    with fitz.open() as doc:
        page = doc.new_page(width=box.width + 4, height=box.height + 4)
        page.insert_font(fontname='eq', fontfile=str(font_path))
        for kind, x, y, *args in box.operations:
            x += 2
            y += 2
            if kind == 'text':
                text, size = args
                page.insert_text((x, y), text, fontsize=size, fontname='eq')
            elif kind == 'line':
                dx, dy = args
                page.draw_line((x, y), (x + dx, y + dy), width=.45)
            else:
                delimiter, width, height = args
                right = delimiter in (')', ']')
                outer, edge = (x + width, x) if right else (x, x + width)
                if delimiter in ('[', ']'):
                    page.draw_polyline([(edge,y),(outer,y),(outer,y+height),(edge,y+height)], width=.5)
                else:
                    page.draw_bezier((edge,y),(outer,y+height*.18),(outer,y+height*.82),(edge,y+height),width=.5)
        return page.get_pixmap(matrix=fitz.Matrix(4,4), alpha=False).tobytes('png')


def _picture(eq, binary_id):
    from lxml import etree as E
    q = lambda tag: '{' + HP + '}' + tag
    c = lambda tag: '{' + HC + '}' + tag
    sz = eq.find(q('sz'))
    width, height = int(sz.get('width')), int(sz.get('height'))
    if not 0 < width <= 100000 or not 0 < height <= 100000:
        raise EquationPreviewUnsupported('EQUATION_SHAPE_LIMIT')
    attrs = {k:eq.get(k) for k in ('id','zOrder','textWrap','textFlow','lock','dropcapstyle') if eq.get(k) is not None}
    attrs.update(numberingType='PICTURE', href='', groupLevel='0', instid=eq.get('id'), reverse='0')
    pic = E.Element(q('pic'), attrs)
    E.SubElement(pic,q('offset'),x='0',y='0')
    for tag in ('orgSz','curSz'):
        E.SubElement(pic,q(tag),width=str(width),height=str(height))
    E.SubElement(pic,q('flip'),horizontal='0',vertical='0')
    E.SubElement(pic,q('rotationInfo'),angle='0',centerX=str(width//2),centerY=str(height//2),rotateimage='1')
    info = E.SubElement(pic,q('renderingInfo'))
    for tag in ('transMatrix','scaMatrix','rotMatrix'):
        E.SubElement(info,c(tag),e1='1',e2='0',e3='0',e4='0',e5='1',e6='0')
    E.SubElement(pic,c('img'),binaryItemIDRef=binary_id,bright='0',contrast='0',effect='REAL_PIC',alpha='0')
    rect = E.SubElement(pic,q('imgRect'))
    for i,(x,y) in enumerate(((0,0),(width,0),(width,height),(0,height))):
        E.SubElement(rect,c('pt'+str(i)),x=str(x),y=str(y))
    E.SubElement(pic,q('imgClip'),left='0',right=str(width),top='0',bottom=str(height))
    E.SubElement(pic,q('inMargin'),left='0',right='0',top='0',bottom='0')
    E.SubElement(pic,q('imgDim'),dimwidth=str(width),dimheight=str(height))
    E.SubElement(pic,q('effects'))
    for tag in ('sz','pos','outMargin'):
        child = eq.find(q(tag))
        if child is None:
            raise EquationPreviewUnsupported('EQUATION_POSITION_REQUIRED')
        pic.append(deepcopy(child))
    E.SubElement(pic,q('shapeComment')).text = 'Original equation rendered for SDK preview; original source retained.'
    return pic


def prepare_preview(source, target, *, available=font_available, renderer=render_png):
    """Return replacement count. No target is written when native fonts suffice."""
    from lxml import etree as E
    parser = E.XMLParser(resolve_entities=False, no_network=True)
    with zipfile.ZipFile(source) as z:
        infos = z.infolist()
        if len({i.filename for i in infos}) != len(infos) or sum(i.file_size for i in infos) > 50*1024*1024:
            raise EquationPreviewUnsupported('HWPX_ARCHIVE_LIMIT')
        files = {i.filename:z.read(i.filename) for i in infos}
    manifest = E.fromstring(files['Contents/content.hpf'], parser)
    items = manifest.find('{' + OPF + '}manifest')
    count, additions = 0, {}
    for path in list(files):
        if not re.fullmatch(r'Contents/section\d+\.xml', path):
            continue
        root = E.fromstring(files[path], parser)
        changed = False
        for eq in list(root.iter('{' + HP + '}equation')):
            if available(eq.get('font','')):
                continue
            if eq.get('textColor', '#000000').upper() != '#000000' or eq.get('lineMode', 'CHAR') != 'CHAR':
                raise EquationPreviewUnsupported('UNSUPPORTED_EQUATION_STYLE')
            count += 1
            if count > 64:
                raise EquationPreviewUnsupported('EQUATION_COUNT_LIMIT')
            ast = parse(eq.findtext('{' + HP + '}script'))
            binary_id = 'sdkEquation' + str(count)
            href = 'BinData/' + binary_id + '.png'
            if items is None or href in files or any(i.get('id') == binary_id for i in items):
                raise EquationPreviewUnsupported('EQUATION_ASSET_COLLISION')
            additions[href] = renderer(ast)
            if sum(len(v) for v in additions.values()) > 10*1024*1024:
                raise EquationPreviewUnsupported('EQUATION_IMAGE_LIMIT')
            E.SubElement(items,'{' + OPF + '}item',id=binary_id,href=href,**{'media-type':'image/png','isEmbeded':'1'})
            eq.getparent().replace(eq,_picture(eq,binary_id))
            changed = True
        if changed:
            files[path] = E.tostring(root,encoding='UTF-8',xml_declaration=True)
    if count:
        files['Contents/content.hpf'] = E.tostring(manifest,encoding='UTF-8',xml_declaration=True)
        with zipfile.ZipFile(target,'x') as z:
            for info in infos:
                z.writestr(info,files[info.filename])
            for path,data in additions.items():
                z.writestr(path,data,compress_type=zipfile.ZIP_DEFLATED)
    return count
