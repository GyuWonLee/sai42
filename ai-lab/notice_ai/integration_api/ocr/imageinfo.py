"""PNG/JPEG width and height read from the file header, so an oversized image is refused before any decoder
allocates it. Pure Python; a header that cannot be read returns None (the caller reports the file unreadable).
"""
import struct

SOF = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}
MAX_JPEG_SCAN_BYTES = 4 * 1024 * 1024  # markers before the frame header; EXIF/ICC blocks are skipped, not read


def png_size(f):
    head = f.read(24)
    if len(head) < 24 or head[:8] != b"\x89PNG\r\n\x1a\n" or head[12:16] != b"IHDR":
        return None
    return struct.unpack(">II", head[16:24])


def jpeg_size(f):
    if f.read(2) != b"\xff\xd8":
        return None
    while f.tell() < MAX_JPEG_SCAN_BYTES:
        b = f.read(1)
        if not b:
            return None
        if b != b"\xff":
            continue
        marker = f.read(1)
        while marker == b"\xff":
            marker = f.read(1)
        if not marker:
            return None
        m = marker[0]
        if m in (0xD8, 0x01) or 0xD0 <= m <= 0xD7:
            continue
        seg = f.read(2)
        if len(seg) < 2:
            return None
        length = struct.unpack(">H", seg)[0]
        if length < 2:
            return None
        if m in SOF:
            body = f.read(5)
            if len(body) < 5:
                return None
            h, w = struct.unpack(">HH", body[1:5])
            return w, h
        f.seek(length - 2, 1)
    return None


def image_size(path, fmt):
    """(width, height) or None. fmt: PNG | JPEG (content-detected)."""
    with open(path, "rb") as f:
        size = png_size(f) if fmt == "PNG" else jpeg_size(f) if fmt == "JPEG" else None
    if size is None or not size[0] or not size[1]:
        return None
    return size
