"""Phase 1 boot.img forensic inspection and Linux 3.18 FLG=0x00 zero-FEXTRA repack tests."""

from pathlib import Path
import hashlib
import subprocess
import zlib
import pytest

from kernel.bootimg import (
    PARTITION_SIZE_16MIB,
    build_fixed_size_gzip,
    extract_vmlinux,
    inspect_boot_image,
    repack_boot_image_with_patched_vmlinux,
    verify_linux318_early_gunzip,
)
from kernel.patches import (
    EXPECTED_STOCK_VMLINUX_SHA256,
    EXPECTED_VMLINUX_SIZE,
    PATCH_SILENCE_SO6212D_SPAM,
    PATCH_WLAN_TSM_LOOP_FIX,
    apply_patches,
)

BOOT_PATH = Path(__file__).resolve().parent.parent / "captures" / "artifacts" / "wd-boot.img"
VMLINUX_PATH = Path(__file__).resolve().parent.parent / "captures" / "artifacts" / "wd-vmlinux.bin"


def test_fixed_size_gzip_linux318_flg0_across_50_padding_residues():
    """Regression test for C1/C4: EVERY generated stream must have FLG=0x00 and raw-inflate from byte 10."""
    payload = (b"HearthOS-Linux-3.18-early-gunzip-test-" * 80) + bytes(range(256))
    c = zlib.compressobj(9, zlib.DEFLATED, -zlib.MAX_WBITS)
    base_len = len(c.compress(payload) + c.flush())
    for extra in range(20, 70):
        target = 10 + base_len + 8 + extra
        gz = build_fixed_size_gzip(payload, target)
        assert len(gz) == target
        assert gz[:4] == b"\x1f\x8b\x08\x00"  # FLG=0x00, ZERO FEXTRA!
        verify_linux318_early_gunzip(gz, payload)


def test_apply_patches_rejects_unrecognized_kernel_sha256():
    """Regression test for H1: synthetic kernel with matching 12 bytes but wrong SHA-256 MUST fail."""
    fake = bytearray(EXPECTED_VMLINUX_SIZE)
    off = PATCH_WLAN_TSM_LOOP_FIX.file_offset
    fake[off : off + len(PATCH_WLAN_TSM_LOOP_FIX.expected_bytes)] = PATCH_WLAN_TSM_LOOP_FIX.expected_bytes
    with pytest.raises(ValueError, match="SHA-256 mismatch"):
        apply_patches(bytes(fake), [PATCH_WLAN_TSM_LOOP_FIX], verify_stock_sha256=True)


@pytest.mark.skipif(not BOOT_PATH.exists(), reason="captures/artifacts/wd-boot.img not present")
def test_boot_image_forensic_layout_and_repack_roundtrip():
    raw = BOOT_PATH.read_bytes()
    info = inspect_boot_image(raw)
    assert info.total_size == PARTITION_SIZE_16MIB
    assert info.trimmed_dd_tail_bytes == 96
    assert info.pagesz == 2048
    assert info.name == "vXD10000M"
    assert info.sha1_matches is True
    assert info.zimage_end == 0x6BD010
    assert info.gzip_offset_in_kernel == 0x47B8
    assert info.gzip_length == 7047199
    assert info.dtb_size == 1145957
    assert info.tail_nonzero_span == (0x99D800, 0x99D900)
    assert len(info.tail_nonzero_bytes) == 256

    vml, _ = extract_vmlinux(raw)
    if VMLINUX_PATH.exists():
        assert vml == VMLINUX_PATH.read_bytes()
    assert hashlib.sha256(vml).hexdigest() == EXPECTED_STOCK_VMLINUX_SHA256

    patched_vml = apply_patches(vml, [PATCH_WLAN_TSM_LOOP_FIX, PATCH_SILENCE_SO6212D_SPAM])
    repacked = repack_boot_image_with_patched_vmlinux(raw, patched_vml, zero_known_256b_tail=False)
    assert len(repacked) == PARTITION_SIZE_16MIB

    rt_info = inspect_boot_image(repacked)
    assert rt_info.sha1_matches is True
    # Tail preserved by default (C3 regression test)
    assert rt_info.tail_nonzero_span == (0x99D800, 0x99D900)
    assert rt_info.zimage_end == info.zimage_end
    assert rt_info.gzip_length == info.gzip_length
    assert rt_info.dtb_size == info.dtb_size

    stock_clean = raw[:PARTITION_SIZE_16MIB]
    dtb_start = info.kernel_offset + info.dtb_offset_in_kernel
    assert repacked[dtb_start : dtb_start + info.dtb_size] == stock_clean[dtb_start : dtb_start + info.dtb_size]
    assert repacked[info.ramdisk_offset : info.ramdisk_offset + info.ramdisk_size] == stock_clean[info.ramdisk_offset : info.ramdisk_offset + info.ramdisk_size]

    # Verify BOTH Linux 3.18 FLG=0x00 offset-10 raw inflate AND GNU gzip -t
    gz_abs = info.kernel_offset + info.gzip_offset_in_kernel
    gz_slot = repacked[gz_abs : gz_abs + info.gzip_length]
    verify_linux318_early_gunzip(gz_slot, patched_vml)
    proc = subprocess.run(["gzip", "-t"], input=gz_slot, capture_output=True)
    assert proc.returncode == 0, proc.stderr

    rt_vml, _ = extract_vmlinux(repacked)
    assert rt_vml == patched_vml

    # Execute the ACTUAL ARMv7 zImage decompress_kernel() (0x0a08) in Unicorn against repacked zImage!
    from unicorn import Uc, UC_ARCH_ARM, UC_MODE_ARM
    from unicorn.arm_const import (
        UC_ARM_REG_LR,
        UC_ARM_REG_R0,
        UC_ARM_REG_R1,
        UC_ARM_REG_R2,
        UC_ARM_REG_R3,
        UC_ARM_REG_SP,
    )

    zimage = repacked[info.kernel_offset : info.kernel_offset + info.zimage_end]
    mu = Uc(UC_ARCH_ARM, UC_MODE_ARM)
    mu.mem_map(0x00000000, 16 * 1024 * 1024)
    mu.mem_map(0x02000000, 1 * 1024 * 1024)
    mu.mem_map(0x10000000, 24 * 1024 * 1024)
    mu.mem_write(0x00000000, zimage)
    ret_addr = 0x0000020C
    mu.reg_write(UC_ARM_REG_R0, 0x10000000)
    mu.reg_write(UC_ARM_REG_R1, 0x02010000)
    mu.reg_write(UC_ARM_REG_R2, 0x02020000)
    mu.reg_write(UC_ARM_REG_R3, 0)
    mu.reg_write(UC_ARM_REG_SP, 0x0200FF00)
    mu.reg_write(UC_ARM_REG_LR, ret_addr)
    mu.emu_start(0x00000A08, ret_addr)
    assert mu.reg_read(UC_ARM_REG_R0) == 0
    assert bytes(mu.mem_read(0x10000000, len(patched_vml))) == patched_vml
