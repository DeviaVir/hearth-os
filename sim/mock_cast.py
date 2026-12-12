"""
Authentic TLSv1.2 Google Cast v2 mock speaker server for testing HearthOS CastClient.
Speaks real 4-byte big-endian length-prefixed CastMessage protobuf frames over TLS,
simulating a Google Home / Nest Audio speaker playing a YouTube Music queue.
"""

from __future__ import annotations

import json
import socket
import ssl
import struct
import subprocess
import tempfile
import threading
from pathlib import Path
from typing import Dict, List, Tuple

NS_CONN = "urn:x-cast:com.google.cast.tp.connection"
NS_HB = "urn:x-cast:com.google.cast.tp.heartbeat"
NS_RCVR = "urn:x-cast:com.google.cast.receiver"
NS_MEDIA = "urn:x-cast:com.google.cast.media"


def _enc_varint(val: int) -> bytes:
    out = bytearray()
    while val & ~0x7F:
        out.append((val & 0x7F) | 0x80)
        val >>= 7
    out.append(val & 0x7F)
    return bytes(out)


def _dec_varint(buf: bytes, pos: int) -> Tuple[int, int]:
    res = 0
    shift = 0
    while pos < len(buf):
        b = buf[pos]
        pos += 1
        res |= (b & 0x7F) << shift
        if not (b & 0x80):
            return res, pos
        shift += 7
    raise EOFError("Truncated varint")


def encode_cast_message(src: str, dst: str, ns: str, payload_json: str) -> bytes:
    out = bytearray()
    out += _enc_varint((1 << 3) | 0) + _enc_varint(0)  # protocol_version = 0
    for fnum, sval in ((2, src), (3, dst), (4, ns)):
        sb = sval.encode("utf-8")
        out += _enc_varint((fnum << 3) | 2) + _enc_varint(len(sb)) + sb
    out += _enc_varint((5 << 3) | 0) + _enc_varint(0)  # payload_type = STRING
    pb = payload_json.encode("utf-8")
    out += _enc_varint((6 << 3) | 2) + _enc_varint(len(pb)) + pb
    return bytes(out)


def decode_cast_message(data: bytes) -> Dict[str, str]:
    pos = 0
    fields = {"source_id": "", "destination_id": "", "namespace": "", "payload_utf8": ""}
    while pos < len(data):
        tag, pos = _dec_varint(data, pos)
        fnum = tag >> 3
        wtype = tag & 0x7
        if wtype == 0:
            _, pos = _dec_varint(data, pos)
        elif wtype == 2:
            slen, pos = _dec_varint(data, pos)
            val = data[pos : pos + slen].decode("utf-8")
            pos += slen
            if fnum == 2:
                fields["source_id"] = val
            elif fnum == 3:
                fields["destination_id"] = val
            elif fnum == 4:
                fields["namespace"] = val
            elif fnum == 6:
                fields["payload_utf8"] = val
        elif wtype == 1:
            pos += 8
        elif wtype == 5:
            pos += 4
        else:
            raise ValueError(f"Unsupported wireType {wtype}")
    return fields


def _read_exact(sock: ssl.SSLSocket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("Cast peer closed")
        buf.extend(chunk)
    return bytes(buf)


class MockCastSpeakerServer:
    """In-process TLSv1.2 Google Cast v2 speaker playing a 3-track YouTube Music queue."""

    def __init__(self, tmp_dir: Path, speaker_name: str = "Bedroom Nest Audio"):
        self.speaker_name = speaker_name
        self.cert_path = tmp_dir / "mock_cast.crt"
        self.key_path = tmp_dir / "mock_cast.key"
        subprocess.check_call(
            [
                "openssl",
                "req",
                "-x509",
                "-newkey",
                "rsa:2048",
                "-keyout",
                str(self.key_path),
                "-out",
                str(self.cert_path),
                "-days",
                "1",
                "-nodes",
                "-subj",
                "/CN=mock-google-home.local",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        self.ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.ssl_ctx.load_cert_chain(str(self.cert_path), str(self.key_path))

        self.tracks: List[Dict[str, str]] = [
            {"title": "Midnight City", "artist": "M83", "albumName": "Hurry Up, We're Dreaming"},
            {"title": "Nights", "artist": "Frank Ocean", "albumName": "Blonde"},
            {"title": "Resonance", "artist": "HOME", "albumName": "Odyssey"},
        ]
        self.track_idx = 0
        self.player_state = "PLAYING"
        self.volume = 0.55
        self.muted = False
        self.session_active = True
        self.session_id = "ytm-sess-01"
        self.transport_id = "ytm-transport-01"
        self.media_session_id = 42
        self.commands_received: List[str] = []

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.sock.listen(4)
        self._running = True
        self._thread = threading.Thread(target=self._accept_loop, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._running = False
        try:
            self.sock.close()
        except Exception:
            pass

    def _send_msg(self, conn: ssl.SSLSocket, src: str, dst: str, ns: str, obj: dict) -> None:
        body = encode_cast_message(src, dst, ns, json.dumps(obj))
        conn.sendall(struct.pack("!I", len(body)) + body)

    def _receiver_status(self, req_id: int) -> dict:
        apps = []
        if self.session_active:
            apps.append(
                {
                    "appId": "2DB7CC49",
                    "displayName": "YouTube Music",
                    "sessionId": self.session_id,
                    "transportId": self.transport_id,
                }
            )
        return {
            "type": "RECEIVER_STATUS",
            "requestId": req_id,
            "status": {
                "applications": apps,
                "volume": {"level": round(self.volume, 2), "muted": self.muted},
            },
        }

    def _media_status(self, req_id: int) -> dict:
        if not self.session_active:
            return {"type": "MEDIA_STATUS", "requestId": req_id, "status": []}
        tr = self.tracks[self.track_idx]
        return {
            "type": "MEDIA_STATUS",
            "requestId": req_id,
            "status": [
                {
                    "mediaSessionId": self.media_session_id,
                    "playerState": self.player_state,
                    "media": {"metadata": tr},
                }
            ],
        }

    def _accept_loop(self) -> None:
        while self._running:
            try:
                raw, _ = self.sock.accept()
                threading.Thread(target=self._handle_raw_client, args=(raw,), daemon=True).start()
            except Exception:
                break

    def _handle_raw_client(self, raw: socket.socket) -> None:
        conn = None
        try:
            conn = self.ssl_ctx.wrap_socket(raw, server_side=True)
            self._handle_client(conn)
        except Exception:
            pass
        finally:
            try:
                (conn or raw).close()
            except Exception:
                pass

    def _handle_client(self, conn: ssl.SSLSocket) -> None:
        try:
            while self._running:
                hdr = _read_exact(conn, 4)
                flen = struct.unpack("!I", hdr)[0]
                raw = _read_exact(conn, flen)
                msg = decode_cast_message(raw)
                ns = msg["namespace"]
                src = msg["source_id"]
                dst = msg["destination_id"]
                payload = json.loads(msg["payload_utf8"])
                mtype = payload.get("type", "")
                req_id = payload.get("requestId", 0)
                self.commands_received.append(f"{ns}:{mtype}")

                if ns == NS_HB and mtype == "PING":
                    self._send_msg(conn, "receiver-0", src, NS_HB, {"type": "PONG"})
                elif ns == NS_RCVR and mtype == "GET_STATUS":
                    self._send_msg(conn, "receiver-0", src, NS_RCVR, self._receiver_status(req_id))
                elif ns == NS_RCVR and mtype == "SET_VOLUME":
                    v = payload.get("volume", {})
                    if "level" in v:
                        self.volume = max(0.0, min(1.0, float(v["level"])))
                    if "muted" in v:
                        self.muted = bool(v["muted"])
                    self._send_msg(conn, "receiver-0", "*", NS_RCVR, self._receiver_status(req_id))
                elif ns == NS_RCVR and mtype == "STOP":
                    if payload.get("sessionId") == self.session_id:
                        self.session_active = False
                        self.player_state = "IDLE"
                        self._send_msg(conn, "receiver-0", "*", NS_RCVR, self._receiver_status(req_id))
                elif ns == NS_MEDIA and dst == self.transport_id and mtype == "GET_STATUS":
                    self._send_msg(conn, self.transport_id, src, NS_MEDIA, self._media_status(req_id))
                elif ns == NS_MEDIA and dst == self.transport_id and payload.get("mediaSessionId") == self.media_session_id:
                    if mtype == "PAUSE":
                        self.player_state = "PAUSED"
                        self._send_msg(conn, self.transport_id, "*", NS_MEDIA, self._media_status(req_id))
                    elif mtype == "PLAY":
                        self.player_state = "PLAYING"
                        self._send_msg(conn, self.transport_id, "*", NS_MEDIA, self._media_status(req_id))
                    elif mtype == "QUEUE_UPDATE":
                        jump = int(payload.get("jump", 0))
                        self.track_idx = (self.track_idx + jump) % len(self.tracks)
                        self.player_state = "PLAYING"
                        self._send_msg(conn, self.transport_id, "*", NS_MEDIA, self._media_status(req_id))
        except Exception:
            pass
