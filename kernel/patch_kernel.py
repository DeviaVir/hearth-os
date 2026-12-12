"""CLI tool: unpack wd-boot.img -> apply verified patches -> prove in Unicorn -> repack boot.img."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sys
import tempfile
from pathlib import Path

from kernel.bootimg import (
    extract_vmlinux,
    inspect_boot_image,
    repack_boot_image_with_patched_vmlinux,
)
from kernel.patches import (
    PATCH_SILENCE_SO6212D_SPAM,
    PATCH_WLAN_TSM_LOOP_FIX,
    apply_patches,
    verify_patches_applied,
)
from kernel.unicorn_verify import CmdNodeSpec, run_wlan_release_emulation


def _require(cond: bool, msg: str) -> None:
    if not cond:
        raise RuntimeError(msg)


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="HearthOS MT6580 boot.img kernel patcher & Unicorn verifier")
    ap.add_argument("--input", "-i", required=True, type=Path, help="Input stock wd-boot.img")
    ap.add_argument("--output", "-o", type=Path, help="Output patched boot.img (must differ from --input)")
    ap.add_argument("--silence-so6212d", action="store_true", help="Also NOP 10ms so6212d als_get_data printk spam")
    ap.add_argument("--inspect-only", action="store_true", help="Inspect boot.img header/tail and exit")
    args = ap.parse_args(argv)

    if args.output and args.input.resolve() == args.output.resolve():
        raise RuntimeError("Refusing to overwrite --input in place; specify a distinct --output path")
    if args.output and not (shutil.which("7zz") or shutil.which("7z")):
        raise RuntimeError("7-Zip ('7zz' or '7z') is required to fit the patched MT6580 kernel into the fixed zImage slot")

    raw = args.input.read_bytes()
    info = inspect_boot_image(raw)
    summary = {
        "input": str(args.input),
        "total_size": info.total_size,
        "trimmed_dd_tail_bytes": info.trimmed_dd_tail_bytes,
        "name": info.name,
        "cmdline": info.cmdline,
        "pagesz": info.pagesz,
        "kernel_size": info.kernel_size,
        "ramdisk_size": info.ramdisk_size,
        "zimage_end": hex(info.zimage_end),
        "gzip_offset_in_kernel": hex(info.gzip_offset_in_kernel),
        "gzip_length": info.gzip_length,
        "dtb_size": info.dtb_size,
        "header_sha1_matches": info.sha1_matches,
        "tail_nonzero_span": [hex(x) for x in info.tail_nonzero_span] if info.tail_nonzero_span else None,
        "tail_nonzero_len": len(info.tail_nonzero_bytes),
    }
    print(json.dumps(summary, indent=2))
    if args.inspect_only:
        return 0

    stock_vmlinux, _ = extract_vmlinux(raw)
    # 1. Prove bug exists on stock kernel in Unicorn (strict loop signature, not mere timeout!)
    stock_res = run_wlan_release_emulation(
        stock_vmlinux,
        [CmdNodeSpec(cid=0x41), CmdNodeSpec(cid=0x5F)],
        target_cid=0x5F,
        max_instructions=2000,
    )
    _require(
        stock_res.hit_infinite_loop
        and stock_res.loop_pc_0xc06aa530_hits > 100
        and stock_res.spin_lock_calls == 1
        and stock_res.spin_unlock_calls == 0
        and stock_res.queue_num_elem > 50,
        f"Failed to reproduce known stock infinite loop signature: {stock_res}",
    )
    print(
        f"[UNICORN STOCK] Reproduced infinite loop: hit_loop={stock_res.hit_infinite_loop}, "
        f"pc_0xc06aa530_hits={stock_res.loop_pc_0xc06aa530_hits}, corrupted_u4NumElem={stock_res.queue_num_elem}"
    )

    # 2. Apply patches
    patches = [PATCH_WLAN_TSM_LOOP_FIX]
    if args.silence_so6212d:
        patches.append(PATCH_SILENCE_SO6212D_SPAM)
    patched_vmlinux = apply_patches(stock_vmlinux, patches)
    _require(verify_patches_applied(patched_vmlinux, patches), "Patch verification failed")

    # 3. Prove fix on patched kernel across key cases (explicit RuntimeError checks, safe under python -O!)
    test_cases = [
        ("empty", []),
        ("single_match_cb", [CmdNodeSpec(cid=0x5F, has_callback=True, is_set_oid=False)]),
        ("single_match_oid", [CmdNodeSpec(cid=0x5F, has_callback=False, is_set_oid=True, seq_num=7)]),
        ("non_match_then_match", [CmdNodeSpec(cid=0x41), CmdNodeSpec(cid=0x5F, has_callback=True)]),
        ("multi_non_match", [CmdNodeSpec(cid=0x11), CmdNodeSpec(cid=0x22), CmdNodeSpec(cid=0x33)]),
        (
            "interleaved",
            [
                CmdNodeSpec(cid=0x10),
                CmdNodeSpec(cid=0x5F, has_callback=True),
                CmdNodeSpec(cid=0x20),
                CmdNodeSpec(cid=0x5F, has_callback=False, is_set_oid=True, seq_num=9),
                CmdNodeSpec(cid=0x30),
            ],
        ),
    ]
    for label, specs in test_cases:
        res = run_wlan_release_emulation(patched_vmlinux, specs, target_cid=0x5F)
        expected_rem = [s.cid for s in specs if s.cid != 0x5F]
        expected_freed = sum(1 for s in specs if s.cid == 0x5F)
        expected_cbs = sum(1 for s in specs if s.cid == 0x5F and s.has_callback)
        expected_oids = [s.seq_num for s in specs if s.cid == 0x5F and not s.has_callback and s.is_set_oid]
        _require(res.terminated and not res.hit_infinite_loop, f"{label} did not terminate")
        _require(res.remaining_cids == expected_rem, f"{label} remaining mismatch: {res.remaining_cids} != {expected_rem}")
        _require(res.queue_num_elem == len(expected_rem), f"{label} u4NumElem mismatch")
        _require(len(res.freed_nodes) == expected_freed, f"{label} freed count mismatch")
        _require(len(res.callback_nodes) == expected_cbs, f"{label} callback count mismatch")
        _require(res.oid_complete_nodes == expected_oids, f"{label} OID seq mismatch: {res.oid_complete_nodes} != {expected_oids}")
        _require(
            res.spin_lock_calls == 1 and res.spin_unlock_calls == 1 and res.lock_flags_matched,
            f"{label} spinlock imbalance",
        )
        _require(res.tail_next_is_null and res.callee_regs_preserved, f"{label} tail/register invariant failed")
        print(
            f"[UNICORN PATCHED:{label}] PASS instructions={res.instruction_count} "
            f"remaining={res.remaining_cids} freed={len(res.freed_nodes)} lock_balanced=True"
        )

    # 4. Repack, roundtrip-verify, and write atomically (fsync + os.replace)
    if args.output:
        repacked = repack_boot_image_with_patched_vmlinux(raw, patched_vmlinux, zero_known_256b_tail=False)
        rt_vmlinux, rt_info = extract_vmlinux(repacked)
        _require(rt_vmlinux == patched_vmlinux, "Roundtrip decompressed vmlinux mismatch!")
        _require(rt_info.sha1_matches, "Repacked boot.img header SHA-1 mismatch!")
        _require(len(repacked) == 16 * 1024 * 1024, "Repacked boot.img must be exact 16 MiB")

        args.output.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp_name = tempfile.mkstemp(prefix=".hearth-boot-", suffix=".tmp", dir=str(args.output.parent))
        tmp_path = Path(tmp_name)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(repacked)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_path, args.output)
        except Exception:
            if tmp_path.exists():
                tmp_path.unlink()
            raise
        sha = hashlib.sha256(repacked).hexdigest()
        print(f"[REPACK] Wrote {args.output} ({len(repacked)} bytes, sha256={sha})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
