"""Ed25519 signing/verification and SHA-256 helpers for HearthOS OTA manifests.

Produces canonical envelopes verified identically by both Python (host/CI) and
Android 7.0 API 24 pure-Java Ed25519Verifier.java.
"""

from __future__ import annotations

import hashlib
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Tuple

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey


@dataclass(frozen=True)
class Ed25519Keypair:
    private_hex: str
    public_hex: str


def generate_keypair() -> Ed25519Keypair:
    priv = Ed25519PrivateKey.generate()
    priv_raw = priv.private_bytes(
        encoding=serialization.Encoding.Raw,
        format=serialization.PrivateFormat.Raw,
        encryption_algorithm=serialization.NoEncryption(),
    )
    pub_raw = priv.public_key().public_bytes(
        encoding=serialization.Encoding.Raw,
        format=serialization.PublicFormat.Raw,
    )
    return Ed25519Keypair(private_hex=priv_raw.hex(), public_hex=pub_raw.hex())


def sign_bytes(private_hex: str, message: bytes) -> str:
    priv = Ed25519PrivateKey.from_private_bytes(bytes.fromhex(private_hex))
    return priv.sign(message).hex()


def verify_bytes(public_hex: str, message: bytes, signature_hex: str) -> bool:
    try:
        pub = Ed25519PublicKey.from_public_bytes(bytes.fromhex(public_hex))
        pub.verify(bytes.fromhex(signature_hex), message)
        return True
    except (InvalidSignature, ValueError):
        return False


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def sign_manifest_payload(payload_obj: dict, private_hex: str) -> dict:
    canonical = json.dumps(payload_obj, sort_keys=True, separators=(",", ":"))
    sig_hex = sign_bytes(private_hex, canonical.encode("utf-8"))
    return {
        "schema": "hearthos-ota-v1",
        "payload": canonical,
        "signature_ed25519_hex": sig_hex,
    }


def verify_manifest_envelope(envelope: dict, public_hex: str) -> dict:
    payload_str = envelope.get("payload")
    sig_hex = envelope.get("signature_ed25519_hex")
    if not isinstance(payload_str, str) or not isinstance(sig_hex, str):
        raise ValueError("Manifest missing payload or signature_ed25519_hex")
    if not verify_bytes(public_hex, payload_str.encode("utf-8"), sig_hex):
        raise ValueError("Ed25519 manifest signature verification failed")
    return json.loads(payload_str)
