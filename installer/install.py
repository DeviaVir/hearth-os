#!/usr/bin/env python3
"""HearthOS Safe Installer, Immutable Backup & Rollback CLI for Shelly Wall Display Gen 1 (X1).

Zero third-party Python dependencies — runs out of the box on Umbrel (Python 3.13 arm64 + openssl)
or any Linux/macOS host without requiring native `adb`.

Safety invariants (Pass-3 hardened):
  1. Exclusive per-backup-dir flock lock prevents concurrent runs (M33).
  2. Verifies bundle Ed25519 signature against PINNED_RELEASE_PUBKEY_HEX (or --pubkey-hex),
     verifies on-device APK SHA-256 BEFORE pm install (H14), and binds signed digests directly
     into every flash & readback check.
  3. Staging directories under /data/local/tmp/hearth-<run_id> are created under the ADB sync
     shell UID with mode 0700 (H13 — works cleanly on non-root adbd and keeps configs private!).
  4. Config merge strictly distinguishes absent vs unreadable/corrupt config.json (C4: aborts on
     any read/JSON error rather than overwriting!) and clears endpoint-bound credentials when
     hueBridgeIp or mqttHost changes (H22).
  5. Strict app-UID readiness gate (C3 / Mythos H3): deletes stale boot_healthy before launch,
     NEVER lets boot_healthy override a negative /api/health response, ALWAYS returns ready=False
     on timeout, requires exact version + version_code + ready==True + actuator_fault==False +
     control_ticks>=1 + last_tick_age_sec<=15, and rolls back (force-stop + disable HearthOS)
     on failure so two controllers NEVER fight over one relay (H15 / Mythos H4)!
  6. Fail-closed structured bootloader gate (C5 / H16 / Mythos H5): --override-lk-gate ONLY
     overrides 'indeterminate' (NEVER 'locked' or 'contradictory'); rejects serial=='unknown' on
     every partition write; validates flash eligibility + base_stock_sha256 BEFORE modifying
     userspace; aborts --restore-kernel if live partition read fails!
"""

from __future__ import annotations

import argparse
import contextlib
import fcntl
import hashlib
import json
import os
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from typing import Dict, Iterator, List, Optional, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from adb_client import AdbClient  # noqa: E402

PART_BASE = "/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name"
REQUIRED_BACKUP_PARTITIONS = ("boot", "recovery", "lk", "seccfg", "para")
EXPECTED_DEVICE = "k400_mt6580_32_n"
EXPECTED_KERNEL_SUBSTR = "3.18.35+"
EXPECTED_ARCH_SUBSTR = "armv7l"
EXPECTED_BOOT_SIZE = 16 * 1024 * 1024
STOCK_STARGATE_PKG = "cloud.shelly.stargate"
HEARTH_PKG = "org.hearthos.panel"
PINNED_RELEASE_PUBKEY_HEX = "7cfc03e92ce5981ad88f867e88f1463bf90064123dedce7e1ed5f899c224685c"
# Audited MT6580 X1 LK builds proven via full Thumb-2 disassembly (0x81e1dcac->0x81e1dce0->0x81e1dcb2,
# 0x81e032fe->0x81e03302, 0x81e0bd9c=mtk_wdt_restart) to never halt boot on boot.img verification fail.
AUDITED_NON_ENFORCING_LK_SHA256 = frozenset({
    "dd39e116d875ab65c697680102bfac08980008c8d63b11fc47a091d9e06e4381",
})
DEBLOAT_STATE_FILE = "/data/local/tmp/hearthos-debloated.list"
# Strictly curated phone/tablet/MTK bloat packages unused on a dedicated wall display.
# Verified against Shelly X1 captured logcat (Email, Calendar, DeskClock, Browser, MTK loggers, etc.).
DEBLOAT_CANDIDATE_PACKAGES = (
    "com.android.email",
    "com.android.exchange",
    "com.android.calendar",
    "com.android.providers.calendar",
    "com.android.deskclock",
    "com.android.browser",
    "com.mediatek.browser",
    "com.android.music",
    "com.android.gallery3d",
    "com.android.quicksearchbox",
    "com.android.contacts",
    "com.android.providers.contacts",
    "com.android.dialer",
    "com.android.mms",
    "com.android.messaging",
    "com.android.printspooler",
    "com.android.dreams.basic",
    "com.android.dreams.phototable",
    "com.android.wallpaper.livepicker",
    "com.android.wallpapercropper",
    "com.android.calllogbackup",
    "com.android.cellbroadcastreceiver",
    "com.android.emergency",
    "com.android.carrierconfig",
    "com.android.calculator2",
    "com.android.soundrecorder",
    "com.android.camera2",
    "com.mediatek.camera",
    "com.mediatek.filemanager",
    "com.mediatek.fmradio",
    "com.mediatek.mtklogger",
    "com.mediatek.calendarimporter",
    "com.mediatek.datatransfer",
    "com.mediatek.videoplayer",
    "com.mediatek.voicecommand",
    "com.mediatek.voiceunlock",
    "com.android.stk",
)
# Hard safety guard: NEVER disable core Android/Wi-Fi/Bluetooth/Settings/Installer/HearthOS packages.
PROTECTED_PACKAGES = frozenset({
    "android",
    "com.android.systemui",
    "com.android.settings",
    "com.android.bluetooth",
    "com.android.packageinstaller",
    "com.android.providers.settings",
    "com.android.keychain",
    "com.android.certinstaller",
    "com.android.inputmethod.latin",
    "com.android.location.fused",
    "com.android.webview",
    HEARTH_PKG,
    STOCK_STARGATE_PKG,
})
DEBLOAT_UNUSED_DAEMONS = ("mdlogger", "emdlogger1", "stp_dump", "mnld")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


@contextlib.contextmanager
def _exclusive_operation_lock(lock_dir: Path) -> Iterator[None]:
    lock_dir.mkdir(parents=True, exist_ok=True)
    lock_path = lock_dir / ".hearth-install.lock"
    fd = os.open(str(lock_path), os.O_CREAT | os.O_RDWR, 0o600)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError(f"Another HearthOS installer process already holds lock {lock_path}")
        yield
    finally:
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)


def verify_ed25519_with_openssl(pub_hex: str, message: bytes, sig_hex: str) -> bool:
    openssl_bin = shutil.which("openssl")
    if not openssl_bin:
        return False
    pub_raw = bytes.fromhex(pub_hex.strip())
    sig_raw = bytes.fromhex(sig_hex.strip())
    if len(pub_raw) != 32 or len(sig_raw) != 64:
        return False
    spki_der = bytes.fromhex("302a300506032b6570032100") + pub_raw
    with tempfile.TemporaryDirectory() as td:
        pub_p = Path(td) / "pub.der"
        msg_p = Path(td) / "msg.bin"
        sig_p = Path(td) / "sig.bin"
        pub_p.write_bytes(spki_der)
        msg_p.write_bytes(message)
        sig_p.write_bytes(sig_raw)
        proc = subprocess.run(
            [
                openssl_bin,
                "pkeyutl",
                "-verify",
                "-pubin",
                "-keyform",
                "DER",
                "-inkey",
                str(pub_p),
                "-rawin",
                "-in",
                str(msg_p),
                "-sigfile",
                str(sig_p),
            ],
            capture_output=True,
            text=True,
        )
        return proc.returncode == 0 and "Verified Successfully" in proc.stdout


def verify_bundle(bundle_dir: Path, pinned_pubkey_hex: Optional[str] = None) -> Tuple[dict, Path, Optional[Path]]:
    manifest_path = bundle_dir / "manifest.json"
    if not manifest_path.exists():
        raise FileNotFoundError(f"Bundle missing manifest.json in {bundle_dir}")

    pub_hex = (pinned_pubkey_hex or PINNED_RELEASE_PUBKEY_HEX).strip()
    env = json.loads(manifest_path.read_text(encoding="utf-8"))
    payload_str = env["payload"]
    sig_hex = env["signature_ed25519_hex"]
    if not verify_ed25519_with_openssl(pub_hex, payload_str.encode("utf-8"), sig_hex):
        raise RuntimeError("Ed25519 signature verification FAILED against trusted release key!")

    payload = json.loads(payload_str)
    if payload.get("hardware") != "SAWD-0A1XX10EU1" or payload.get("board") != EXPECTED_DEVICE:
        raise RuntimeError(f"Manifest targets wrong hardware: {payload.get('hardware')} / {payload.get('board')}")

    apk_info = payload["apk"]
    apk_path = bundle_dir / apk_info["filename"]
    if not apk_path.exists():
        raise FileNotFoundError(f"Missing APK in bundle: {apk_path}")
    actual_apk_sha = sha256_file(apk_path)
    if actual_apk_sha != apk_info["sha256"]:
        raise RuntimeError(f"APK SHA-256 mismatch: expected {apk_info['sha256']}, got {actual_apk_sha}")

    boot_path: Optional[Path] = None
    if "boot_image" in payload:
        b_info = payload["boot_image"]
        candidate = bundle_dir / b_info["filename"]
        if candidate.exists():
            actual_boot_sha = sha256_file(candidate)
            if actual_boot_sha != b_info["sha256"]:
                raise RuntimeError(f"Boot image SHA-256 mismatch: expected {b_info['sha256']}, got {actual_boot_sha}")
            if candidate.stat().st_size != EXPECTED_BOOT_SIZE:
                raise RuntimeError(f"Boot image size must be exact {EXPECTED_BOOT_SIZE} bytes")
            boot_path = candidate
    return payload, apk_path, boot_path


def _parse_cmdline_kv_multi(cmdline: str) -> Dict[str, List[str]]:
    out: Dict[str, List[str]] = {}
    for tok in cmdline.split():
        if "=" in tok:
            k, v = tok.split("=", 1)
            out.setdefault(k.strip(), []).append(v.strip().lower())
    return out


def evaluate_bootloader_safety_status(props: Dict[str, str], cmdline: str) -> Tuple[str, str]:
    """Structured fail-closed gate returning (state, reason): 'unlocked'|'locked'|'contradictory'|'indeterminate'."""
    kv_multi = _parse_cmdline_kv_multi(cmdline)
    vb_cmds = set(kv_multi.get("androidboot.verifiedbootstate", []))
    lock_cmds = set(kv_multi.get("androidboot.flash.locked", []))

    if len(vb_cmds) > 1:
        return "contradictory", f"Contradictory duplicate cmdline verifiedbootstate values: {sorted(vb_cmds)}"
    if len(lock_cmds) > 1:
        return "contradictory", f"Contradictory duplicate cmdline flash.locked values: {sorted(lock_cmds)}"

    vb_prop = props.get("ro.boot.verifiedbootstate", "").strip().lower()
    vb_cmd = next(iter(vb_cmds), "")
    lock_prop = props.get("ro.boot.flash.locked", "").strip().lower()
    lock_cmd = next(iter(lock_cmds), "")

    if lock_prop == "1" or lock_cmd == "1":
        return "locked", f"Bootloader locked (flash.locked prop={lock_prop!r} cmd={lock_cmd!r})"
    if vb_prop in ("green", "yellow", "red") or vb_cmd in ("green", "yellow", "red"):
        return "locked", f"Verified boot active/enforcing (prop={vb_prop!r} cmd={vb_cmd!r})"
    if vb_prop and vb_cmd and vb_prop != vb_cmd:
        return "contradictory", f"Contradictory verifiedbootstate (prop={vb_prop!r} vs cmd={vb_cmd!r})"
    if lock_prop and lock_cmd and lock_prop != lock_cmd:
        return "contradictory", f"Contradictory flash.locked (prop={lock_prop!r} vs cmd={lock_cmd!r})"

    vb = vb_prop or vb_cmd
    locked = lock_prop or lock_cmd
    if vb == "orange" and locked == "0":
        return "unlocked", "Bootloader explicitly reports unlocked (verifiedbootstate=orange, flash.locked=0)"

    return "indeterminate", (
        f"Indeterminate MT6580 LK boot-auth state (verifiedbootstate={vb!r}, flash.locked={locked!r}); "
        "kernel flash blocked fail-closed until lk.img & seccfg.img are verified"
    )


def evaluate_bootloader_safety(props: Dict[str, str], cmdline: str) -> Tuple[bool, str]:
    state, reason = evaluate_bootloader_safety_status(props, cmdline)
    return (state == "unlocked"), reason


def run_preflight(adb: AdbClient) -> dict:
    rc_id, id_out = adb.su_shell("id")
    if rc_id != 0 or "uid=0" not in id_out:
        raise RuntimeError(f"Root shell via su failed (rc={rc_id}): {id_out.strip()}")

    props_to_read = (
        "ro.product.device",
        "ro.serialno",
        "ro.build.fingerprint",
        "ro.boot.verifiedbootstate",
        "ro.boot.flash.locked",
        "ro.boot.veritymode",
        "ro.oem_unlock_supported",
        "ro.debuggable",
    )
    props: Dict[str, str] = {}
    for k in props_to_read:
        rc_p, val = adb.shell(f"getprop {k}")
        if rc_p != 0:
            raise RuntimeError(f"getprop {k} failed (rc={rc_p})")
        props[k] = val.strip()

    rc_u, uname = adb.shell("uname -a")
    rc_c, cmdline = adb.su_shell("cat /proc/cmdline")
    rc_b, boot_link = adb.su_shell(f"test -b {PART_BASE}/boot && ls -l {PART_BASE}/boot")
    if rc_u != 0 or rc_c != 0 or rc_b != 0:
        raise RuntimeError(f"Mandatory preflight probe failed (uname={rc_u}, cmdline={rc_c}, boot_block={rc_b})")

    device = props.get("ro.product.device", "")
    if device.lower() != EXPECTED_DEVICE.lower():
        raise RuntimeError(f"Wrong target device: expected {EXPECTED_DEVICE!r}, got {device!r}")
    if EXPECTED_KERNEL_SUBSTR not in uname or EXPECTED_ARCH_SUBSTR not in uname:
        raise RuntimeError(f"Unexpected kernel/arch in uname: {uname.strip()!r}")

    gate_state, safety_reason = evaluate_bootloader_safety_status(props, cmdline.strip())
    return {
        "device": device.lower(),
        "device_raw": device,
        "serial": props.get("ro.serialno", "") or "unknown",
        "uname": uname.strip(),
        "cmdline": cmdline.strip(),
        "props": props,
        "boot_partition_link": boot_link.strip(),
        "kernel_flash_gate_state": gate_state,
        "kernel_flash_safe": gate_state == "unlocked",
        "kernel_flash_reason": safety_reason,
    }


def validate_baseline_backup(backup_dir: Path, preflight: dict) -> dict:
    baseline_dir = backup_dir / "stock-original"
    mf_path = baseline_dir / "backup-manifest.json"
    if not mf_path.exists():
        raise FileNotFoundError(f"Immutable stock baseline manifest missing in {baseline_dir}")
    mf = json.loads(mf_path.read_text(encoding="utf-8"))
    if not mf.get("is_immutable_baseline"):
        raise RuntimeError("Baseline manifest is not marked is_immutable_baseline=true")
    if str(mf.get("device", "")).lower() != str(preflight["device"]).lower() or mf.get("serial") != preflight["serial"]:
        raise RuntimeError(
            f"Baseline backup device mismatch: backup=({mf.get('device')},{mf.get('serial')}) "
            f"connected=({preflight['device']},{preflight['serial']})"
        )
    parts = mf.get("partitions", {})
    for part in REQUIRED_BACKUP_PARTITIONS:
        pmeta = parts.get(part)
        if not pmeta or pmeta.get("file") != f"{part}.img":
            raise RuntimeError(f"Baseline manifest missing or invalid metadata for {part!r}")
        pfile = baseline_dir / pmeta["file"]
        if not pfile.exists() or pfile.stat().st_size != pmeta.get("size"):
            raise RuntimeError(f"Baseline partition missing or size mismatch: {pfile}")
        if part == "boot" and pfile.stat().st_size != EXPECTED_BOOT_SIZE:
            raise RuntimeError(f"Baseline boot.img size mismatch: {pfile.stat().st_size}")
        if sha256_file(pfile) != pmeta["sha256"]:
            raise RuntimeError(f"Baseline partition corrupted on disk: {pfile}")
    return mf


def _is_hex64(val: str) -> bool:
    s = (val or "").strip().lower()
    return len(s) == 64 and all(c in "0123456789abcdef" for c in s)


def _device_checksum(adb: AdbClient, remote_path: str) -> Tuple[str, str]:
    """Compute on-device file digest using whichever tool Android 7.0 toybox/toolbox ships (sha256/sha1/md5)."""
    probes = (
        ("sha256", 64, f"(sha256sum {remote_path} 2>/dev/null || toybox sha256sum {remote_path} 2>/dev/null)"),
        ("sha1", 40, f"(sha1sum {remote_path} 2>/dev/null || toybox sha1sum {remote_path} 2>/dev/null)"),
        ("md5", 32, f"(md5sum {remote_path} 2>/dev/null || toybox md5sum {remote_path} 2>/dev/null)"),
    )
    last_err = ""
    for alg, hex_len, cmd in probes:
        rc, out = adb.su_shell(cmd)
        if rc == 0 and out.strip():
            digest = out.strip().split()[0].lower()
            if len(digest) == hex_len and all(c in "0123456789abcdef" for c in digest):
                return alg, digest
        last_err = f"{alg}(rc={rc}): {out.strip()}"
    raise RuntimeError(f"On-device checksum tool unavailable/failed for {remote_path} ({last_err})")


def _verify_device_file_matches_bytes(adb: AdbClient, remote_path: str, data: bytes, label: str) -> str:
    alg, dev_digest = _device_checksum(adb, remote_path)
    expected = hashlib.new(alg, data).hexdigest()
    if dev_digest != expected:
        raise RuntimeError(f"{label} {alg} mismatch on device: expected={expected} actual={dev_digest}")
    return alg


def _read_live_boot_sha256(adb: AdbClient, run_id: str) -> str:
    """Read live mmcblk0p7 to private shell staging and return its verified SHA-256 (works without on-device sha256sum!)."""
    remote_dir = f"/data/local/tmp/hearth-chk-{run_id}"
    rc_mk, _ = adb.shell(f"mkdir -p {remote_dir} && chmod 0700 {remote_dir}")
    if rc_mk != 0:
        raise RuntimeError(f"Failed creating check staging dir {remote_dir}")
    tmp_boot = f"{remote_dir}/live-boot.img"
    try:
        rc, out = adb.su_shell(
            f"test -b {PART_BASE}/boot && dd if={PART_BASE}/boot of={tmp_boot} bs=65536 && "
            f"(chown shell:shell {tmp_boot} 2>/dev/null || chmod 0640 {tmp_boot})",
            timeout=120.0,
        )
        if rc != 0:
            raise RuntimeError(f"Failed reading live boot partition (rc={rc}): {out.strip()}")
        alg, dev_digest = _device_checksum(adb, tmp_boot)
        if alg == "sha256":
            return dev_digest
        # Android 7.0 without sha256sum: pull live boot image & compute full SHA-256 on host (verified against dev digest!)
        raw = adb.pull_bytes(tmp_boot, max_bytes=EXPECTED_BOOT_SIZE)
        if len(raw) != EXPECTED_BOOT_SIZE:
            raise RuntimeError(f"Live boot partition pull size mismatch: {len(raw)} != {EXPECTED_BOOT_SIZE}")
        if hashlib.new(alg, raw).hexdigest() != dev_digest:
            raise RuntimeError(f"Live boot transfer {alg} mismatch during pull")
        return sha256_bytes(raw)
    finally:
        adb.su_shell(f"rm -rf {remote_dir}")


def backup_device(adb: AdbClient, backup_dir: Path, preflight: dict, run_id: str) -> dict:
    baseline_dir = backup_dir / "stock-original"
    if (baseline_dir / "backup-manifest.json").exists():
        validate_baseline_backup(backup_dir, preflight)
        target_dir = backup_dir / f"snapshot-{time.strftime('%Y%m%dT%H%M%SZ', time.gmtime())}-{run_id[:6]}"
        is_baseline = False
    else:
        target_dir = baseline_dir
        is_baseline = True

    stage_dir = target_dir.parent / f"{target_dir.name}.staging-{run_id[:6]}"
    stage_dir.mkdir(parents=True, exist_ok=True)
    # H13: Create staging directory under ADB sync shell UID with 0700!
    remote_dir = f"/data/local/tmp/hearth-bak-{run_id}"
    rc_mk, _ = adb.shell(f"mkdir -p {remote_dir} && chmod 0700 {remote_dir}")
    if rc_mk != 0:
        raise RuntimeError(f"Failed creating remote staging dir {remote_dir}")

    parts_meta: Dict[str, dict] = {}
    try:
        for part in REQUIRED_BACKUP_PARTITIONS:
            dev_path = f"{PART_BASE}/{part}"
            tmp_remote = f"{remote_dir}/bak-{part}.img"
            rc, out = adb.su_shell(
                f"test -b {dev_path} && dd if={dev_path} of={tmp_remote} bs=65536 && "
                f"(chown shell:shell {tmp_remote} 2>/dev/null || chmod 0640 {tmp_remote})",
                timeout=120.0,
            )
            if rc != 0:
                raise RuntimeError(f"Mandatory partition backup failed for {part} (rc={rc}): {out.strip()}")

            dev_alg, dev_digest = _device_checksum(adb, tmp_remote)
            raw = adb.pull_bytes(tmp_remote)
            adb.su_shell(f"rm -f {tmp_remote}")
            if len(raw) == 0:
                raise RuntimeError(f"Backed-up partition {part} is empty (0 bytes)")
            if part == "boot" and len(raw) != EXPECTED_BOOT_SIZE:
                raise RuntimeError(f"Backed-up boot.img has unexpected size {len(raw)} (expected {EXPECTED_BOOT_SIZE})")

            host_sha = sha256_bytes(raw)
            if hashlib.new(dev_alg, raw).hexdigest() != dev_digest:
                raise RuntimeError(f"Device-to-host {dev_alg} mismatch for {part}: device={dev_digest}")

            local_file = stage_dir / f"{part}.img"
            with local_file.open("wb") as fh:
                fh.write(raw)
                fh.flush()
                os.fsync(fh.fileno())
            parts_meta[part] = {
                "present": True,
                "size": len(raw),
                "sha256": host_sha,
                "device_checksum_alg": dev_alg,
                "device_checksum_verified": True,
                "file": local_file.name,
            }

        manifest = {
            "created_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "is_immutable_baseline": is_baseline,
            "device": preflight["device"],
            "serial": preflight["serial"],
            "uname": preflight["uname"],
            "partitions": parts_meta,
        }
        mf_local = stage_dir / "backup-manifest.json"
        with mf_local.open("w", encoding="utf-8") as fh:
            fh.write(json.dumps(manifest, indent=2) + "\n")
            fh.flush()
            os.fsync(fh.fileno())
        stage_dir.rename(target_dir)
        manifest["backup_path"] = str(target_dir)
        return manifest
    except Exception:
        if stage_dir.exists():
            shutil.rmtree(stage_dir, ignore_errors=True)
        raise
    finally:
        adb.su_shell(f"rm -rf {remote_dir}")


def flash_boot_with_readback(adb: AdbClient, boot_img_path: Path, expected_sha256: str, run_id: str) -> str:
    data = boot_img_path.read_bytes()
    if len(data) != EXPECTED_BOOT_SIZE:
        raise RuntimeError(f"Refusing to flash boot.img with size {len(data)} != {EXPECTED_BOOT_SIZE}")
    actual_local_sha = sha256_bytes(data)
    if actual_local_sha != expected_sha256:
        raise RuntimeError(f"Local boot.img changed since signature verification: {actual_local_sha} != {expected_sha256}")

    # H13: Shell-owned 0700 directory so non-root adbd sync push succeeds!
    remote_dir = f"/data/local/tmp/hearth-flash-{run_id}"
    remote_in = f"{remote_dir}/boot-new.img"
    remote_rb = f"{remote_dir}/boot-readback.img"
    rc_mk, _ = adb.shell(f"mkdir -p {remote_dir} && chmod 0700 {remote_dir}")
    if rc_mk != 0:
        raise RuntimeError(f"Failed creating flash staging dir {remote_dir}")
    try:
        adb.push_bytes(data, remote_in, mode=0o600)
        _verify_device_file_matches_bytes(adb, remote_in, data, "Staged boot.img")

        rc, out = adb.su_shell(
            f"test -b {PART_BASE}/boot && "
            f"dd if={remote_in} of={PART_BASE}/boot bs=65536 && sync && "
            f"echo 3 > /proc/sys/vm/drop_caches && "
            f"dd if={PART_BASE}/boot of={remote_rb} bs=65536 && "
            f"(chown shell:shell {remote_rb} 2>/dev/null || chmod 0640 {remote_rb})",
            timeout=120.0,
        )
        if rc != 0:
            raise RuntimeError(f"eMMC write/readback failed (rc={rc}) — DO NOT REBOOT before restoring backup: {out.strip()}")

        readback = adb.pull_bytes(remote_rb, max_bytes=EXPECTED_BOOT_SIZE)
        actual_sha = sha256_bytes(readback)
        if actual_sha != expected_sha256:
            raise RuntimeError(
                f"CRITICAL: Read-back SHA-256 mismatch (expected={expected_sha256}, actual={actual_sha})! "
                "DO NOT REBOOT — run --rollback --restore-kernel immediately!"
            )
        return actual_sha
    finally:
        adb.su_shell(f"rm -rf {remote_dir}")


def _fetch_app_health(adb: AdbClient, timeout_sec: float = 3.0) -> Optional[dict]:
    """Query HearthOS /api/health over native ADB tcp:8021 forwarding (zero dependency on wget/curl!)."""
    try:
        status, body = adb.http_get_local(8021, "/api/health", timeout=timeout_sec)
        if status == 200 and body.strip().startswith(b"{"):
            parsed = json.loads(body.decode("utf-8"))
            if isinstance(parsed, dict):
                return parsed
    except Exception:
        pass
    return None


def _is_health_ready(
    h: Optional[dict],
    expected_version: Optional[str] = None,
    expected_version_code: Optional[int] = None,
) -> bool:
    if not isinstance(h, dict):
        return False
    if "last_tick_age_sec" not in h or h.get("last_tick_age_sec") is None:
        return False
    try:
        tick_age = int(h["last_tick_age_sec"])
        ticks = int(h.get("control_ticks", 0))
    except (TypeError, ValueError):
        return False
    if not (
        h.get("ready") is True
        and h.get("actuator_fault") is False
        and h.get("config_corrupt") is False
        and h.get("has_sensor") is True
        and ticks >= 1
        and 0 <= tick_age <= 15
    ):
        return False
    if expected_version is not None and h.get("version") != expected_version:
        return False
    if expected_version_code is not None:
        try:
            if int(h.get("version_code", -1)) != expected_version_code:
                return False
        except (TypeError, ValueError):
            return False
    return True


def _poll_app_readiness(
    adb: AdbClient,
    expected_version: str,
    expected_version_code: int,
    timeout_sec: float = 15.0,
) -> dict:
    """Pass-4 H1 / Mythos #4: Live ADB tcp:8021 /api/health gate (NO wget/curl, NO boot_healthy bypass!)."""
    deadline = time.monotonic() + timeout_sec
    last_seen: dict = {"reason": "no_response"}
    while time.monotonic() < deadline:
        h = _fetch_app_health(adb, timeout_sec=2.5)
        if h is not None:
            last_seen = h
            if _is_health_ready(h, expected_version=expected_version, expected_version_code=expected_version_code):
                return h
        time.sleep(0.5)
    return {"ready": False, "reason": "readiness_timeout", "last_seen": last_seen}


def _restore_stargate_and_disable_hearth(adb: AdbClient) -> None:
    adb.su_shell(f"am force-stop {HEARTH_PKG} 2>/dev/null || true")
    adb.su_shell(f"pm disable-user --user 0 {HEARTH_PKG} 2>/dev/null || true")
    adb.su_shell(f"pm enable {STOCK_STARGATE_PKG} 2>/dev/null || true")
    adb.su_shell(
        f"(monkey -p {STOCK_STARGATE_PKG} -c android.intent.category.LAUNCHER 1 2>/dev/null "
        f"|| am start -n {STOCK_STARGATE_PKG}/.MainActivity 2>/dev/null || true)"
    )


def _probe_remote_file_exists(adb: AdbClient, remote_path: str) -> bool:
    rc, out = adb.su_shell(
        f"if [ -e {remote_path} ]; then echo __HEARTH_EXISTS__; else echo __HEARTH_ABSENT__; fi"
    )
    flag = out.strip()
    if rc != 0 or flag not in ("__HEARTH_EXISTS__", "__HEARTH_ABSENT__"):
        raise RuntimeError(f"Failed probing {remote_path} existence (rc={rc}, out={flag!r}); refusing to overwrite!")
    return flag == "__HEARTH_EXISTS__"


def _read_remote_json_obj(adb: AdbClient, remote_path: str) -> dict:
    rc, out = adb.su_shell(f"cat {remote_path}")
    if rc != 0 or not out.strip():
        raise RuntimeError(f"Existing {remote_path} could not be read; refusing to overwrite!")
    try:
        parsed = json.loads(out.strip())
    except Exception as exc:
        raise RuntimeError(f"Existing {remote_path} is invalid JSON; refusing to overwrite: {exc}")
    if not isinstance(parsed, dict):
        raise RuntimeError(f"Existing {remote_path} is not a JSON object; refusing to overwrite!")
    return parsed


def _union_csv(a: str, b: str) -> str:
    seen: list[str] = []
    for raw in (a, b):
        for tok in (raw or "").split(","):
            t = tok.strip()
            if t and t not in seen:
                seen.append(t)
    return ",".join(seen)


def install_app_and_debloat(
    adb: AdbClient,
    apk_path: Path,
    expected_apk_sha256: str,
    expected_version: str,
    expected_version_code: int,
    run_id: str,
    keep_stock_enabled: bool = False,
    seed_overrides: Optional[dict] = None,
    clear_corrupt_lock: bool = False,
) -> dict:
    apk_bytes = apk_path.read_bytes()
    if sha256_bytes(apk_bytes) != expected_apk_sha256:
        raise RuntimeError("APK bytes changed after signature verification")

    # H13: Shell-owned 0700 upload dir so non-root adbd sync push succeeds!
    remote_dir = f"/data/local/tmp/hearth-app-{run_id}"
    remote_apk = f"{remote_dir}/hearth-os-panel.apk"
    rc_mk, _ = adb.shell(f"mkdir -p {remote_dir} && chmod 0700 {remote_dir}")
    if rc_mk != 0:
        raise RuntimeError(f"Failed creating app staging dir {remote_dir}")

    rc_inc, inc_out = adb.shell(f"pm list packages -e {HEARTH_PKG}")
    incumbent_was_hearth = (rc_inc == 0 and HEARTH_PKG in inc_out)
    stopped_incumbent = False
    attempted_pkg_replace = False
    started_hearth = False
    try:
        # Pass-6: Stage APK, verify hash, AND unconditionally validate quarantine/lock BEFORE stopping incumbent!
        adb.push_bytes(apk_bytes, remote_apk, mode=0o644)
        _verify_device_file_matches_bytes(adb, remote_apk, apk_bytes, "Staged APK")

        cfg_remote = f"/data/data/{HEARTH_PKG}/files/config.json"
        comm_remote = f"/data/data/{HEARTH_PKG}/files/commissioning.json"
        lock_remote = f"/data/data/{HEARTH_PKG}/files/config.corrupt.lock"
        overrides = dict(seed_overrides or {})

        if clear_corrupt_lock and "relayInverted" not in overrides:
            raise RuntimeError("--clear-corrupt-lock requires explicit --relay-inverted true|false")

        def _validate_and_merge_config() -> tuple[Optional[dict], Optional[dict]]:
            lock_exists = _probe_remote_file_exists(adb, lock_remote)
            if lock_exists and not clear_corrupt_lock:
                raise RuntimeError(
                    f"Device has {lock_remote} (quarantined corrupt config); refusing ordinary install/seeding! "
                    "Pass --clear-corrupt-lock --relay-inverted true|false to recover explicitly."
                )

            cfg_exists = _probe_remote_file_exists(adb, cfg_remote)
            comm_exists = _probe_remote_file_exists(adb, comm_remote)
            if (not cfg_exists) and comm_exists and not clear_corrupt_lock:
                raise RuntimeError(
                    f"{cfg_remote} is absent while {comm_remote} exists (quarantined/commissioned device); "
                    "refusing to overwrite relay polarity! Pass --clear-corrupt-lock --relay-inverted true|false."
                )

            existing_comm: dict = {}
            if comm_exists:
                try:
                    existing_comm = _read_remote_json_obj(adb, comm_remote)
                except Exception:
                    if not clear_corrupt_lock:
                        raise
            existing_cfg: dict = {}
            if cfg_exists:
                try:
                    existing_cfg = _read_remote_json_obj(adb, cfg_remote)
                except Exception:
                    if not clear_corrupt_lock:
                        raise

            merged = dict(existing_cfg)
            for bool_key in ("relayInverted", "coolingInstalled"):
                if bool_key in merged and not isinstance(merged[bool_key], bool):
                    if clear_corrupt_lock:
                        merged.pop(bool_key, None)
                    else:
                        raise RuntimeError(
                            f"Existing {cfg_remote} has non-boolean {bool_key}={merged[bool_key]!r}; "
                            "refusing to proceed! Pass --clear-corrupt-lock --relay-inverted true|false."
                        )
                if bool_key in existing_comm and not isinstance(existing_comm[bool_key], bool):
                    if not clear_corrupt_lock:
                        raise RuntimeError(
                            f"Existing {comm_remote} has non-boolean {bool_key}={existing_comm[bool_key]!r}; refusing to proceed!"
                        )
            if not overrides and not clear_corrupt_lock:
                return None, None
            if "relayInverted" in existing_comm and isinstance(existing_comm["relayInverted"], bool) and "relayInverted" not in merged:
                merged["relayInverted"] = existing_comm["relayInverted"]
            if "coolingInstalled" in existing_comm and isinstance(existing_comm["coolingInstalled"], bool) and "coolingInstalled" not in merged:
                merged["coolingInstalled"] = existing_comm["coolingInstalled"]
            merged_ot = bool(existing_cfg.get("overtempLatched", False)) or bool(existing_comm.get("overtempLatched", False))
            if merged_ot:
                merged["overtempLatched"] = True
                merged["overtempSources"] = _union_csv(
                    str(existing_cfg.get("overtempSources", "")),
                    str(existing_comm.get("overtempSources", "")),
                )
            merged["maxRuntimeCooldownUntilWallSec"] = max(
                int(existing_cfg.get("maxRuntimeCooldownUntilWallSec", 0) or 0),
                int(existing_comm.get("maxRuntimeCooldownUntilWallSec", 0) or 0),
            )
            c_hs = int(existing_comm.get("continuousHeatStartWallSec", 0) or 0)
            m_hs = int(existing_cfg.get("continuousHeatStartWallSec", 0) or 0)
            merged["continuousHeatStartWallSec"] = min(c_hs, m_hs) if (c_hs > 0 and m_hs > 0) else max(c_hs, m_hs)

            if "hueBridgeIp" in overrides and overrides["hueBridgeIp"] != existing_cfg.get("hueBridgeIp", ""):
                merged["hueAppKey"] = ""
                merged["hueCertPinSha256"] = ""
            if "mqttHost" in overrides and overrides["mqttHost"] != existing_cfg.get("mqttHost", ""):
                merged["mqttUser"] = ""
                merged["mqttPassword"] = ""
            merged.update(overrides)

            commissioning = {
                "relayInverted": bool(merged.get("relayInverted", False)),
                "coolingInstalled": bool(merged.get("coolingInstalled", False)),
                "overtempLatched": bool(merged.get("overtempLatched", False)),
                "overtempSources": str(merged.get("overtempSources", "")),
                "maxRuntimeCooldownUntilWallSec": int(merged.get("maxRuntimeCooldownUntilWallSec", 0)),
                "continuousHeatStartWallSec": int(merged.get("continuousHeatStartWallSec", 0)),
            }
            return merged, commissioning

        # Pre-flight validation BEFORE stopping incumbent!
        _validate_and_merge_config()

        # Stop incumbent HearthOS right before package replacement
        if incumbent_was_hearth:
            adb.su_shell(f"am force-stop {HEARTH_PKG} 2>/dev/null || true")
            stopped_incumbent = True

        # Pass-6 H5 / Mythos M5: Mark attempted_pkg_replace BEFORE pm install so timeouts/ambiguous rc roll back safely!
        attempted_pkg_replace = True
        rc, out = adb.su_shell(f"pm install -r -g {remote_apk}", timeout=60.0)
        if rc != 0 or "Success" not in out:
            raise RuntimeError(f"pm install failed (rc={rc}): {out.strip()}")

        # Pass-4 Mythos #3: Re-enable HearthOS in case a prior failed install disabled it!
        rc_en_h, en_h_out = adb.su_shell(f"pm enable {HEARTH_PKG}")
        if rc_en_h != 0:
            raise RuntimeError(f"Failed enabling {HEARTH_PKG} after install (rc={rc_en_h}): {en_h_out.strip()}")

        rc_g1, _ = adb.su_shell(f"pm grant {HEARTH_PKG} android.permission.ACCESS_COARSE_LOCATION")
        rc_g2, _ = adb.su_shell(f"pm grant {HEARTH_PKG} android.permission.ACCESS_FINE_LOCATION")
        adb.su_shell(f"appops set {HEARTH_PKG} SYSTEM_ALERT_WINDOW allow 2>/dev/null || true")
        adb.su_shell("settings put secure location_mode 1 || true")
        adb.su_shell("svc bluetooth enable || true")
        adb.su_shell("if [ -w /proc/net/wlan/setCAM ]; then echo 'AIS 1' > /proc/net/wlan/setCAM; fi")

        # Pass-6/8: Require confirmed force-stop AFTER pm install before snapshotting & merging safety state!
        rc_fs, fs_out = adb.su_shell(f"am force-stop {HEARTH_PKG}")
        if (overrides or clear_corrupt_lock) and rc_fs != 0:
            raise RuntimeError(f"Failed stopping {HEARTH_PKG} before config merge (rc={rc_fs}): {fs_out.strip()}")
        adb.su_shell(f"rm -f /data/data/{HEARTH_PKG}/files/boot_healthy")

        merged_cfg, merged_comm = _validate_and_merge_config()
        cfg_tmp: Optional[str] = None
        comm_tmp: Optional[str] = None
        if merged_cfg is not None and merged_comm is not None:
            cfg_tmp = f"{remote_dir}/merged-config.json"
            comm_tmp = f"{remote_dir}/merged-commissioning.json"
            adb.push_bytes((json.dumps(merged_cfg, indent=2) + "\n").encode("utf-8"), cfg_tmp, mode=0o600)
            adb.push_bytes((json.dumps(merged_comm, indent=2) + "\n").encode("utf-8"), comm_tmp, mode=0o600)

        if cfg_tmp and comm_tmp:
            rm_lock_cmd = f" && rm -f {lock_remote}" if clear_corrupt_lock else ""
            rc_seed, seed_out = adb.su_shell(
                f"UID_GID=$(stat -c '%u:%g' /data/data/{HEARTH_PKG}) && "
                f"mkdir -p /data/data/{HEARTH_PKG}/files && "
                f"cp {cfg_tmp} {cfg_remote}.tmp && cp {comm_tmp} {comm_remote}.tmp && "
                f"chown $UID_GID {cfg_remote}.tmp {comm_remote}.tmp && "
                f"chmod 0600 {cfg_remote}.tmp {comm_remote}.tmp && "
                f"mv {cfg_remote}.tmp {cfg_remote} && mv {comm_remote}.tmp {comm_remote}{rm_lock_cmd} && "
                f"chown -R $UID_GID /data/data/{HEARTH_PKG}/files && "
                f"(restorecon -R /data/data/{HEARTH_PKG}/files 2>/dev/null || true)"
            )
            if rc_seed != 0:
                raise RuntimeError(f"Failed merging config/commissioning under app UID (rc={rc_seed}): {seed_out.strip()}")

        # v0.5.1: Free port 8021 held by cloud.shelly.stargate right before launching HearthOS!
        # Keep pm disable-user AFTER readiness succeeds so rollback restarts Stargate cleanly on any failure.
        if not keep_stock_enabled:
            adb.su_shell(f"am force-stop {STOCK_STARGATE_PKG} 2>/dev/null || true")
            time.sleep(0.5)

        # Launch HearthOS and PROVE live app-UID readiness over ADB tcp:8021 BEFORE setting HOME / disabling Stargate!
        started_hearth = True
        adb.su_shell(f"am startservice -n {HEARTH_PKG}/.ThermostatService || true")
        rc_start, start_out = adb.su_shell(f"am start -n {HEARTH_PKG}/.MainActivity")
        if rc_start != 0:
            raise RuntimeError(f"HearthOS failed to start (rc={rc_start}): {start_out.strip()}")

        readiness = _poll_app_readiness(
            adb,
            expected_version=expected_version,
            expected_version_code=expected_version_code,
            timeout_sec=15.0,
        )
        if not readiness.get("ready"):
            raise RuntimeError(f"HearthOS app-UID readiness gate FAILED: {readiness}")

        adb.su_shell(f"cmd package set-home-activity {HEARTH_PKG}/.MainActivity || true")

        stock_disabled = False
        if not keep_stock_enabled:
            rc_d, d_out = adb.su_shell(f"pm disable-user --user 0 {STOCK_STARGATE_PKG}")
            if rc_d != 0:
                raise RuntimeError(f"Failed to disable stock Stargate (rc={rc_d}): {d_out.strip()}")
            stock_disabled = True
            # Keep stock iptables.rc port 80 -> 8021 LAN redirect active for HearthOS web portal
            adb.su_shell("setprop cloud.shelly.websocket.running 1 2>/dev/null || true")

        return {
            "apk_installed": True,
            "ble_permissions_granted": (rc_g1 == 0 and rc_g2 == 0),
            "app_readiness": readiness,
            "stock_stargate_disabled": stock_disabled,
            "launch_rc": rc_start,
            "launch_output": start_out.strip(),
        }
    except Exception:
        # Pass-6 H5: Once pm install was attempted OR started_hearth, ALWAYS disable HearthOS & restore Stargate!
        if attempted_pkg_replace or started_hearth:
            _restore_stargate_and_disable_hearth(adb)
        elif stopped_incumbent:
            adb.su_shell(f"am startservice -n {HEARTH_PKG}/.ThermostatService 2>/dev/null || true")
            adb.su_shell(f"am start -n {HEARTH_PKG}/.MainActivity 2>/dev/null || true")
        raise
    finally:
        adb.su_shell(f"rm -rf {remote_dir}")


def verify_device_health(adb: AdbClient) -> dict:
    rc1, pkg_out = adb.shell(f"pm list packages {HEARTH_PKG}")
    _rc2, sht_out = adb.su_shell("cat /sys/devices/platform/sht3x-user/sht3x_access 2>/dev/null || echo UNAVAILABLE")
    _rc3, relay_out = adb.su_shell("cat /sys/devices/platform/leds/red_enable 2>/dev/null || echo UNAVAILABLE")
    _rc4, bl_out = adb.su_shell("cat /sys/devices/platform/leds-mt65xx/leds/lcd-backlight/brightness 2>/dev/null || echo UNAVAILABLE")
    _rc5, uname_out = adb.shell("uname -a")
    meminfo = _read_device_meminfo(adb)
    app_health = _fetch_app_health(adb, timeout_sec=3.0)
    healthy = rc1 == 0 and (HEARTH_PKG in pkg_out) and _is_health_ready(app_health)
    return {
        "healthy": healthy,
        "hearth_package_present": HEARTH_PKG in pkg_out,
        "app_health": app_health,
        "sht3x_reading": sht_out.strip(),
        "relay0_state": relay_out.strip(),
        "backlight": bl_out.strip(),
        "uname": uname_out.strip(),
        "meminfo": meminfo,
    }


def rollback_device(
    adb: AdbClient,
    backup_dir: Path,
    preflight: dict,
    run_id: str,
    restore_kernel: bool = False,
) -> dict:
    restored_boot_sha: Optional[str] = None
    skipped_boot_identical = False
    if restore_kernel:
        # C5: Reject unknown serial & abort if live partition read fails!
        if preflight.get("serial") == "unknown":
            raise RuntimeError("Refusing --restore-kernel on device with unknown serial")
        mf = validate_baseline_backup(backup_dir, preflight)
        boot_bak = backup_dir / "stock-original" / "boot.img"
        expected_sha = mf["partitions"]["boot"]["sha256"]
        live_sha = _read_live_boot_sha256(adb, run_id)
        if live_sha == expected_sha:
            restored_boot_sha = live_sha
            skipped_boot_identical = True
        else:
            restored_boot_sha = flash_boot_with_readback(adb, boot_bak, expected_sha, run_id)

    # Stop HearthOS cleanly, re-enable & launch stock Stargate BEFORE uninstalling HearthOS!
    adb.su_shell(f"am force-stop {HEARTH_PKG} 2>/dev/null || true")
    rc_en, en_out = adb.su_shell(f"pm enable {STOCK_STARGATE_PKG}")
    if rc_en != 0:
        raise RuntimeError(f"Failed to re-enable stock Stargate (rc={rc_en}): {en_out.strip()}")
    rc_launch, launch_out = adb.su_shell(
        f"(monkey -p {STOCK_STARGATE_PKG} -c android.intent.category.LAUNCHER 1 2>/dev/null "
        f"|| am start -n {STOCK_STARGATE_PKG}/.MainActivity)"
    )
    if rc_launch != 0:
        raise RuntimeError(f"Failed to launch stock Stargate before uninstalling HearthOS (rc={rc_launch}): {launch_out.strip()}")

    rc_un, un_out = adb.su_shell(f"pm uninstall {HEARTH_PKG}")
    priv_removed = False
    rc_priv_chk, priv_out = adb.su_shell("test -d /system/priv-app/HearthOS && echo PRESENT || echo ABSENT")
    if "PRESENT" in priv_out:
        _ensure_system_rw(adb)
        rc_rm, rm_out = adb.su_shell(
            "rm -rf /system/priv-app/HearthOS && sync && (mount -o remount,ro /system 2>/dev/null || true)"
        )
        if rc_rm != 0:
            raise RuntimeError(f"Failed removing /system/priv-app/HearthOS (rc={rc_rm}): {rm_out.strip()}")
        priv_removed = True
    if rc_un != 0 and not priv_removed:
        raise RuntimeError(f"Failed to uninstall HearthOS (rc={rc_un}): {un_out.strip()}")
    restored_bloat = restore_debloated_packages(adb)
    return {
        "stock_stargate_enabled": True,
        "stock_stargate_launched": True,
        "hearth_uninstalled": True,
        "priv_app_removed": priv_removed,
        "restored_debloated_packages": restored_bloat,
        "restored_boot_sha256": restored_boot_sha,
        "skipped_identical_boot_flash": skipped_boot_identical,
    }


def _parse_proc_meminfo(raw: str) -> dict:
    vals: Dict[str, int] = {}
    for line in raw.splitlines():
        if ":" not in line:
            continue
        k, rest = line.split(":", 1)
        parts = rest.strip().split()
        if not parts:
            continue
        try:
            vals[k.strip()] = int(parts[0])
        except ValueError:
            continue
    if "MemTotal" not in vals or vals["MemTotal"] <= 0:
        return {}
    total_kb = vals["MemTotal"]
    free_kb = vals.get("MemFree", 0)
    buf_kb = vals.get("Buffers", 0)
    cached_kb = vals.get("Cached", 0)
    avail_kb = vals.get("MemAvailable", free_kb + buf_kb + cached_kb)
    total_mb = round(total_kb / 1024.0)
    avail_mb = round(avail_kb / 1024.0)
    return {
        "total_mb": total_mb,
        "available_mb": avail_mb,
        "used_mb": max(0, total_mb - avail_mb),
        "free_mb": round(free_kb / 1024.0),
        "cached_mb": round((buf_kb + cached_kb) / 1024.0),
    }


def _read_device_meminfo(adb: AdbClient) -> dict:
    rc, out = adb.shell("cat /proc/meminfo 2>/dev/null || true")
    if rc != 0 or not out:
        return {}
    return _parse_proc_meminfo(out)


def debloat_android_packages(adb: AdbClient) -> dict:
    """Safely disable unused phone/tablet/MTK bloat packages (100% reversible via --rollback)."""
    mem_before = _read_device_meminfo(adb)
    rc_ls, ls_out = adb.shell("pm list packages -e 2>/dev/null || true")
    enabled_pkgs = set()
    if rc_ls == 0:
        for line in ls_out.splitlines():
            line = line.strip()
            if line.startswith("package:"):
                enabled_pkgs.add(line.split("package:", 1)[1].strip())

    # Load any previously disabled packages so state file stays complete & idempotent
    rc_prev, prev_out = adb.su_shell(f"cat {DEBLOAT_STATE_FILE} 2>/dev/null || true")
    recorded = [p.strip() for p in prev_out.splitlines() if p.strip()] if rc_prev == 0 else []
    recorded_set = set(recorded)

    disabled_now: List[str] = []
    skipped_missing: List[str] = []
    failed: List[str] = []
    for pkg in DEBLOAT_CANDIDATE_PACKAGES:
        if pkg in PROTECTED_PACKAGES:
            continue
        if pkg not in enabled_pkgs:
            skipped_missing.append(pkg)
            continue
        rc_d, _ = adb.su_shell(f"pm disable-user --user 0 {pkg} 2>/dev/null")
        if rc_d == 0:
            adb.su_shell(f"am force-stop {pkg} 2>/dev/null || true")
            disabled_now.append(pkg)
            if pkg not in recorded_set:
                recorded.append(pkg)
                recorded_set.add(pkg)
        else:
            failed.append(pkg)

    if recorded:
        payload = ("\n".join(sorted(recorded_set)) + "\n").encode("utf-8")
        adb.push_bytes(payload, DEBLOAT_STATE_FILE, mode=0o600)

    stopped_daemons: List[str] = []
    for svc in DEBLOAT_UNUSED_DAEMONS:
        rc_s, _ = adb.su_shell(f"stop {svc} 2>/dev/null || true")
        if rc_s == 0:
            stopped_daemons.append(svc)

    # Drop clean page cache not needed; read live post-debloat meminfo
    mem_after = _read_device_meminfo(adb)
    return {
        "disabled_now": disabled_now,
        "disabled_count": len(disabled_now),
        "total_tracked_disabled": len(recorded_set),
        "skipped_count": len(skipped_missing),
        "failed": failed,
        "stopped_daemons": stopped_daemons,
        "mem_before": mem_before,
        "mem_after": mem_after,
    }


def restore_debloated_packages(adb: AdbClient) -> List[str]:
    """Re-enable every package previously disabled by debloat_android_packages()."""
    rc_prev, prev_out = adb.su_shell(f"cat {DEBLOAT_STATE_FILE} 2>/dev/null || true")
    if rc_prev != 0 or not prev_out.strip():
        return []
    restored: List[str] = []
    for line in prev_out.splitlines():
        pkg = line.strip()
        if not pkg or pkg in PROTECTED_PACKAGES:
            continue
        if not all(c.isalnum() or c in "._" for c in pkg):
            continue
        rc_e, _ = adb.su_shell(f"pm enable {pkg} 2>/dev/null || true")
        if rc_e == 0:
            restored.append(pkg)
    adb.su_shell(f"rm -f {DEBLOAT_STATE_FILE} 2>/dev/null || true")
    return restored


def _is_system_mounted_rw(adb: AdbClient) -> bool:
    rc, out = adb.shell("grep ' /system ' /proc/mounts 2>/dev/null || true")
    if rc != 0:
        return False
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 4 and parts[1] == "/system":
            opts = parts[3].split(",")
            if "rw" in opts:
                return True
    return False


def _ensure_system_rw(adb: AdbClient) -> str:
    """Remount /system read-write via ADB root: + remount: (bypasses Android 7 toybox mount EBUSY)."""
    if _is_system_mounted_rw(adb):
        return "already_rw"
    adb.adb_root()
    remount_msg = adb.adb_remount()
    if not _is_system_mounted_rw(adb):
        raise RuntimeError(f"adb remount reported {remount_msg!r} but /proc/mounts still shows /system ro")
    return remount_msg


def install_priv_app(adb: AdbClient, apk_path: Path, run_id: str) -> dict:
    """Install verified HearthOS APK into /system/priv-app/HearthOS for silent daily Ed25519 OTA updates."""
    apk_bytes = apk_path.read_bytes()
    expected_sha1 = hashlib.sha1(apk_bytes).hexdigest()
    tmp_apk = f"/data/local/tmp/hearth-priv-{run_id}.apk"
    dest_dir = "/system/priv-app/HearthOS"
    dest_apk = f"{dest_dir}/HearthOS.apk"
    remount_method = _ensure_system_rw(adb)
    adb.push_bytes(apk_bytes, tmp_apk, mode=0o644)
    try:
        rc_h, out_h = adb.su_shell(f"sha1sum {tmp_apk} 2>/dev/null || toybox sha1sum {tmp_apk}")
        actual_tmp = out_h.strip().split()[0].lower() if rc_h == 0 and out_h.strip() else ""
        if actual_tmp != expected_sha1:
            raise RuntimeError(f"Staged priv-app APK SHA-1 mismatch: {actual_tmp} != {expected_sha1}")
        # Best-effort remount,ro after sync: live Android 7 often returns EBUSY on ro-remount until reboot.
        rc_inst, out_inst = adb.su_shell(
            f"mkdir -p {dest_dir} && "
            f"cp {tmp_apk} {dest_apk}.tmp && "
            f"chown 0:0 {dest_dir} {dest_apk}.tmp && "
            f"chmod 0755 {dest_dir} && chmod 0644 {dest_apk}.tmp && "
            f"mv {dest_apk}.tmp {dest_apk} && "
            f"(restorecon -R {dest_dir} 2>/dev/null || true) && "
            f"sync && (mount -o remount,ro /system 2>/dev/null || true)"
        )
        if rc_inst != 0:
            raise RuntimeError(f"Failed installing /system/priv-app/HearthOS (rc={rc_inst}): {out_inst.strip()}")
        rc_rb, out_rb = adb.su_shell(f"sha1sum {dest_apk} 2>/dev/null || toybox sha1sum {dest_apk}")
        actual_dest = out_rb.strip().split()[0].lower() if rc_rb == 0 and out_rb.strip() else ""
        if actual_dest != expected_sha1:
            raise RuntimeError(f"Installed priv-app readback SHA-1 mismatch: {actual_dest} != {expected_sha1}")
        return {"installed": True, "path": dest_apk, "sha1": actual_dest, "remount": remount_method}
    finally:
        adb.su_shell(f"rm -f {tmp_apk} 2>/dev/null || true")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="HearthOS Installer for Shelly Wall Display Gen 1 (X1)")
    ap.add_argument("--host", required=True, help="Shelly Wall Display IP address")
    ap.add_argument("--port", type=int, default=5555)
    ap.add_argument("--key", type=Path, default=Path.home() / ".hearthos" / "adbkey")
    ap.add_argument("--bundle-dir", type=Path, default=SCRIPT_DIR)
    ap.add_argument("--backup-dir", type=Path, default=Path("./hearth-backup"))
    ap.add_argument("--pubkey-hex", default=PINNED_RELEASE_PUBKEY_HEX, help="Pinned Ed25519 release public key")
    mode = ap.add_mutually_exclusive_group(required=True)
    mode.add_argument("--preflight", action="store_true", help="Verify device & bootloader safety without writing")
    mode.add_argument("--dry-run", action="store_true", help="Verify bundle signature + device preflight without writing")
    mode.add_argument("--backup-only", action="store_true", help="Pull and SHA-256 verify immutable eMMC backups")
    mode.add_argument("--apply", action="store_true", help="Backup + install HearthOS userspace (kernel flash opt-in)")
    mode.add_argument("--verify", action="store_true", help="Run post-install health checks")
    mode.add_argument("--rollback", action="store_true", help="Restore stock Stargate (and boot.img with --restore-kernel)")
    ap.add_argument("--flash-kernel", action="store_true", help="Opt-in: flash patched boot.img to mmcblk0p7")
    ap.add_argument("--confirm-brom-recovery", action="store_true", help="Required with --flash-kernel: acknowledge hardware recovery prerequisite")
    ap.add_argument("--override-lk-gate", action="store_true", help="Expert-only: allow kernel flash ONLY on indeterminate LK state after inspecting lk.img/seccfg.img")
    ap.add_argument("--allow-audited-lk", action="store_true", help="Allow kernel flash on locked X1 ONLY when live lk partition SHA-256 matches an audited non-enforcing LK build")
    ap.add_argument("--keep-stock-enabled", action="store_true", help="Keep cloud.shelly.stargate enabled alongside HearthOS (debug only)")
    ap.add_argument("--room", default="", help="Optional room name (merged into config.json)")
    ap.add_argument("--ble-mac", default="", help="Optional Shelly BLU H&T MAC address (merged)")
    ap.add_argument("--hue-ip", default="", help="Optional local Philips Hue Bridge IP (merged)")
    ap.add_argument("--mqtt-host", default="", help="Optional local Home Assistant MQTT broker IP (merged)")
    ap.add_argument("--relay-inverted", choices=("true", "false"), default=None, help="Explicitly set relay polarity (merged)")
    ap.add_argument("--clear-corrupt-lock", action="store_true", help="Explicitly clear config.corrupt.lock during recovery (requires --relay-inverted)")
    ap.add_argument("--restore-kernel", action="store_true", help="With --rollback: restore immutable stock boot.img")
    ap.add_argument("--install-priv-app", action="store_true", help="Also install HearthOS into /system/priv-app/HearthOS for hands-free daily silent OTA updates (requires reboot)")
    ap.add_argument("--debloat", action="store_true", help="Safely disable unused stock Android/MTK phone/tablet bloat packages to free RAM (reversible via --rollback)")
    ap.add_argument("--reboot", action="store_true", help="Reboot automatically after verified kernel flash or priv-app promotion")
    args = ap.parse_args(argv)

    run_id = secrets.token_hex(6)
    result: dict = {"action": None, "ok": False, "run_id": run_id}

    if args.dry_run or args.apply:
        payload, apk_path, boot_path = verify_bundle(args.bundle_dir, pinned_pubkey_hex=args.pubkey_hex)
        result["bundle_verified"] = True
        result["version"] = payload["version"]
    else:
        payload, apk_path, boot_path = None, None, None

    try:
        with _exclusive_operation_lock(args.backup_dir):
            with AdbClient(args.host, args.port, args.key) as adb:
                if args.preflight or args.dry_run:
                    result["action"] = "dry-run" if args.dry_run else "preflight"
                    result["preflight"] = run_preflight(adb)
                    result["ok"] = True
                elif args.backup_only:
                    result["action"] = "backup-only"
                    pf = run_preflight(adb)
                    result["preflight"] = pf
                    result["backup"] = backup_device(adb, args.backup_dir, pf, run_id)
                    result["ok"] = True
                elif args.apply:
                    assert apk_path is not None and payload is not None
                    result["action"] = "apply"
                    pf = run_preflight(adb)
                    result["preflight"] = pf

                    # M32 / H16: Validate ALL requested kernel-flash preconditions BEFORE mutating device!
                    allow_kernel_flash = False
                    require_audited_lk_sha = False
                    if args.flash_kernel:
                        if not args.confirm_brom_recovery:
                            raise RuntimeError("Refusing --flash-kernel without --confirm-brom-recovery acknowledgement")
                        if pf["serial"] == "unknown":
                            raise RuntimeError("Refusing --flash-kernel on device with unknown serial")
                        if boot_path is None or "boot_image" not in payload:
                            raise RuntimeError("No verified boot image in bundle")
                        gate_state = pf["kernel_flash_gate_state"]
                        if gate_state == "unlocked":
                            allow_kernel_flash = True
                        elif gate_state == "indeterminate" and args.override_lk_gate:
                            allow_kernel_flash = True
                        elif gate_state == "locked" and args.allow_audited_lk:
                            allow_kernel_flash = True
                            require_audited_lk_sha = True
                        else:
                            raise RuntimeError(
                                f"Bootloader gate rejected --flash-kernel (state={gate_state}): {pf['kernel_flash_reason']}"
                            )

                    backup_mf = backup_device(adb, args.backup_dir, pf, run_id)
                    result["backup"] = backup_mf

                    # Pass-4 H6 / Mythos #5: REQUIRE valid 64-hex signed base_stock_sha256 + audited LK SHA before flashing kernel!
                    if allow_kernel_flash:
                        if require_audited_lk_sha:
                            live_lk_sha = (backup_mf.get("partitions", {}).get("lk", {}).get("sha256") or "").strip().lower()
                            if live_lk_sha not in AUDITED_NON_ENFORCING_LK_SHA256:
                                raise RuntimeError(
                                    f"Live lk partition SHA-256 ({live_lk_sha}) is NOT in AUDITED_NON_ENFORCING_LK_SHA256; "
                                    "refusing --flash-kernel on locked bootloader!"
                                )
                            result["audited_lk_sha256_verified"] = live_lk_sha
                        b_info = payload["boot_image"]
                        base_stock_sha = (b_info.get("base_stock_sha256") or "").strip().lower()
                        if not _is_hex64(base_stock_sha):
                            raise RuntimeError(
                                "Refusing --flash-kernel: signed manifest boot_image missing valid 64-hex base_stock_sha256!"
                            )
                        live_boot_sha = backup_mf["partitions"]["boot"]["sha256"]
                        if live_boot_sha not in (base_stock_sha, b_info["sha256"]):
                            raise RuntimeError(
                                f"Live boot partition SHA-256 ({live_boot_sha}) does not match bundle base_stock_sha256 "
                                f"({base_stock_sha}) or target ({b_info['sha256']}); refusing incompatible boot image!"
                            )

                    # Step 1: Install & prove HearthOS userspace readiness FIRST (reversible!)
                    seed_overrides: dict = {}
                    if args.room:
                        seed_overrides["roomName"] = args.room
                    if args.ble_mac:
                        seed_overrides["bleSensorMac"] = args.ble_mac
                    if args.hue_ip:
                        seed_overrides["hueBridgeIp"] = args.hue_ip
                    if args.mqtt_host:
                        seed_overrides["mqttHost"] = args.mqtt_host
                    if args.relay_inverted is not None:
                        seed_overrides["relayInverted"] = (args.relay_inverted == "true")

                    result["app"] = install_app_and_debloat(
                        adb,
                        apk_path,
                        expected_apk_sha256=payload["apk"]["sha256"],
                        expected_version=payload["version"],
                        expected_version_code=int(payload["version_code"]),
                        run_id=run_id,
                        keep_stock_enabled=args.keep_stock_enabled,
                        seed_overrides=seed_overrides or None,
                        clear_corrupt_lock=args.clear_corrupt_lock,
                    )

                    # Step 2: Optional kernel flash AFTER userspace readiness passes
                    if allow_kernel_flash:
                        signed_boot_sha = payload["boot_image"]["sha256"]
                        result["boot_flashed_sha256"] = flash_boot_with_readback(adb, boot_path, signed_boot_sha, run_id)
                        result["kernel_flashed"] = True
                    else:
                        result["kernel_flashed"] = False
                        result["kernel_skipped_reason"] = "Userspace-only default (pass --flash-kernel --confirm-brom-recovery to flash boot)"

                    try:
                        health = verify_device_health(adb)
                        result["health"] = health
                        if not health["healthy"]:
                            raise RuntimeError("Post-install health verification failed")
                    except Exception:
                        _restore_stargate_and_disable_hearth(adb)
                        raise

                    if args.install_priv_app:
                        result["priv_app"] = install_priv_app(adb, apk_path, run_id)
                    else:
                        result["priv_app"] = {"installed": False}

                    if args.debloat:
                        result["debloat"] = debloat_android_packages(adb)
                    else:
                        result["debloat"] = {"skipped": True}

                    if args.reboot and (result.get("kernel_flashed") or result.get("priv_app", {}).get("installed")):
                        try:
                            adb.su_shell("reboot", timeout=5.0)
                        except (EOFError, OSError):
                            pass
                        result["reboot_triggered"] = True
                    result["ok"] = True
                elif args.verify:
                    result["action"] = "verify"
                    health = verify_device_health(adb)
                    result["health"] = health
                    result["ok"] = bool(health["healthy"])
                elif args.rollback:
                    result["action"] = "rollback"
                    pf = run_preflight(adb)
                    result["preflight"] = pf
                    result["rollback"] = rollback_device(
                        adb, args.backup_dir, pf, run_id=run_id, restore_kernel=args.restore_kernel
                    )
                    result["ok"] = True
    finally:
        print(json.dumps(result, indent=2))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
