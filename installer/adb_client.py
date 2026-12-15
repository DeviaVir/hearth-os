"""Hardened pure-Python ADB over TCP client (Python 3.11+ stdlib + openssl CLI only).

Hardening:
  - Negotiates peer CNXN maxdata and fragments WRTE frames strictly within peer_maxdata
  - Validates ADB packet additive checksum and enforces incoming payload length ceiling (MAX_PAYLOAD)
  - Parses RSA public key from deterministic SubjectPublicKeyInfo DER (100% OpenSSL 1.1 & 3.x safe!)
  - Requires exact 8-byte sync OKAY status in push_bytes() and explicit sync DONE in pull_bytes()
  - Caps pull_bytes() transfer size (default 64 MiB) and sync DATA chunk size (64 KiB)
  - Creates RSA adbkey with atomic 0600 permissions and removes empty file on openssl error
"""

from __future__ import annotations

import base64
import os
import socket
import struct
import subprocess
import time
from pathlib import Path
from typing import Optional, Tuple

CNXN = 0x4E584E43
AUTH = 0x48545541
OPEN = 0x4E45504F
OKAY = 0x59414B4F
WRTE = 0x45545257
CLSE = 0x45534C43

ADB_VERSION = 0x01000000
MAX_PAYLOAD = 256 * 1024
MAX_SYNC_DATA_CHUNK = 65536
DEFAULT_MAX_PULL_BYTES = 64 * 1024 * 1024


def pack_msg(cmd: int, arg0: int, arg1: int, data: bytes = b"") -> bytes:
    magic = cmd ^ 0xFFFFFFFF
    csum = sum(data) & 0xFFFFFFFF
    return struct.pack("<6I", cmd, arg0, arg1, len(data), csum, magic) + data


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("ADB socket closed unexpectedly")
        buf.extend(chunk)
    return bytes(buf)


def recv_msg(sock: socket.socket, max_payload: int = MAX_PAYLOAD) -> Tuple[int, int, int, bytes]:
    hdr = recv_exact(sock, 24)
    cmd, arg0, arg1, dlen, csum, magic = struct.unpack("<6I", hdr)
    if (cmd ^ 0xFFFFFFFF) != magic:
        raise RuntimeError(f"ADB bad header magic for cmd={cmd:#x}")
    if dlen > max_payload:
        raise RuntimeError(f"ADB incoming payload {dlen} exceeds limit {max_payload}")
    data = recv_exact(sock, dlen) if dlen else b""
    if (sum(data) & 0xFFFFFFFF) != csum:
        raise RuntimeError(f"ADB payload additive checksum mismatch for cmd={cmd:#x}")
    return cmd, arg0, arg1, data


def _read_der_tlv(buf: bytes, pos: int) -> Tuple[int, bytes, int]:
    if pos >= len(buf):
        raise ValueError("Truncated DER tag")
    tag = buf[pos]
    pos += 1
    if pos >= len(buf):
        raise ValueError("Truncated DER length")
    first = buf[pos]
    pos += 1
    if first < 0x80:
        length = first
    else:
        nbytes = first & 0x7F
        if nbytes == 0 or nbytes > 4 or pos + nbytes > len(buf):
            raise ValueError("Invalid DER length")
        length = int.from_bytes(buf[pos : pos + nbytes], "big")
        pos += nbytes
    if pos + length > len(buf):
        raise ValueError("Truncated DER value")
    return tag, buf[pos : pos + length], pos + length


def _parse_rsa_spki_der(spki_der: bytes) -> Tuple[int, int]:
    """Deterministically extract (n, e) from ASN.1 DER SubjectPublicKeyInfo (OpenSSL 1.1 & 3.x safe)."""
    tag, seq, end = _read_der_tlv(spki_der, 0)
    if tag != 0x30 or end != len(spki_der):
        raise ValueError("Expected outer SPKI SEQUENCE")
    _alg_tag, _alg_val, pos = _read_der_tlv(seq, 0)
    bs_tag, bs_val, _ = _read_der_tlv(seq, pos)
    if bs_tag != 0x03 or len(bs_val) < 2 or bs_val[0] != 0:
        raise ValueError("Expected BIT STRING public key payload")
    pk_tag, pk_seq, _ = _read_der_tlv(bs_val[1:], 0)
    if pk_tag != 0x30:
        raise ValueError("Expected RSAPublicKey SEQUENCE")
    n_tag, n_bytes, pos2 = _read_der_tlv(pk_seq, 0)
    e_tag, e_bytes, _ = _read_der_tlv(pk_seq, pos2)
    if n_tag != 0x02 or e_tag != 0x02:
        raise ValueError("Expected INTEGER modulus and exponent")
    return int.from_bytes(n_bytes, "big"), int.from_bytes(e_bytes, "big")


def build_adb_pubkey_bytes(pem_path: Path, identity: str = "hearthos@host") -> bytes:
    spki_der = subprocess.check_output(
        ["openssl", "pkey", "-in", str(pem_path), "-pubout", "-outform", "DER"],
        stderr=subprocess.DEVNULL,
    )
    n, e = _parse_rsa_spki_der(spki_der)
    if n.bit_length() < 2040 or n.bit_length() > 2048:
        raise RuntimeError(f"Expected 2048-bit RSA key for ADB auth, got {n.bit_length()} bits")
    r = 1 << 32
    n0inv = (r - pow(n & 0xFFFFFFFF, -1, r)) & 0xFFFFFFFF
    rr = pow(1 << 2048, 2, n)

    def to_words(x: int):
        return [(x >> (32 * i)) & 0xFFFFFFFF for i in range(64)]

    blob = struct.pack("<II", 64, n0inv)
    blob += struct.pack("<64I", *to_words(n))
    blob += struct.pack("<64I", *to_words(rr))
    blob += struct.pack("<I", e)
    return base64.b64encode(blob) + f" {identity}\x00".encode("ascii")


def sign_adb_token(pem_path: Path, token: bytes) -> bytes:
    prefix = bytes.fromhex("3021300906052b0e03021a05000414")
    digest_info = prefix + token
    ps = b"\xff" * (256 - 3 - len(digest_info))
    padded = b"\x00\x01" + ps + b"\x00" + digest_info

    for cmd in (
        ["openssl", "pkeyutl", "-sign", "-inkey", str(pem_path), "-pkeyopt", "rsa_padding_mode:none"],
        ["openssl", "rsautl", "-sign", "-raw", "-inkey", str(pem_path)],
    ):
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        sig, _err = proc.communicate(padded)
        if proc.returncode == 0 and len(sig) == 256:
            return sig
    raise RuntimeError("Failed to sign ADB auth token via openssl")


class AdbClient:
    """Pure-Python ADB TCP client supporting shell + verified binary sync push/pull."""

    def __init__(self, host: str, port: int = 5555, key_path: Optional[Path] = None, timeout: float = 30.0):
        self.host = host
        self.port = port
        self.key_path = Path(key_path) if key_path else (Path.home() / ".hearthos" / "adbkey")
        self.timeout = timeout
        self.sock: Optional[socket.socket] = None
        self.banner: str = ""
        self.peer_maxdata: int = 4096
        self._next_lid = 1

    def connect(self) -> str:
        if not self.key_path.exists():
            self.key_path.parent.mkdir(parents=True, exist_ok=True)
            fd = os.open(str(self.key_path), os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
            os.close(fd)
            try:
                subprocess.check_call(
                    ["openssl", "genrsa", "-out", str(self.key_path), "2048"],
                    stderr=subprocess.DEVNULL,
                )
            except Exception:
                if self.key_path.exists():
                    self.key_path.unlink()
                raise

        s = socket.create_connection((self.host, self.port), timeout=self.timeout)
        s.sendall(pack_msg(CNXN, ADB_VERSION, MAX_PAYLOAD, b"host::\x00"))
        sent_sig = False
        while True:
            cmd, a0, a1, data = recv_msg(s)
            if cmd == CNXN:
                if a1 and a1 < 256:
                    s.close()
                    raise RuntimeError(f"Unsupported peer ADB maxdata: {a1}")
                self.sock = s
                self.peer_maxdata = min(MAX_PAYLOAD, a1 if a1 else 4096)
                self.banner = data.decode("utf-8", errors="replace").rstrip("\x00")
                return self.banner
            elif cmd == AUTH and a0 == 1:
                if len(data) != 20:
                    s.close()
                    raise RuntimeError(f"Invalid ADB AUTH token length: {len(data)} (expected 20)")
                if not sent_sig:
                    sent_sig = True
                    s.sendall(pack_msg(AUTH, 2, 0, sign_adb_token(self.key_path, data)))
                else:
                    s.sendall(pack_msg(AUTH, 3, 0, build_adb_pubkey_bytes(self.key_path)))
                    s.settimeout(30.0)
            else:
                s.close()
                raise RuntimeError(f"Unexpected ADB handshake cmd={cmd:#x} a0={a0}")

    def close(self) -> None:
        if self.sock:
            try:
                self.sock.close()
            finally:
                self.sock = None

    def __enter__(self) -> "AdbClient":
        self.connect()
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    def _open_stream(self, service: str) -> Tuple[int, int]:
        if self.sock is None:
            raise RuntimeError("ADB client not connected")
        lid = self._next_lid
        self._next_lid += 1
        self.sock.sendall(pack_msg(OPEN, lid, 0, service.encode("utf-8") + b"\x00"))
        while True:
            cmd, a0, a1, _data = recv_msg(self.sock)
            if cmd == OKAY and a1 == lid:
                return lid, a0
            if cmd == CLSE and a1 == lid:
                raise RuntimeError(f"ADB stream rejected for service {service!r}")

    def shell_raw(self, command: str, timeout: Optional[float] = None) -> bytes:
        if self.sock is None:
            raise RuntimeError("ADB client not connected")
        prev_to = self.sock.gettimeout()
        if timeout is not None:
            self.sock.settimeout(timeout)
        try:
            lid, _rid = self._open_stream("shell:" + command)
            out = bytearray()
            while True:
                cmd, a0, a1, data = recv_msg(self.sock)
                if cmd == WRTE and a1 == lid:
                    if len(out) + len(data) > 8 * 1024 * 1024:
                        raise RuntimeError("ADB shell output exceeded 8 MiB safety cap")
                    out.extend(data)
                    self.sock.sendall(pack_msg(OKAY, lid, a0))
                elif cmd == CLSE and a1 == lid:
                    self.sock.sendall(pack_msg(CLSE, lid, a0))
                    break
            return bytes(out)
        finally:
            if self.sock is not None:
                try:
                    self.sock.settimeout(prev_to)
                except OSError:
                    pass

    def shell(self, command: str, timeout: Optional[float] = None) -> Tuple[int, str]:
        marker = "__HEARTH_RC__:"
        raw = self.shell_raw(f"{command}; echo {marker}$?", timeout=timeout).decode("utf-8", errors="replace")
        raw = raw.replace("\r\n", "\n")
        idx = raw.rfind(marker)
        if idx < 0:
            return -1, raw
        output = raw[:idx]
        rc_str = raw[idx + len(marker) :].strip().splitlines()[0]
        try:
            rc = int(rc_str)
        except ValueError:
            rc = -1
        return rc, output

    def su_shell(self, command: str, timeout: Optional[float] = None) -> Tuple[int, str]:
        escaped = command.replace("'", "'\"'\"'")
        # Android 7.0 AOSP /system/xbin/su requires "su 0 sh -c ..." (rejects "su -c" with invalid uid/gid '-c')
        return self.shell(f"su 0 sh -c '{escaped}'", timeout=timeout)

    def service_command(self, service: str, timeout: float = 10.0) -> str:
        """Execute a raw ADB daemon service (e.g. 'root:', 'remount:') and return its text response."""
        if self.sock is None:
            raise RuntimeError("ADB client not connected")
        prev_to = self.sock.gettimeout()
        self.sock.settimeout(timeout)
        try:
            lid, _rid = self._open_stream(service)
            out = bytearray()
            while True:
                try:
                    cmd, a0, a1, data = recv_msg(self.sock)
                except (EOFError, OSError):
                    break
                if cmd == WRTE and a1 == lid:
                    out.extend(data)
                    try:
                        self.sock.sendall(pack_msg(OKAY, lid, a0))
                    except OSError:
                        break
                elif cmd == CLSE and a1 == lid:
                    try:
                        self.sock.sendall(pack_msg(CLSE, lid, a0))
                    except OSError:
                        pass
                    break
            return bytes(out).decode("utf-8", errors="replace").strip()
        finally:
            if self.sock is not None:
                try:
                    self.sock.settimeout(prev_to)
                except OSError:
                    pass

    def adb_root(self, reconnect_timeout: float = 12.0) -> str:
        """Restart adbd as root (ro.debuggable=1) and reconnect after the expected socket drop."""
        try:
            resp = self.service_command("root:", timeout=8.0)
        except (EOFError, OSError):
            resp = "restarting adbd as root"
        low = resp.lower()
        if "already running as root" in low:
            return resp
        if "cannot run as root" in low or "production builds" in low:
            raise RuntimeError(f"adb root refused: {resp}")
        self.close()
        deadline = time.monotonic() + max(3.0, reconnect_timeout)
        time.sleep(1.5)
        last_err: Optional[Exception] = None
        while time.monotonic() < deadline:
            try:
                self.connect()
                return resp or "restarted adbd as root"
            except Exception as e:
                last_err = e
                self.close()
                time.sleep(0.5)
        raise RuntimeError(f"Failed reconnecting after adb root: {last_err}")

    def adb_remount(self) -> str:
        """Remount /system read-write via adbd's direct mount(2) syscall (bypasses Android 7 toybox EBUSY)."""
        resp = self.service_command("remount:", timeout=10.0)
        if "succeeded" not in resp.lower():
            raise RuntimeError(f"adb remount failed: {resp!r}")
        return resp

    def push_bytes(self, data: bytes, remote_path: str, mode: int = 0o644) -> None:
        """Push binary bytes to remote_path via native ADB sync: SEND respecting peer_maxdata."""
        if self.sock is None:
            raise RuntimeError("ADB client not connected")
        lid, rid = self._open_stream("sync:")
        inbound_status = bytearray()

        def write_stream(payload: bytes) -> None:
            assert self.sock is not None
            for off in range(0, len(payload), self.peer_maxdata):
                frame = payload[off : off + self.peer_maxdata]
                self.sock.sendall(pack_msg(WRTE, lid, rid, frame))
                while True:
                    c, a0, a1, d = recv_msg(self.sock)
                    if c == OKAY and a1 == lid:
                        break
                    elif c == WRTE and a1 == lid:
                        inbound_status.extend(d)
                        self.sock.sendall(pack_msg(OKAY, lid, a0))
                    elif c == CLSE and a1 == lid:
                        raise RuntimeError("ADB sync closed prematurely during SEND")

        spec = f"{remote_path},{mode}".encode("utf-8")
        write_stream(b"SEND" + struct.pack("<I", len(spec)) + spec)
        sync_chunk_max = min(MAX_SYNC_DATA_CHUNK, max(128, self.peer_maxdata - 8))
        for off in range(0, len(data), sync_chunk_max):
            chunk = data[off : off + sync_chunk_max]
            write_stream(b"DATA" + struct.pack("<I", len(chunk)) + chunk)
        write_stream(b"DONE" + struct.pack("<I", 0))

        while len(inbound_status) < 8:
            c, a0, a1, d = recv_msg(self.sock)
            if c == WRTE and a1 == lid:
                inbound_status.extend(d)
                self.sock.sendall(pack_msg(OKAY, lid, a0))
            elif c == CLSE and a1 == lid:
                break
        try:
            self.sock.sendall(pack_msg(CLSE, lid, rid))
        except OSError:
            pass
        # M30: Require exact complete 8-byte OKAY\x00\x00\x00\x00 status frame (reject trailing garbage!)
        if len(inbound_status) != 8 or bytes(inbound_status[:4]) != b"OKAY":
            raise RuntimeError(f"ADB sync SEND failed for {remote_path}: {bytes(inbound_status)!r}")
        if struct.unpack("<I", inbound_status[4:8])[0] != 0:
            raise RuntimeError(f"ADB sync SEND returned non-zero status for {remote_path}: {bytes(inbound_status)!r}")

    def pull_bytes(self, remote_path: str, max_bytes: int = DEFAULT_MAX_PULL_BYTES) -> bytes:
        """Pull binary bytes via native ADB sync: RECV. Fails closed on premature CLSE or oversize."""
        if self.sock is None:
            raise RuntimeError("ADB client not connected")
        lid, rid = self._open_stream("sync:")
        path_b = remote_path.encode("utf-8")
        self.sock.sendall(pack_msg(WRTE, lid, rid, b"RECV" + struct.pack("<I", len(path_b)) + path_b))

        stream = bytearray()
        out = bytearray()
        done = False
        while not done:
            c, a0, a1, d = recv_msg(self.sock)
            if c == OKAY and a1 == lid:
                continue
            elif c == WRTE and a1 == lid:
                stream.extend(d)
                self.sock.sendall(pack_msg(OKAY, lid, a0))
                while len(stream) >= 8:
                    tag = bytes(stream[:4])
                    length = struct.unpack("<I", stream[4:8])[0]
                    if tag == b"DATA":
                        if length > MAX_SYNC_DATA_CHUNK:
                            raise RuntimeError(f"ADB sync DATA chunk {length} exceeds {MAX_SYNC_DATA_CHUNK}")
                        if len(out) + length > max_bytes:
                            raise RuntimeError(f"ADB sync RECV exceeded max_bytes={max_bytes}")
                        if len(stream) < 8 + length:
                            break
                        out.extend(stream[8 : 8 + length])
                        del stream[: 8 + length]
                    elif tag == b"DONE":
                        if length != 0:
                            raise RuntimeError(f"Malformed ADB sync DONE length: {length}")
                        del stream[:8]
                        done = True
                        break
                    elif tag == b"FAIL":
                        if length > 4096:
                            raise RuntimeError(f"ADB sync FAIL message too large ({length})")
                        if len(stream) < 8 + length:
                            break
                        msg = bytes(stream[8 : 8 + length]).decode("utf-8", errors="replace")
                        raise RuntimeError(f"ADB sync RECV failed for {remote_path}: {msg}")
                    else:
                        raise RuntimeError(f"Unexpected ADB sync tag {tag!r}")
            elif c == CLSE and a1 == lid:
                break
        try:
            self.sock.sendall(pack_msg(CLSE, lid, rid))
        except OSError:
            pass
        if not done:
            raise EOFError(f"ADB sync RECV truncated for {remote_path} (stream closed before DONE)")
        return bytes(out)

    def http_get_local(self, port: int, path: str, timeout: float = 5.0, max_bytes: int = 256 * 1024) -> Tuple[int, bytes]:
        """Issue an HTTP/1.1 GET over native ADB tcp:<port> forwarding (zero dependency on on-device wget/curl!)."""
        if self.sock is None:
            raise RuntimeError("ADB client not connected")
        prev_to = self.sock.gettimeout()
        self.sock.settimeout(timeout)
        lid = rid = 0
        try:
            lid, rid = self._open_stream(f"tcp:{port}")
            req = (
                f"GET {path} HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{port}\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("ascii")
            self.sock.sendall(pack_msg(WRTE, lid, rid, req))
            raw = bytearray()
            while True:
                cmd, a0, a1, data = recv_msg(self.sock)
                if cmd == OKAY and a1 == lid:
                    continue
                elif cmd == WRTE and a1 == lid:
                    if len(raw) + len(data) > max_bytes:
                        raise RuntimeError(f"ADB tcp:{port} HTTP response exceeded {max_bytes} bytes")
                    raw.extend(data)
                    self.sock.sendall(pack_msg(OKAY, lid, a0))
                elif cmd == CLSE and a1 == lid:
                    self.sock.sendall(pack_msg(CLSE, lid, a0))
                    break
            sep = raw.find(b"\r\n\r\n")
            if sep < 0:
                raise RuntimeError(f"Malformed HTTP response over ADB tcp:{port}")
            hdr_lines = raw[:sep].decode("iso-8859-1", errors="replace").split("\r\n")
            parts = hdr_lines[0].split(" ", 2)
            if len(parts) < 2:
                raise RuntimeError(f"Malformed HTTP status line: {hdr_lines[0]!r}")
            status_code = int(parts[1])
            body = bytes(raw[sep + 4 :])
            return status_code, body
        finally:
            if self.sock is not None:
                try:
                    self.sock.settimeout(prev_to)
                except OSError:
                    pass
