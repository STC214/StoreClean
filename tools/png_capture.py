"""Validate complete, bounded PNG captures from Android screencap."""

import struct
import zlib


SIGNATURE = b"\x89PNG\r\n\x1a\n"
# Allow typical Android PNG formats, including 16-bit or indexed non-interlaced captures.
FORMATS = {0: (1, {1, 2, 4, 8, 16}), 2: (3, {8, 16}), 3: (1, {1, 2, 4, 8}),
           4: (2, {8, 16}), 6: (4, {8, 16})}
MAX_RAW_BYTES = 128 * 1024 * 1024


def inspect_png(data):
    if not data.startswith(SIGNATURE):
        raise ValueError("Invalid PNG signature")
    view = memoryview(data)
    offset = len(SIGNATURE)
    header = None
    palette = False
    image_data = False
    gap_after_image = False
    decoder = zlib.decompressobj()
    pixels = bytearray()
    while offset + 12 <= len(data):
        size, tag = struct.unpack_from(">I4s", data, offset)
        end = offset + 12 + size
        if end > len(data):
            raise ValueError("Truncated PNG chunk")
        payload = view[offset + 8:end - 4]
        crc = struct.unpack_from(">I", data, end - 4)[0]
        if not tag.isalpha() or zlib.crc32(payload, zlib.crc32(tag)) != crc:
            raise ValueError("Invalid PNG chunk type or CRC")
        if header is None:
            if tag != b"IHDR" or size != 13:
                raise ValueError("Missing valid PNG header")
            width, height, depth, color, compression, filtering, interlace = struct.unpack(">IIBBBBB", payload)
            channels, depths = FORMATS.get(color, (0, set()))
            if not width or not height or depth not in depths or compression or filtering or interlace:
                raise ValueError("Unsupported PNG dimensions or encoding")
            row_size = 1 + (width * channels * depth + 7) // 8
            raw_size = height * row_size
            if raw_size > MAX_RAW_BYTES:
                raise ValueError("PNG exceeds screenshot decode limit")
            header = {"width": width, "height": height}
        elif tag == b"IHDR":
            raise ValueError("Duplicate PNG header")
        elif tag == b"PLTE":
            if (image_data or palette or color in (0, 4) or not 0 < size <= 768 or size % 3
                    or (color == 3 and size // 3 > 2**depth)):
                raise ValueError("Invalid PNG palette")
            palette = True
        elif tag == b"IDAT":
            if gap_after_image or (color == 3 and not palette):
                raise ValueError("Invalid PNG image-data sequence")
            image_data = True
            try:
                pixels.extend(decoder.decompress(payload, raw_size + 1 - len(pixels)))
            except zlib.error as error:
                raise ValueError("Invalid PNG compressed image data") from error
            if len(pixels) > raw_size or decoder.unused_data or decoder.unconsumed_tail:
                raise ValueError("Invalid PNG image length")
        elif tag == b"IEND":
            if (size or end != len(data) or not image_data or not decoder.eof or len(pixels) != raw_size
                    or any(value > 4 for value in pixels[::row_size])):
                raise ValueError("Incomplete or invalid PNG image")
            return header
        else:
            if tag[:1].isupper():
                raise ValueError("Unsupported critical PNG chunk")
            gap_after_image |= image_data
        offset = end
    raise ValueError("Missing PNG end marker")
