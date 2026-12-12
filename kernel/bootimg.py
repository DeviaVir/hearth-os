"""Android v0 boot.img & ARM zImage-dtb inspector, unpacker, and Linux 3.18-compatible repacker.

Hardened against early ARM decompressor (Linux 3.18 lib/decompress_inflate.c) constraints:
  - NEVER emits gzip FEXTRA (0x04), FNAME (0x08), or FCOMMENT (0x10).
  - ALWAYS emits an exact 10-byte FLG=0x00 gzip header (1f 8b 08 00 00 00 00 00 02 03),
    byte-for-byte identical to the stock MT6580 kernel header.
  - Achieves exact original piggy.gzip slot size using a prefix non-final raw DEFLATE stored
    block (k literal bytes, k in 0..31) + deflated remainder + N standard empty stored blocks
    (00 00 00 ff ff, 5 bytes each) so pad % 5 == 0 ALWAYS with FLG == 0x00.
  - Verifies EVERY generated stream with BOTH full gzip decode AND raw DEFLATE inflate starting
    strictly at byte offset 10 (matching Linux 3.18 early __gunzip).
  - Preserves unknown trailing bytes by default and rejects unsupported non-zero second stage.
"""

from __future__ import annotations

import gzip
import hashlib
import shutil
import struct
import subprocess
import tempfile
import zlib
from dataclasses import dataclass
from pathlib import Path
from typing import Optional, Tuple


BOOT_MAGIC = b"ANDROID!"
PARTITION_SIZE_16MIB = 16 * 1024 * 1024
ZIMAGE_MAGIC = 0x016F2818
FDT_MAGIC = 0xD00DFEED
STOCK_GZIP_HEADER_FLG0 = struct.pack("<BBBBIBB", 0x1F, 0x8B, 0x08, 0x00, 0, 0x02, 0x03)


@dataclass
class BootImageInfo:
    total_size: int
    trimmed_dd_tail_bytes: int
    pagesz: int
    kernel_size: int
    kernel_addr: int
    ramdisk_size: int
    ramdisk_addr: int
    second_size: int
    second_addr: int
    tags_addr: int
    header_version: int
    os_version: int
    name: str
    cmdline: str
    header_id_sha1: str
    computed_sha1: str
    sha1_matches: bool
    kernel_offset: int
    ramdisk_offset: int
    end_aligned_offset: int
    zimage_end: int
    gzip_offset_in_kernel: int
    gzip_length: int
    dtb_offset_in_kernel: int
    dtb_size: int
    tail_nonzero_span: Optional[Tuple[int, int]]
    tail_nonzero_bytes: bytes


def _align(n: int, page: int) -> int:
    return ((n + page - 1) // page) * page


def sanitize_boot_image_bytes(raw: bytes) -> Tuple[bytes, int]:
    """Strip accidental adb-shell dd stderr text if appended past the 16 MiB partition."""
    if len(raw) > PARTITION_SIZE_16MIB and b"records in" in raw[PARTITION_SIZE_16MIB:]:
        return raw[:PARTITION_SIZE_16MIB], len(raw) - PARTITION_SIZE_16MIB
    return raw, 0


def compute_boot_sha1(kernel: bytes, ramdisk: bytes, second: bytes = b"") -> bytes:
    h = hashlib.sha1()
    h.update(kernel)
    h.update(struct.pack("<I", len(kernel)))
    h.update(ramdisk)
    h.update(struct.pack("<I", len(ramdisk)))
    h.update(second)
    h.update(struct.pack("<I", len(second)))
    return h.digest()


def inspect_boot_image(raw_data: bytes) -> BootImageInfo:
    img, trimmed = sanitize_boot_image_bytes(raw_data)
    if img[:8] != BOOT_MAGIC:
        raise ValueError(f"Invalid boot.img magic: {img[:8]!r}")

    (
        _magic,
        ksz,
        kaddr,
        rsz,
        raddr,
        ssz,
        saddr,
        tags,
        pagesz,
        hdr_ver,
        os_ver,
    ) = struct.unpack_from("<8sIIIIIIIIII", img, 0)
    if hdr_ver != 0:
        raise ValueError(f"Unsupported Android boot header version: {hdr_ver} (expected 0 for X1)")
    if pagesz < 2048 or (pagesz & (pagesz - 1)) != 0:
        raise ValueError(f"Invalid pagesz: {pagesz} (expected power-of-two >= 2048)")
    if kaddr != 0x80008000 or raddr != 0x84000000 or tags != 0x8E000000:
        raise ValueError(
            f"Unexpected MT6580 X1 boot addresses: kaddr={kaddr:#x} raddr={raddr:#x} tags={tags:#x}"
        )
    if rsz == 0:
        raise ValueError("Empty ramdisk in boot.img (expected valid X1 ramdisk)")
    name = img[48:64].split(b"\x00", 1)[0].decode("latin1")
    cmdline = img[64:576].split(b"\x00", 1)[0].decode("latin1")
    header_id = img[576:608]

    k_off = pagesz
    r_off = k_off + _align(ksz, pagesz)
    s_off = r_off + _align(rsz, pagesz)
    end_off = s_off + _align(ssz, pagesz)
    if ksz == 0 or end_off > len(img):
        raise ValueError(f"Truncated or invalid boot.img extents: end_off={end_off} > total={len(img)}")

    kbytes = img[k_off : k_off + ksz]
    rbytes = img[r_off : r_off + rsz]
    sbytes = img[s_off : s_off + ssz]
    computed = compute_boot_sha1(kbytes, rbytes, sbytes)

    if len(kbytes) < 0x30:
        raise ValueError("Kernel payload too small for ARM zImage header")
    zmagic, _zstart, zend = struct.unpack_from("<III", kbytes, 0x24)
    if zmagic != ZIMAGE_MAGIC:
        raise ValueError(f"Unexpected ARM zImage magic 0x{zmagic:08x}")
    if zend <= 0x30 or zend > ksz:
        raise ValueError(f"Invalid zImage end {zend:#x} for kernel_size={ksz:#x}")

    gz_off = kbytes.find(b"\x1f\x8b\x08", 0, zend)
    if gz_off < 0:
        raise ValueError("Could not locate gzip stream inside ARM zImage")
    d = zlib.decompressobj(16 + zlib.MAX_WBITS)
    decompressed = d.decompress(kbytes[gz_off:zend], 32 * 1024 * 1024 + 1)
    if len(decompressed) > 32 * 1024 * 1024:
        raise ValueError("Decompressed kernel exceeds 32 MiB safety cap")
    d.flush()
    if not d.eof:
        raise ValueError("Truncated gzip stream inside ARM zImage (EOF not reached)")
    gz_len = (zend - gz_off) - len(d.unused_data)

    dtb_off = zend
    dtb_size = ksz - zend
    if dtb_size < 8:
        raise ValueError(f"Missing appended FDT DTB in X1 zImage-dtb (dtb_size={dtb_size})")
    fdt_magic, fdt_totalsize = struct.unpack_from(">II", kbytes, dtb_off)
    if fdt_magic != FDT_MAGIC:
        raise ValueError(f"Expected FDT magic at kernel+{dtb_off:#x}, found 0x{fdt_magic:08x}")
    if fdt_totalsize < 8 or fdt_totalsize > dtb_size:
        raise ValueError(f"Invalid appended DTB size {fdt_totalsize} > available {dtb_size}")

    tail = img[end_off:]
    nz = [i for i, b in enumerate(tail) if b != 0]
    tail_span = None
    tail_bytes = b""
    if nz:
        a = end_off + nz[0]
        b = end_off + nz[-1] + 1
        tail_span = (a, b)
        tail_bytes = img[a:b]

    return BootImageInfo(
        total_size=len(img),
        trimmed_dd_tail_bytes=trimmed,
        pagesz=pagesz,
        kernel_size=ksz,
        kernel_addr=kaddr,
        ramdisk_size=rsz,
        ramdisk_addr=raddr,
        second_size=ssz,
        second_addr=saddr,
        tags_addr=tags,
        header_version=hdr_ver,
        os_version=os_ver,
        name=name,
        cmdline=cmdline,
        header_id_sha1=header_id[:20].hex(),
        computed_sha1=computed.hex(),
        sha1_matches=(header_id[:20] == computed),
        kernel_offset=k_off,
        ramdisk_offset=r_off,
        end_aligned_offset=end_off,
        zimage_end=zend,
        gzip_offset_in_kernel=gz_off,
        gzip_length=gz_len,
        dtb_offset_in_kernel=dtb_off,
        dtb_size=dtb_size,
        tail_nonzero_span=tail_span,
        tail_nonzero_bytes=tail_bytes,
    )


def extract_vmlinux(raw_boot_img: bytes) -> Tuple[bytes, BootImageInfo]:
    info = inspect_boot_image(raw_boot_img)
    img, _ = sanitize_boot_image_bytes(raw_boot_img)
    kbytes = img[info.kernel_offset : info.kernel_offset + info.kernel_size]
    gz_slice = kbytes[info.gzip_offset_in_kernel : info.gzip_offset_in_kernel + info.gzip_length]
    return gzip.decompress(gz_slice), info


def _find_7zz() -> Optional[str]:
    found = shutil.which("7zz") or shutil.which("7z")
    if found:
        return found
    local = Path.home() / ".local" / "bin" / "7zz"
    return str(local) if local.is_file() else None


def _compress_deflate_raw(data: bytes, use_7zz: bool = True) -> bytes:
    """Return a pure raw DEFLATE stream (final block) for data."""
    sevenz = _find_7zz() if use_7zz else None
    if sevenz and len(data) >= 4096:
        with tempfile.TemporaryDirectory() as td:
            in_p = Path(td) / "vmlinux"
            out_p = Path(td) / "vmlinux.gz"
            in_p.write_bytes(data)
            subprocess.check_call(
                [sevenz, "a", "-tgzip", "-mx=9", str(out_p), str(in_p)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            gz = out_p.read_bytes()
            idx = 10
            flg = gz[3]
            if flg & 0x04:
                xlen = struct.unpack_from("<H", gz, idx)[0]
                idx += 2 + xlen
            if flg & 0x08:
                idx = gz.index(0, idx) + 1
            if flg & 0x10:
                idx = gz.index(0, idx) + 1
            if flg & 0x02:
                idx += 2
            return gz[idx:-8]
    comp = zlib.compressobj(level=9, method=zlib.DEFLATED, wbits=-zlib.MAX_WBITS)
    return comp.compress(data) + comp.flush()


def _raw_stored_block(chunk: bytes) -> bytes:
    """Build a non-final RFC 1951 type-0 stored block (BFINAL=0, BTYPE=00)."""
    if len(chunk) > 65535:
        raise ValueError("Stored block chunk > 65535 bytes")
    n = len(chunk)
    return struct.pack("<BHH", 0x00, n, (~n) & 0xFFFF) + chunk


def verify_linux318_early_gunzip(gz_stream: bytes, expected_payload: bytes) -> None:
    """Verify gz_stream passes BOTH full gzip AND Linux 3.18 early raw-inflate-from-offset-10."""
    if len(gz_stream) < 18:
        raise RuntimeError("gzip stream too short")
    if gz_stream[:4] != b"\x1f\x8b\x08\x00":
        raise RuntimeError(f"gzip header must have FLG=0x00 for Linux 3.18 compatibility, got {gz_stream[:4].hex()}")
    # 1. Exact raw DEFLATE inflate starting strictly at byte 10 (Linux 3.18 __gunzip model)
    raw_dec = zlib.decompressobj(-zlib.MAX_WBITS)
    out_raw = raw_dec.decompress(gz_stream[10:-8]) + raw_dec.flush()
    if raw_dec.unused_data:
        raise RuntimeError(f"Unexpected trailing bytes after raw DEFLATE stream: {len(raw_dec.unused_data)}")
    if out_raw != expected_payload:
        raise RuntimeError("Raw offset-10 inflate payload mismatch")
    # 2. Verify CRC32 + ISIZE trailer
    crc, isize = struct.unpack("<II", gz_stream[-8:])
    if crc != (zlib.crc32(expected_payload) & 0xFFFFFFFF):
        raise RuntimeError("gzip CRC32 trailer mismatch")
    if isize != (len(expected_payload) & 0xFFFFFFFF):
        raise RuntimeError("gzip ISIZE trailer mismatch")
    # 3. Verify standard gzip wrapper decode
    if gzip.decompress(gz_stream) != expected_payload:
        raise RuntimeError("Standard gzip.decompress mismatch")


def build_fixed_size_gzip(vmlinux: bytes, target_size: int) -> bytes:
    """Build a Linux 3.18-compatible FLG=0x00 gzip stream of EXACTLY target_size bytes.

    Never uses FEXTRA/FNAME/FCOMMENT. Compresses the bulk payload ONCE (fast ~5s on 19 MB),
    then uses a tiny byte-aligned RFC 1951 prefix (k literal bytes in a stored block + Z_SYNC_FLUSH
    non-final block over the remaining head slice) to hit pad % 5 == 0 in <1 ms, and fills the
    remaining space with standard empty stored blocks (00 00 00 ff ff). Fails closed if no exact
    FLG=0x00 fit exists.
    """
    crc = zlib.crc32(vmlinux) & 0xFFFFFFFF
    isize = len(vmlinux) & 0xFFFFFFFF
    trailer = struct.pack("<II", crc, isize)
    use_7zz = _find_7zz() is not None and len(vmlinux) >= 4096

    # Fast path: try full compression with k=0 first (single compressor run)
    full_deflate = _compress_deflate_raw(vmlinux, use_7zz=use_7zz)
    pad0 = target_size - (10 + len(full_deflate) + 8)
    if pad0 >= 0 and (pad0 % 5) == 0:
        result = STOCK_GZIP_HEADER_FLG0 + (b"\x00\x00\x00\xff\xff" * (pad0 // 5)) + full_deflate + trailer
        verify_linux318_early_gunzip(result, vmlinux)
        return result

    # Split head (up to 4096 B) + bulk tail: compress bulk tail ONCE, then vary k in 0..64 on head (<1 ms!)
    split_at = min(len(vmlinux), 4096) if len(vmlinux) > 128 else len(vmlinux)
    head = vmlinux[:split_at]
    tail = vmlinux[split_at:]
    tail_deflate = _compress_deflate_raw(tail, use_7zz=use_7zz) if tail else b""

    for k in range(0, min(len(head), 64) + 1):
        prefix_block = _raw_stored_block(head[:k]) if k > 0 else b""
        rem_head = head[k:]
        if tail:
            if rem_head:
                c = zlib.compressobj(level=9, method=zlib.DEFLATED, wbits=-zlib.MAX_WBITS)
                mid_block = c.compress(rem_head) + c.flush(zlib.Z_SYNC_FLUSH)
            else:
                mid_block = b""
            stream = prefix_block + mid_block + tail_deflate
        else:
            c = zlib.compressobj(level=9, method=zlib.DEFLATED, wbits=-zlib.MAX_WBITS)
            stream = prefix_block + c.compress(rem_head) + c.flush()

        pad = target_size - (10 + len(stream) + 8)
        if pad >= 0 and (pad % 5) == 0:
            result = STOCK_GZIP_HEADER_FLG0 + (b"\x00\x00\x00\xff\xff" * (pad // 5)) + stream + trailer
            if len(result) != target_size:
                raise RuntimeError(f"Internal sizing mismatch: {len(result)} != {target_size}")
            verify_linux318_early_gunzip(result, vmlinux)
            return result

    raise ValueError(
        f"Cannot pack payload ({len(vmlinux)} B) into exact {target_size}-byte FLG=0x00 Linux 3.18 gzip slot"
    )


def repack_boot_image_with_patched_vmlinux(
    raw_stock_boot_img: bytes,
    patched_vmlinux: bytes,
    zero_known_256b_tail: bool = False,
) -> bytes:
    """Repack boot.img with patched vmlinux while keeping zImage/DTB/ramdisk geometry identical.

    Preserves trailing partition bytes by default; only zeroes an exact 256-byte tail at
    end_aligned_offset if zero_known_256b_tail=True is explicitly requested.
    """
    info = inspect_boot_image(raw_stock_boot_img)
    if not info.sha1_matches:
        raise ValueError("Refusing to repack a stock boot.img whose header SHA-1 does not match")
    if info.second_size != 0:
        raise ValueError(f"Unsupported non-zero second stage size ({info.second_size} B)")

    stock, _ = sanitize_boot_image_bytes(raw_stock_boot_img)
    if len(stock) != PARTITION_SIZE_16MIB:
        raise ValueError(f"Expected 16 MiB boot image, got {len(stock)} B")
    out = bytearray(stock)

    # 1. Build exact-size Linux 3.18 FLG=0x00 gzip payload
    new_gz = build_fixed_size_gzip(patched_vmlinux, info.gzip_length)

    # 2. Splice into exact piggy.gzip slot inside zImage (GOT + DTB untouched!)
    gz_abs_start = info.kernel_offset + info.gzip_offset_in_kernel
    gz_abs_end = gz_abs_start + info.gzip_length
    out[gz_abs_start:gz_abs_end] = new_gz

    # 3. Recompute Android v0 header SHA-1 ID (bytes 576..608)
    kbytes = bytes(out[info.kernel_offset : info.kernel_offset + info.kernel_size])
    rbytes = bytes(out[info.ramdisk_offset : info.ramdisk_offset + info.ramdisk_size])
    new_sha1 = compute_boot_sha1(kbytes, rbytes, b"")
    out[576:596] = new_sha1
    out[596:608] = b"\x00" * 12

    # 4. Only zero the exact known 256-byte tail right at end_aligned_offset when explicitly requested
    if zero_known_256b_tail and info.tail_nonzero_span is not None:
        a, b = info.tail_nonzero_span
        if a != info.end_aligned_offset or (b - a) != 256:
            raise ValueError(
                f"Refusing to strip unrecognized tail span 0x{a:x}..0x{b:x} "
                f"(expected exact 256 bytes at 0x{info.end_aligned_offset:x})"
            )
        out[a:b] = b"\x00" * 256

    result = bytes(out)
    rt_vml, rt_info = extract_vmlinux(result)
    if rt_vml != patched_vmlinux or not rt_info.sha1_matches:
        raise RuntimeError("Post-repack roundtrip verification failed")
    return result
