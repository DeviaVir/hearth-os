"""Package the self-contained signed HearthOS OpenClaw release bundle (.tar.gz + .sha256)."""

from __future__ import annotations

import argparse
import json
import os
import shutil
import tarfile
import tempfile
from pathlib import Path
from typing import Optional

from ota.crypto import generate_keypair, sha256_file
from ota.release import (
    build_signed_manifest,
    read_compiled_pinned_pubkeys,
    read_repo_version,
    verify_apk_badging,
)


def package_openclaw_bundle(
    repo_root: Path,
    version: str,
    version_code: int,
    apk_path: Path,
    boot_img_path: Optional[Path],
    out_tarball: Path,
    private_key_path: Path,
    base_stock_boot_sha256: str = "",
    generate_dev_key: bool = False,
) -> dict:
    if private_key_path.exists():
        priv_hex = private_key_path.read_text().strip()
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
        pub_hex = (
            Ed25519PrivateKey.from_private_bytes(bytes.fromhex(priv_hex))
            .public_key()
            .public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
            .hex()
        )
    else:
        if not generate_dev_key:
            raise FileNotFoundError(
                f"Signing key missing at {private_key_path}. Pass --generate-dev-key only for non-release dev bundles."
            )
        kp = generate_keypair()
        priv_hex, pub_hex = kp.private_hex, kp.public_hex
        private_key_path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(str(private_key_path), os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(priv_hex + "\n")

    if not generate_dev_key:
        java_pin, inst_pin = read_compiled_pinned_pubkeys()
        if pub_hex != java_pin or pub_hex != inst_pin:
            raise RuntimeError(
                f"Refusing bundle: signing key pubkey {pub_hex} != compiled pins ({java_pin}, {inst_pin})"
            )
        if boot_img_path is not None:
            bsha = (base_stock_boot_sha256 or "").strip().lower()
            if len(bsha) != 64 or any(c not in "0123456789abcdef" for c in bsha):
                raise ValueError("Refusing release bundle with boot image without valid 64-hex --base-stock-boot-sha256")

    verify_apk_badging(
        apk_path,
        version,
        version_code,
        expected_pubkey_pin=pub_hex if not generate_dev_key else None,
        require_aapt2=not generate_dev_key,
    )

    bundle_name = f"hearth-os-v{version}-openclaw"
    with tempfile.TemporaryDirectory() as td:
        stage = Path(td) / bundle_name
        stage.mkdir(parents=True)

        shutil.copy2(apk_path, stage / apk_path.name)
        if boot_img_path is not None:
            shutil.copy2(boot_img_path, stage / boot_img_path.name)
        shutil.copy2(repo_root / "installer" / "adb_client.py", stage / "adb_client.py")
        shutil.copy2(repo_root / "installer" / "install.py", stage / "install.py")
        (stage / "install.py").chmod(0o755)
        shutil.copy2(repo_root / "docs" / "OPENCLAW_INSTALL.md", stage / "OPENCLAW.md")

        manifest = build_signed_manifest(
            version=version,
            version_code=version_code,
            apk_path=stage / apk_path.name,
            apk_url=f"https://github.com/DeviaVir/hearth-os/releases/download/v{version}/{apk_path.name}",
            private_key_hex=priv_hex,
            boot_img_path=stage / boot_img_path.name if boot_img_path else None,
            boot_img_url="",
            base_stock_boot_sha256=base_stock_boot_sha256,
            notes=(
                f"HearthOS v{version}: Foreground ThermostatService supervision, latched overtemp + multi-sensor veto, "
                "Linux 3.18 FLG=0x00 kernel patch, Shelly BLU H&T explicit-binding BLE, Philips Hue v2 CLIP+SSE+pinned TLS, "
                "local Google Cast v2 YouTube Music speaker control, HA MQTT 3.1.1 with LWT, and Ed25519 OTA."
            ),
        )
        (stage / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        (stage / "ota-public-key.hex").write_text(pub_hex + "\n")

        runbook = {
            "project": "HearthOS",
            "version": version,
            "version_code": version_code,
            "target_hardware": "SAWD-0A1XX10EU1",
            "target_device": "k400_mt6580_32_n",
            "runtime_requirements": ["python3 >= 3.11 (stdlib only)", "openssl CLI"],
            "steps": [
                {
                    "id": "1-dry-run",
                    "description": "Verify Ed25519 manifest signature, SHA-256 sums, device identity, and bootloader state without writing.",
                    "command": "python3 install.py --host <SHELLY_IP> --key /data/shelly-smart/adbkey --dry-run",
                },
                {
                    "id": "2-backup",
                    "description": "Pull and SHA-256-verify immutable baseline backups of boot, recovery, lk, seccfg, and para.",
                    "command": "python3 install.py --host <SHELLY_IP> --key /data/shelly-smart/adbkey --backup-dir /data/shelly-smart/hearth-backup --backup-only",
                },
                {
                    "id": "3-apply-userspace",
                    "description": "Recommended default: install HearthOS userspace only (does NOT touch mmcblk0p7; merges config; verifies app readiness before disabling Stargate).",
                    "command": "python3 install.py --host <SHELLY_IP> --key /data/shelly-smart/adbkey --backup-dir /data/shelly-smart/hearth-backup --apply",
                },
                {
                    "id": "4-verify",
                    "description": "Confirm HearthOS app readiness (/api/health), SHT3x sensor, relay, and backlight health.",
                    "command": "python3 install.py --host <SHELLY_IP> --key /data/shelly-smart/adbkey --verify",
                },
                {
                    "id": "5-rollback-userspace",
                    "description": "One-command userspace rollback to stock Stargate (does NOT write boot partition).",
                    "command": "python3 install.py --host <SHELLY_IP> --key /data/shelly-smart/adbkey --backup-dir /data/shelly-smart/hearth-backup --rollback",
                },
                {
                    "id": "6-rollback-kernel-if-flashed",
                    "description": "ONLY if you explicitly ran --flash-kernel earlier: also restore immutable stock boot.img.",
                    "command": "python3 install.py --host <SHELLY_IP> --key /data/shelly-smart/adbkey --backup-dir /data/shelly-smart/hearth-backup --rollback --restore-kernel",
                },
            ],
        }
        (stage / "openclaw-runbook.json").write_text(json.dumps(runbook, indent=2) + "\n")

        sums = []
        for p in sorted(stage.iterdir()):
            if p.is_file():
                sums.append(f"{sha256_file(p)}  {p.name}")
        (stage / "SHA256SUMS").write_text("\n".join(sums) + "\n")

        out_tarball.parent.mkdir(parents=True, exist_ok=True)
        with tarfile.open(out_tarball, "w:gz") as tf:
            tf.add(stage, arcname=bundle_name)

    tar_sha = sha256_file(out_tarball)
    (out_tarball.parent / (out_tarball.name + ".sha256")).write_text(f"{tar_sha}  {out_tarball.name}\n")
    return {
        "tarball": str(out_tarball),
        "size": out_tarball.stat().st_size,
        "sha256": tar_sha,
        "ota_public_key_hex": pub_hex,
    }


def main(argv=None) -> int:
    def_ver, def_code = read_repo_version()
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default=def_ver)
    ap.add_argument("--version-code", type=int, default=def_code)
    ap.add_argument("--apk", required=True, type=Path)
    ap.add_argument("--boot-img", type=Path, default=None, help="Optional private patched boot.img (omit for public userspace-only bundle)")
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--private-key", type=Path, default=Path("ota/keys/hearth-ed25519.key"))
    ap.add_argument("--base-stock-boot-sha256", default="")
    ap.add_argument("--generate-dev-key", action="store_true")
    args = ap.parse_args(argv)
    info = package_openclaw_bundle(
        repo_root=Path(__file__).resolve().parent.parent,
        version=args.version,
        version_code=args.version_code,
        apk_path=args.apk,
        boot_img_path=args.boot_img,
        out_tarball=args.out,
        private_key_path=args.private_key,
        base_stock_boot_sha256=args.base_stock_boot_sha256,
        generate_dev_key=args.generate_dev_key,
    )
    print(json.dumps(info, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
