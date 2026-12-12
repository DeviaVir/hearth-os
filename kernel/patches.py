"""Verified binary kernel patches for Shelly Wall Display Gen 1 (MT6580 Linux 3.18.35+).

Distributes ONLY patch specifications (offsets + expected/patched instruction bytes).
No copyrighted vendor binaries are stored in this repository.
"""

from __future__ import annotations

import hashlib
from dataclasses import dataclass
from typing import Dict, List


VMLINUX_VA_BASE = 0xC0008000
EXPECTED_VMLINUX_SIZE = 18_954_716
EXPECTED_STOCK_VMLINUX_SHA256 = "d6dca25b008769f3b60a53aee995b7a73788f40b6a661d233b00997cab341ef0"


@dataclass(frozen=True)
class KernelPatch:
    name: str
    description: str
    va: int
    expected_bytes: bytes
    patched_bytes: bytes
    required: bool = True

    @property
    def file_offset(self) -> int:
        return self.va - VMLINUX_VA_BASE


PATCH_WLAN_TSM_LOOP_FIX = KernelPatch(
    name="wlan_release_pending_cmd_loop_fix",
    description=(
        "Fix 13-instruction infinite loop in wlanReleasePendingCmdById() else-branch "
        "by jumping to loop-advance block 0xc06aa580 (prevents 30s MT6580 WDT reboot on 802.11k TSM timeouts)"
    ),
    va=0xC06AA550,
    expected_bytes=bytes.fromhex("2930d4e5070053e1f2ffff1a"),
    patched_bytes=bytes.fromhex("0a0000ea00f020e300f020e3"),
    required=True,
)

PATCH_SILENCE_SO6212D_SPAM = KernelPatch(
    name="silence_so6212d_als_printk",
    description="NOP out 10ms printk spam in so6212d als_get_data() at 0xc044e030",
    va=0xC044E030,
    expected_bytes=bytes.fromhex("fafc1beb"),
    patched_bytes=bytes.fromhex("00f020e3"),
    required=False,
)

ALL_PATCHES: Dict[str, KernelPatch] = {
    PATCH_WLAN_TSM_LOOP_FIX.name: PATCH_WLAN_TSM_LOOP_FIX,
    PATCH_SILENCE_SO6212D_SPAM.name: PATCH_SILENCE_SO6212D_SPAM,
}


def apply_patches(
    vmlinux: bytes,
    patches: List[KernelPatch],
    verify_stock_sha256: bool = True,
) -> bytes:
    """Validate exact stock kernel SHA-256 and expected bytes at every patch site before patching."""
    if len(vmlinux) != EXPECTED_VMLINUX_SIZE:
        raise ValueError(
            f"Unexpected vmlinux size {len(vmlinux)} (expected {EXPECTED_VMLINUX_SIZE} for SAWD-0A1XX10EU1 Linux 3.18.35+)"
        )
    if verify_stock_sha256:
        actual_sha = hashlib.sha256(vmlinux).hexdigest()
        if actual_sha != EXPECTED_STOCK_VMLINUX_SHA256:
            raise ValueError(
                f"Stock vmlinux SHA-256 mismatch: expected {EXPECTED_STOCK_VMLINUX_SHA256}, got {actual_sha}. "
                "Refusing to patch an unrecognized kernel build."
            )
    buf = bytearray(vmlinux)
    for p in patches:
        off = p.file_offset
        end = off + len(p.expected_bytes)
        actual = bytes(buf[off:end])
        if actual != p.expected_bytes:
            if actual == p.patched_bytes:
                raise ValueError(f"Patch {p.name!r} appears already applied at 0x{p.va:08x}")
            raise ValueError(
                f"Byte mismatch for patch {p.name!r} at VA 0x{p.va:08x} (offset 0x{off:x}): "
                f"expected {p.expected_bytes.hex()}, got {actual.hex()}"
            )
        if len(p.patched_bytes) != len(p.expected_bytes):
            raise ValueError(f"Patch {p.name!r} length mismatch")
        buf[off:end] = p.patched_bytes
    return bytes(buf)


def verify_patches_applied(vmlinux: bytes, patches: List[KernelPatch]) -> bool:
    for p in patches:
        off = p.file_offset
        if vmlinux[off : off + len(p.patched_bytes)] != p.patched_bytes:
            return False
    return True
