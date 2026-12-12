"""Build and verify cryptographically signed HearthOS OTA releases (GitHub Releases or LAN)."""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import time
import zipfile
from pathlib import Path
from typing import Optional

from ota.crypto import (
    generate_keypair,
    sha256_file,
    sign_manifest_payload,
    verify_manifest_envelope,
)

REPO_ROOT = Path(__file__).resolve().parent.parent


def read_repo_version() -> tuple[str, int]:
    lines = [ln.strip() for ln in (REPO_ROOT / "VERSION").read_text(encoding="utf-8").splitlines() if ln.strip()]
    return lines[0], int(lines[1])


def read_compiled_pinned_pubkeys() -> tuple[str, str]:
    java_txt = (REPO_ROOT / "app" / "src" / "org" / "hearthos" / "panel" / "OtaManager.java").read_text(encoding="utf-8")
    inst_txt = (REPO_ROOT / "installer" / "install.py").read_text(encoding="utf-8")
    m_java = re.search(r'PINNED_RELEASE_PUBKEY_HEX\s*=\s*"([0-9a-f]{64})"', java_txt)
    m_inst = re.search(r'PINNED_RELEASE_PUBKEY_HEX\s*=\s*"([0-9a-f]{64})"', inst_txt)
    if not m_java or not m_inst:
        raise RuntimeError("Failed locating compiled PINNED_RELEASE_PUBKEY_HEX in OtaManager.java / install.py")
    return m_java.group(1), m_inst.group(1)


def verify_apk_badging(
    apk_path: Path,
    expected_version: str,
    expected_version_code: int,
    expected_pubkey_pin: Optional[str] = None,
    require_aapt2: bool = False,
) -> None:
    sdk_dir = Path(os.environ.get("ANDROID_HOME", str(Path.home() / "Android" / "Sdk")))
    aapt2 = sdk_dir / "build-tools" / "34.0.0" / "aapt2"
    if not aapt2.exists():
        found = shutil.which("aapt2")
        if not found:
            if require_aapt2:
                raise RuntimeError("aapt2 is required to verify release APK badging")
            return
        aapt2 = Path(found)
    badging = subprocess.check_output([str(aapt2), "dump", "badging", str(apk_path)], text=True)
    if (
        "package: name='org.hearthos.panel'" not in badging
        or f"versionName='{expected_version}'" not in badging
        or f"versionCode='{expected_version_code}'" not in badging
    ):
        raise RuntimeError(
            f"APK badging mismatch for {apk_path}: expected org.hearthos.panel "
            f"versionName='{expected_version}', versionCode='{expected_version_code}'"
        )
    # M34: Confirm the compiled APK's classes.dex actually embeds the pinned Ed25519 pubkey!
    if expected_pubkey_pin:
        with zipfile.ZipFile(apk_path, "r") as zf:
            dex = zf.read("classes.dex")
        if expected_pubkey_pin.encode("ascii") not in dex:
            raise RuntimeError(f"APK classes.dex does not contain pinned release pubkey {expected_pubkey_pin}")


def build_signed_manifest(
    version: str,
    version_code: int,
    apk_path: Path,
    apk_url: str,
    private_key_hex: str,
    boot_img_path: Optional[Path] = None,
    boot_img_url: Optional[str] = None,
    base_stock_boot_sha256: str = "",
    notes: str = "",
) -> dict:
    payload: dict = {
        "version": version,
        "version_code": int(version_code),
        "released_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "hardware": "SAWD-0A1XX10EU1",
        "board": "k400_mt6580_32_n",
        "notes": notes,
        "apk": {
            "filename": apk_path.name,
            "url": apk_url,
            "size": apk_path.stat().st_size,
            "sha256": sha256_file(apk_path),
        },
    }
    if boot_img_path is not None:
        base_sha = (base_stock_boot_sha256 or "").strip().lower()
        if len(base_sha) != 64 or any(c not in "0123456789abcdef" for c in base_sha):
            raise ValueError("base_stock_boot_sha256 must be a valid 64-hex SHA-256 whenever boot_img_path is included")
        b_entry = {
            "filename": boot_img_path.name,
            "url": boot_img_url or "",
            "size": boot_img_path.stat().st_size,
            "sha256": sha256_file(boot_img_path),
            "base_stock_sha256": base_sha,
            "partition": "/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/boot",
        }
        payload["boot_image"] = b_entry
    return sign_manifest_payload(payload, private_key_hex)


def main(argv=None) -> int:
    def_ver, def_code = read_repo_version()
    ap = argparse.ArgumentParser(description="HearthOS signed OTA manifest builder")
    ap.add_argument("--version", default=def_ver)
    ap.add_argument("--version-code", type=int, default=def_code)
    ap.add_argument("--apk", required=True, type=Path)
    ap.add_argument("--apk-url", required=True)
    ap.add_argument("--boot-img", type=Path)
    ap.add_argument("--boot-url", default="")
    ap.add_argument("--base-stock-boot-sha256", default="", help="Required 64-hex stock boot.img SHA-256 when --boot-img is set")
    ap.add_argument("--private-key", type=Path, help="Hex Ed25519 private key file")
    ap.add_argument("--require-key", action="store_true", help="Fail hard if private key file does not exist")
    ap.add_argument("--verify-pinned-pubkey", action="store_true", help="Assert derived public key matches compiled pins")
    ap.add_argument("--out-manifest", required=True, type=Path)
    ap.add_argument("--out-pubkey", type=Path)
    ap.add_argument("--notes", default="HearthOS release")
    args = ap.parse_args(argv)

    if args.private_key and args.private_key.exists():
        priv_hex = args.private_key.read_text().strip()
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
        pub_hex = (
            Ed25519PrivateKey.from_private_bytes(bytes.fromhex(priv_hex))
            .public_key()
            .public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
            .hex()
        )
    else:
        if args.require_key:
            raise FileNotFoundError(f"--require-key set but Ed25519 key missing at {args.private_key}")
        kp = generate_keypair()
        priv_hex, pub_hex = kp.private_hex, kp.public_hex
        if args.private_key:
            args.private_key.parent.mkdir(parents=True, exist_ok=True)
            fd = os.open(str(args.private_key), os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                fh.write(priv_hex + "\n")

    if args.verify_pinned_pubkey:
        java_pin, inst_pin = read_compiled_pinned_pubkeys()
        if pub_hex != java_pin or pub_hex != inst_pin:
            raise RuntimeError(
                f"Signing key pubkey mismatch against compiled pins! derived={pub_hex} "
                f"OtaManager.java={java_pin} install.py={inst_pin}"
            )

    verify_apk_badging(
        args.apk,
        args.version,
        args.version_code,
        expected_pubkey_pin=pub_hex if args.verify_pinned_pubkey else None,
        require_aapt2=args.verify_pinned_pubkey,
    )

    env = build_signed_manifest(
        version=args.version,
        version_code=args.version_code,
        apk_path=args.apk,
        apk_url=args.apk_url,
        private_key_hex=priv_hex,
        boot_img_path=args.boot_img,
        boot_img_url=args.boot_url,
        base_stock_boot_sha256=args.base_stock_boot_sha256,
        notes=args.notes,
    )
    verified = verify_manifest_envelope(env, pub_hex)
    if verified["version"] != args.version or verified["version_code"] != args.version_code:
        raise RuntimeError("Self-verification version/code mismatch")

    args.out_manifest.parent.mkdir(parents=True, exist_ok=True)
    args.out_manifest.write_text(json.dumps(env, indent=2) + "\n")
    if args.out_pubkey:
        args.out_pubkey.parent.mkdir(parents=True, exist_ok=True)
        args.out_pubkey.write_text(pub_hex + "\n")
    print(f"Signed manifest written to {args.out_manifest} (pubkey={pub_hex})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
