"""End-to-end tests for hardened OpenClaw installer, fail-closed bootloader gate, and ADB protocol."""

from __future__ import annotations

import base64
import hashlib
import json
import socket
import struct
import tarfile
import threading
from pathlib import Path
from typing import Optional
import pytest

from installer.adb_client import AUTH, CLSE, CNXN, OKAY, OPEN, WRTE, AdbClient, pack_msg, recv_msg
from installer.install import EXPECTED_BOOT_SIZE, evaluate_bootloader_safety, main as install_main
from installer.package_bundle import package_openclaw_bundle


class MockAdbDevice:
    """In-memory TCP server implementing ADB wire protocol with maxdata, pubkey enroll & fault injection."""

    def __init__(
        self,
        verified_boot_state: str = "",
        flash_locked: str = "0",
        maxdata: int = 4096,
        truncate_recv: bool = False,
        require_pubkey_enroll: bool = False,
        app_ready: bool = True,
        expected_version: str = "0.6.7",
        no_sha256sum: bool = False,
        fail_config_probe: bool = False,
        fail_config_copy: bool = False,
    ):
        self.verified_boot_state = verified_boot_state
        self.flash_locked = flash_locked
        self.maxdata = maxdata
        self.truncate_recv = truncate_recv
        self.require_pubkey_enroll = require_pubkey_enroll
        self.app_ready = app_ready
        self.expected_version = expected_version
        self.no_sha256sum = no_sha256sum
        self.fail_config_probe = fail_config_probe
        self.fail_config_copy = fail_config_copy
        self.enrolled_pubkeys: list[bytes] = []
        self.files: dict[str, bytes] = {
            "/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/boot": b"STOCKBOOT" + b"\x00" * (EXPECTED_BOOT_SIZE - 9),
            "/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/recovery": b"STOCKREC" + b"\x00" * 4088,
            "/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/lk": b"STOCKLK" + b"\x00" * 4089,
            "/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/seccfg": b"SECCFG" + b"\x00" * 4090,
            "/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/para": b"PARA" + b"\x00" * 4092,
        }
        self.installed_pkgs: set[str] = {"cloud.shelly.stargate"}
        self.disabled_pkgs: set[str] = set()
        self.boot_writes: int = 0
        self.max_wrte_seen: int = 0
        self.adbd_is_root: bool = False
        self.system_rw: bool = False
        self.root_calls: int = 0
        self.remount_calls: int = 0
        self._srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._srv.bind(("127.0.0.1", 0))
        self._srv.listen(8)
        self.port = self._srv.getsockname()[1]
        self._running = True
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._thread.start()

    def stop(self):
        self._running = False
        try:
            self._srv.close()
        except Exception:
            pass

    def _serve(self):
        while self._running:
            try:
                conn, _ = self._srv.accept()
            except OSError:
                break
            threading.Thread(target=self._handle_conn, args=(conn,), daemon=True).start()

    def _exec_shell(self, cmd: str) -> str:
        marker = "__HEARTH_RC__:"
        inner = cmd
        if "; echo " + marker in inner:
            inner = inner.split("; echo " + marker)[0]
        if inner.startswith("su -c '"):
            return f"su: invalid uid/gid '-c'\n{marker}1\n"
        if inner.startswith("su 0 sh -c '") and inner.endswith("'"):
            inner = inner[12:-1]

        rc = 0
        out = ""
        if inner == "id":
            out = "uid=0(root) gid=0(root) context=u:r:su:s0\n"
        elif inner.startswith("getprop "):
            prop = inner.split()[1]
            props = {
                "ro.product.device": "K400_MT6580_32_N",
                "ro.serialno": "SAWD89D06652H",
                "ro.build.fingerprint": "G-tab/P789/P789:6.0/MRA58K/20180315.104211:user/release-keys",
                "ro.boot.verifiedbootstate": self.verified_boot_state,
                "ro.boot.flash.locked": self.flash_locked,
                "ro.boot.veritymode": "",
                "ro.oem_unlock_supported": "1",
                "ro.debuggable": "1",
            }
            out = props.get(prop, "") + "\n"
        elif inner == "uname -a":
            out = "Linux localhost 3.18.35+ #2 SMP PREEMPT armv7l\n"
        elif inner == "cat /proc/cmdline":
            vb = f" androidboot.verifiedbootstate={self.verified_boot_state}" if self.verified_boot_state else ""
            lk = f" androidboot.flash.locked={self.flash_locked}" if self.flash_locked else ""
            out = f"bootopt=64S3,32S1,32S1{vb}{lk}\n"
        elif "ls -l " in inner and "/boot" in inner:
            out = "lrwxrwxrwx root root boot -> /dev/block/mmcblk0p7\n"
        elif "sha256sum " in inner:
            if self.no_sha256sum:
                rc = 127
                out = "sha256sum: not found\n"
            else:
                path = inner.split("sha256sum ")[1].split()[0]
                if path in self.files:
                    out = f"{hashlib.sha256(self.files[path]).hexdigest()}  {path}\n"
                else:
                    rc = 1
        elif "sha1sum " in inner:
            path = inner.split("sha1sum ")[1].split()[0]
            if path in self.files:
                out = f"{hashlib.sha1(self.files[path]).hexdigest()}  {path}\n"
            else:
                rc = 1
        elif "md5sum " in inner:
            path = inner.split("md5sum ")[1].split()[0]
            if path in self.files:
                out = f"{hashlib.md5(self.files[path]).hexdigest()}  {path}\n"
            else:
                rc = 1
        elif "__HEARTH_EXISTS__" in inner and "if [ -e " in inner:
            if self.fail_config_probe:
                rc = 1
                out = "permission denied\n"
            else:
                probe_path = inner.split("if [ -e ")[1].split(" ]")[0].strip()
                out = "__HEARTH_EXISTS__\n" if probe_path in self.files else "__HEARTH_ABSENT__\n"
        elif inner.startswith("cat /data/data/org.hearthos.panel/files/") or inner.startswith("cat /data/local/tmp/hearthos-debloated.list"):
            cat_path = inner.split("cat ", 1)[1].split()[0]
            raw_cfg = self.files.get(cat_path)
            if raw_cfg is not None:
                out = raw_cfg.decode("utf-8")
            else:
                rc = 1
        elif inner.startswith("cat /proc/meminfo"):
            avail = 420000 if "com.android.email" in self.disabled_pkgs else 280000
            out = (
                "MemTotal:         972800 kB\n"
                "MemFree:          102400 kB\n"
                f"MemAvailable:     {avail} kB\n"
                "Buffers:           20480 kB\n"
                "Cached:           160000 kB\n"
            )
        elif "UID_GID=" in inner and "config.json" in inner:
            if self.fail_config_copy:
                rc = 1
                out = "cp: write error\n"
            else:
                for seg in inner.split("&&"):
                    seg = seg.strip()
                    if seg.startswith("cp "):
                        parts = seg.split()
                        src_tmp, dst_tmp = parts[1], parts[2]
                        if src_tmp in self.files:
                            dst_final = dst_tmp[:-4] if dst_tmp.endswith(".tmp") else dst_tmp
                            self.files[dst_final] = self.files[src_tmp]
                        else:
                            rc = 1
                    elif seg.startswith("rm -f "):
                        for rf in seg.split()[2:]:
                            self.files.pop(rf, None)
        elif "dd if=" in inner and "of=" in inner:
            for p in inner.split("&&"):
                p = p.strip()
                if p.startswith("dd if="):
                    src = p.split("dd if=")[1].split()[0]
                    dst = p.split("of=")[1].split()[0]
                    if src in self.files:
                        self.files[dst] = self.files[src]
                        if dst.endswith("/boot"):
                            self.boot_writes += 1
                    else:
                        rc = 1
        elif inner.startswith("grep ' /system ' /proc/mounts"):
            mode = "rw" if self.system_rw else "ro"
            out = f"/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/system /system ext4 {mode},seclabel,relatime,data=ordered 0 0\n"
        elif inner.startswith("test -d /system/priv-app/HearthOS"):
            out = "PRESENT\n" if "/system/priv-app/HearthOS/HearthOS.apk" in self.files else "ABSENT\n"
        elif "mkdir -p /system/priv-app/HearthOS" in inner and "cp " in inner:
            if not self.system_rw:
                rc = 1
                out = "cp: Read-only file system\n"
            else:
                src = inner.split("cp ", 1)[1].split()[0]
                if src in self.files:
                    self.files["/system/priv-app/HearthOS/HearthOS.apk"] = self.files[src]
                else:
                    rc = 1
        elif inner.startswith("rm -rf /system/priv-app/HearthOS"):
            if not self.system_rw:
                rc = 1
                out = "rm: Read-only file system\n"
            else:
                self.files.pop("/system/priv-app/HearthOS/HearthOS.apk", None)
        elif inner.startswith("rm -"):
            for f in inner.split()[2:]:
                self.files.pop(f, None)
        elif inner.startswith("pm install"):
            self.installed_pkgs.add("org.hearthos.panel")
            out = "Success\n"
        elif inner.startswith("pm disable-user"):
            self.disabled_pkgs.add(inner.split("2>")[0].split()[-1])
        elif inner.startswith("pm enable"):
            self.disabled_pkgs.discard(inner.split("2>")[0].split()[-1])
        elif inner.startswith("pm uninstall"):
            self.installed_pkgs.discard(inner.split()[-1])
            out = "Success\n"
        elif inner.startswith("pm list packages"):
            clean = inner.split("2>")[0].strip()
            parts = clean.split()
            enabled_only = "-e" in parts
            if parts[-1] in ("packages", "-e"):
                pkgs = sorted(
                    p for p in self.installed_pkgs
                    if (not enabled_only or p not in self.disabled_pkgs)
                )
                out = "".join(f"package:{p}\n" for p in pkgs)
            else:
                pkg = parts[-1]
                present = pkg in self.installed_pkgs and (not enabled_only or pkg not in self.disabled_pkgs)
                out = f"package:{pkg}\n" if present else ""
        elif "sht3x_access" in inner:
            out = "21.40:46.20\n"
        elif "red_enable" in inner:
            out = "0\n"
        elif "lcd-backlight" in inner:
            out = "150\n"
        return f"{out}{marker}{rc}\n"

    def _handle_conn(self, conn: socket.socket):
        try:
            cmd, a0, a1, data = recv_msg(conn)
            assert cmd == CNXN
            conn.sendall(pack_msg(AUTH, 1, 0, b"01234567890123456789"))
            cmd, a0, a1, data = recv_msg(conn)
            assert cmd == AUTH and a0 == 2 and len(data) == 256
            if self.require_pubkey_enroll:
                # Reject initial signature to force OpenSSL 3 DER public-key enrollment (AUTH type 3)!
                conn.sendall(pack_msg(AUTH, 1, 0, b"98765432109876543210"))
                cmd, a0, a1, data = recv_msg(conn)
                assert cmd == AUTH and a0 == 3
                self.enrolled_pubkeys.append(data)
            conn.sendall(pack_msg(CNXN, 0x01000000, self.maxdata, b"device::ro.product.device=k400_mt6580_32_n\x00"))

            sync_streams: dict[int, dict] = {}
            rid_counter = 100
            while True:
                cmd, a0, a1, data = recv_msg(conn)
                if cmd == OPEN:
                    lid = a0
                    rid = rid_counter
                    rid_counter += 1
                    svc = data.rstrip(b"\x00").decode("utf-8", errors="replace")
                    conn.sendall(pack_msg(OKAY, rid, lid))
                    if svc.startswith("shell:"):
                        out = self._exec_shell(svc[6:]).encode("utf-8")
                        conn.sendall(pack_msg(WRTE, rid, lid, out))
                        recv_msg(conn)
                        conn.sendall(pack_msg(CLSE, rid, lid))
                    elif svc == "root:":
                        self.root_calls += 1
                        if self.adbd_is_root:
                            conn.sendall(pack_msg(WRTE, rid, lid, b"adbd is already running as root\n"))
                            recv_msg(conn)
                            conn.sendall(pack_msg(CLSE, rid, lid))
                        else:
                            self.adbd_is_root = True
                            conn.sendall(pack_msg(WRTE, rid, lid, b"restarting adbd as root\n"))
                            return
                    elif svc == "remount:":
                        self.remount_calls += 1
                        if not self.adbd_is_root:
                            msg = b"Not running as root. Try \"adb root\" first.\n"
                        else:
                            self.system_rw = True
                            msg = b"remount succeeded\n"
                        conn.sendall(pack_msg(WRTE, rid, lid, msg))
                        recv_msg(conn)
                        conn.sendall(pack_msg(CLSE, rid, lid))
                    elif svc == "tcp:8021":
                        sync_streams[rid] = {"kind": "tcp8021", "lid": lid}
                    elif svc == "sync:":
                        sync_streams[rid] = {"kind": "sync", "lid": lid, "buf": bytearray(), "path": None, "data": bytearray()}
                elif cmd == WRTE:
                    self.max_wrte_seen = max(self.max_wrte_seen, len(data))
                    lid, rid = a0, a1
                    conn.sendall(pack_msg(OKAY, rid, lid))
                    st = sync_streams.get(rid)
                    if not st:
                        continue
                    if st.get("kind") == "tcp8021":
                        body_obj = {
                            "ok": True,
                            "ready": bool(self.app_ready and "org.hearthos.panel" not in self.disabled_pkgs),
                            "version": self.expected_version,
                            "version_code": 607,
                            "control_ticks": 3 if self.app_ready else 1,
                            "last_tick_age_sec": 1,
                            "actuator_fault": not self.app_ready,
                            "config_corrupt": False,
                            "has_sensor": True,
                        }
                        body = json.dumps(body_obj).encode("utf-8")
                        resp = (
                            f"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                            f"Content-Length: {len(body)}\r\nConnection: close\r\n\r\n"
                        ).encode("ascii") + body
                        conn.sendall(pack_msg(WRTE, rid, lid, resp))
                        recv_msg(conn)
                        conn.sendall(pack_msg(CLSE, rid, lid))
                        sync_streams.pop(rid, None)
                        continue
                    st["buf"].extend(data)
                    buf = st["buf"]
                    while len(buf) >= 8:
                        tag = bytes(buf[:4])
                        n = struct.unpack("<I", buf[4:8])[0]
                        if tag == b"SEND":
                            if len(buf) < 8 + n:
                                break
                            st["path"] = bytes(buf[8 : 8 + n]).decode("utf-8").split(",")[0]
                            st["data"] = bytearray()
                            del buf[: 8 + n]
                        elif tag == b"DATA":
                            if len(buf) < 8 + n:
                                break
                            st["data"].extend(buf[8 : 8 + n])
                            del buf[: 8 + n]
                        elif tag == b"DONE":
                            self.files[st["path"]] = bytes(st["data"])
                            del buf[:8]
                            conn.sendall(pack_msg(WRTE, rid, lid, b"OKAY\x00\x00\x00\x00"))
                        elif tag == b"RECV":
                            if len(buf) < 8 + n:
                                break
                            path = bytes(buf[8 : 8 + n]).decode("utf-8")
                            del buf[: 8 + n]
                            blob = self.files.get(path)
                            if blob is None:
                                msg = b"no such file"
                                conn.sendall(pack_msg(WRTE, rid, lid, b"FAIL" + struct.pack("<I", len(msg)) + msg))
                            else:
                                for off in range(0, len(blob), 65536):
                                    chunk = blob[off : off + 65536]
                                    conn.sendall(pack_msg(WRTE, rid, lid, b"DATA" + struct.pack("<I", len(chunk)) + chunk))
                                    if self.truncate_recv:
                                        conn.sendall(pack_msg(CLSE, rid, lid))
                                        return
                                conn.sendall(pack_msg(WRTE, rid, lid, b"DONE\x00\x00\x00\x00"))
                        else:
                            break
                elif cmd == CLSE:
                    sync_streams.pop(a1, None)
        except Exception:
            pass
        finally:
            conn.close()


@pytest.mark.parametrize(
    "props,cmdline,expected_safe",
    [
        ({"ro.boot.verifiedbootstate": "orange", "ro.boot.flash.locked": "1"}, "", False),
        ({"ro.boot.verifiedbootstate": "", "ro.boot.flash.locked": "", "ro.build.fingerprint": "userdebug/test-keys"}, "", False),
        ({"ro.boot.verifiedbootstate": "red", "ro.boot.flash.locked": "0"}, "androidboot.verifiedbootstate=orange", False),
        ({"ro.boot.verifiedbootstate": "", "ro.boot.flash.locked": "1"}, "androidboot.verifiedbootstate=orange", False),
        ({"ro.boot.verifiedbootstate": "green", "ro.boot.flash.locked": "0"}, "", False),
        ({"ro.boot.verifiedbootstate": "", "ro.boot.flash.locked": ""}, "androidboot.verifiedbootstate=orange_unrelated androidboot.flash.locked=0", False),
        # F65: Duplicate contradictory cmdline values MUST fail closed!
        ({"ro.boot.verifiedbootstate": "", "ro.boot.flash.locked": "0"}, "androidboot.verifiedbootstate=green androidboot.verifiedbootstate=orange", False),
        ({"ro.boot.verifiedbootstate": "orange", "ro.boot.flash.locked": ""}, "androidboot.flash.locked=1 androidboot.flash.locked=0", False),
        ({"ro.boot.verifiedbootstate": "orange", "ro.boot.flash.locked": "0"}, "androidboot.verifiedbootstate=orange androidboot.flash.locked=0", True),
    ],
)
def test_bootloader_safety_gate_fail_closed_matrix(props, cmdline, expected_safe):
    safe, _reason = evaluate_bootloader_safety(props, cmdline)
    assert safe is expected_safe


def test_adb_pull_rejects_premature_clse_honors_maxdata_and_enrolls_pubkey_openssl3(tmp_path: Path):
    # F70: Exercise second-AUTH public-key enrollment via ASN.1 DER parser!
    dev = MockAdbDevice(maxdata=4096, truncate_recv=True, require_pubkey_enroll=True)
    try:
        with AdbClient("127.0.0.1", dev.port, tmp_path / "adbkey") as adb:
            assert adb.peer_maxdata == 4096
            assert len(dev.enrolled_pubkeys) == 1
            b64_part = dev.enrolled_pubkeys[0].split(b" ", 1)[0]
            raw_rsa = base64.b64decode(b64_part)
            assert len(raw_rsa) == 524  # Android RSAPublicKey struct = (2 + 64 + 64 + 1) * 4 bytes!
            adb.push_bytes(b"A" * 20000, "/data/local/tmp/big.bin")
            assert dev.max_wrte_seen <= 4096
            assert dev.files["/data/local/tmp/big.bin"] == b"A" * 20000
            with pytest.raises(EOFError, match="truncated"):
                adb.pull_bytes("/data/local/tmp/big.bin")
    finally:
        dev.stop()


def _make_test_bundle(tmp_path: Path, monkeypatch, base_stock_sha: Optional[str] = None) -> tuple[Path, str]:
    monkeypatch.setattr("installer.package_bundle.verify_apk_badging", lambda *a, **k: None)
    repo_root = Path(__file__).resolve().parent.parent
    apk = tmp_path / "hearth-os-panel-v0.6.7.apk"
    apk.write_bytes(b"PK\x03\x04mock-apk-data")
    boot = tmp_path / "hearth-boot-patched.img"
    boot.write_bytes(b"PATCHEDBOOT" + b"\x00" * (EXPECTED_BOOT_SIZE - 11))
    if base_stock_sha is None:
        base_stock_sha = hashlib.sha256(b"STOCKBOOT" + b"\x00" * (EXPECTED_BOOT_SIZE - 9)).hexdigest()
    tarball = tmp_path / "bundle.tar.gz"
    info = package_openclaw_bundle(
        repo_root=repo_root,
        version="0.6.7",
        version_code=607,
        apk_path=apk,
        boot_img_path=boot,
        out_tarball=tarball,
        private_key_path=tmp_path / "ed25519.key",
        base_stock_boot_sha256=base_stock_sha,
        generate_dev_key=True,
    )
    unpack_dir = tmp_path / "unpacked"
    with tarfile.open(tarball, "r:gz") as tf:
        tf.extractall(unpack_dir, filter="data")
    return unpack_dir / "hearth-os-v0.6.7-openclaw", info["ota_public_key_hex"]


def test_installer_config_merge_readiness_gate_and_immutable_backup(tmp_path: Path, capsys, monkeypatch):
    bundle_dir, pub_hex = _make_test_bundle(tmp_path, monkeypatch)
    dev = MockAdbDevice(verified_boot_state="orange", flash_locked="0", maxdata=256 * 1024, app_ready=True)
    # Pre-seed an existing commissioned config with relayInverted=True and hueCertPinSha256!
    dev.files["/data/data/org.hearthos.panel/files/config.json"] = json.dumps({
        "roomName": "OldRoom",
        "relayInverted": True,
        "hueCertPinSha256": "deadbeef" * 8,
        "apiToken": "existingtoken1234567890abcdef12",
    }).encode("utf-8")

    key_path = tmp_path / "adbkey"
    backup_dir = tmp_path / "backup"
    stock_boot_sha = hashlib.sha256(dev.files["/dev/block/platform/mtk-msdc.0/11120000.msdc0/by-name/boot"]).hexdigest()
    try:
        # 1. Default --apply is USERSPACE-ONLY and MERGES --room without wiping relayInverted/pin/token!
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--bundle-dir", str(bundle_dir),
            "--backup-dir", str(backup_dir), "--pubkey-hex", pub_hex,
            "--room", "Kitchen", "--apply",
        ]) == 0
        res1 = json.loads(capsys.readouterr().out)
        assert res1["ok"] is True and res1["kernel_flashed"] is False
        assert dev.boot_writes == 0
        assert (backup_dir / "stock-original" / "boot.img").exists()
        merged_cfg = json.loads(dev.files["/data/data/org.hearthos.panel/files/config.json"].decode("utf-8"))
        assert merged_cfg["roomName"] == "Kitchen"
        assert merged_cfg["relayInverted"] is True  # F04: MUST NOT be wiped!
        assert merged_cfg["hueCertPinSha256"] == "deadbeef" * 8
        assert merged_cfg["apiToken"] == "existingtoken1234567890abcdef12"
        # Pass-4 Mythos #2: commissioning.json written atomically alongside config.json!
        comm_cfg = json.loads(dev.files["/data/data/org.hearthos.panel/files/commissioning.json"].decode("utf-8"))
        assert comm_cfg["relayInverted"] is True

        # 2. Explicit opt-in kernel flash succeeds on unlocked device AND preserves stock-original untouched!
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--bundle-dir", str(bundle_dir),
            "--backup-dir", str(backup_dir), "--pubkey-hex", pub_hex,
            "--apply", "--flash-kernel", "--confirm-brom-recovery",
        ]) == 0
        res2 = json.loads(capsys.readouterr().out)
        assert res2["ok"] is True and res2["kernel_flashed"] is True
        assert dev.boot_writes == 1
        assert hashlib.sha256((backup_dir / "stock-original" / "boot.img").read_bytes()).hexdigest() == stock_boot_sha

        # 3. Rollback validates immutable baseline and restores original stock boot.img
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--backup-dir", str(backup_dir),
            "--rollback", "--restore-kernel",
        ]) == 0
        rb = json.loads(capsys.readouterr().out)
        assert rb["ok"] is True
        assert rb["rollback"]["restored_boot_sha256"] == stock_boot_sha
        assert rb["rollback"]["stock_stargate_launched"] is True
    finally:
        dev.stop()


def test_installer_refuses_to_disable_stargate_when_app_readiness_fails(tmp_path: Path, capsys, monkeypatch):
    """C3 / H15 / Mythos H3+H4: Real _poll_app_readiness fails on actuator_fault even with stale boot_healthy,
    disables HearthOS (no dual controller!), and leaves stock Stargate enabled."""
    bundle_dir, pub_hex = _make_test_bundle(tmp_path, monkeypatch)
    # Use real _poll_app_readiness with short 1.2s timeout (NO mocking out _poll_app_readiness!)
    from installer import install as inst_mod
    orig_poll = inst_mod._poll_app_readiness
    monkeypatch.setattr(
        inst_mod,
        "_poll_app_readiness",
        lambda adb, expected_version, expected_version_code, timeout_sec=15.0: orig_poll(
            adb, expected_version, expected_version_code, timeout_sec=1.2
        ),
    )
    dev = MockAdbDevice(verified_boot_state="orange", flash_locked="0", maxdata=256 * 1024, app_ready=False)
    # Plant a stale boot_healthy marker to prove C3/Mythos H3 is truly fixed!
    dev.files["/data/data/org.hearthos.panel/files/boot_healthy"] = b"0.6.7:607\n"
    try:
        with pytest.raises(RuntimeError, match="readiness gate FAILED"):
            install_main([
                "--host", "127.0.0.1", "--port", str(dev.port),
                "--key", str(tmp_path / "adbkey"), "--bundle-dir", str(bundle_dir),
                "--backup-dir", str(tmp_path / "bak"), "--pubkey-hex", pub_hex, "--apply",
            ])
        assert "cloud.shelly.stargate" not in dev.disabled_pkgs
        assert "org.hearthos.panel" in dev.disabled_pkgs  # Mythos H4: failed candidate disabled!
    finally:
        dev.stop()


def test_installer_override_lk_gate_still_rejects_explicit_lock_and_corrupt_cfg(tmp_path: Path, capsys, monkeypatch):
    """H16 + C4: --override-lk-gate MUST reject flash.locked=1; corrupt config.json MUST abort rather than overwrite."""
    bundle_dir, pub_hex = _make_test_bundle(tmp_path, monkeypatch)
    dev_locked = MockAdbDevice(verified_boot_state="green", flash_locked="1", maxdata=256 * 1024, app_ready=True)
    try:
        with pytest.raises(RuntimeError, match="Bootloader gate rejected --flash-kernel"):
            install_main([
                "--host", "127.0.0.1", "--port", str(dev_locked.port),
                "--key", str(tmp_path / "adbkey"), "--bundle-dir", str(bundle_dir),
                "--backup-dir", str(tmp_path / "bak1"), "--pubkey-hex", pub_hex,
                "--apply", "--flash-kernel", "--confirm-brom-recovery", "--override-lk-gate",
            ])
        assert dev_locked.boot_writes == 0
    finally:
        dev_locked.stop()

    dev_corrupt = MockAdbDevice(verified_boot_state="orange", flash_locked="0", maxdata=256 * 1024, app_ready=True)
    dev_corrupt.files["/data/data/org.hearthos.panel/files/config.json"] = b"{broken-json"
    try:
        with pytest.raises(RuntimeError, match="invalid JSON"):
            install_main([
                "--host", "127.0.0.1", "--port", str(dev_corrupt.port),
                "--key", str(tmp_path / "adbkey2"), "--bundle-dir", str(bundle_dir),
                "--backup-dir", str(tmp_path / "bak2"), "--pubkey-hex", pub_hex,
                "--room", "Kitchen", "--apply",
            ])
        # Corrupt file must NOT have been overwritten!
        assert dev_corrupt.files["/data/data/org.hearthos.panel/files/config.json"] == b"{broken-json"
    finally:
        dev_corrupt.stop()


def test_installer_android7_no_sha256sum_no_wget_and_reenable_after_prior_failure(tmp_path: Path, capsys, monkeypatch):
    """Pass-4 Mythos #3/#4 + H5: Works on Android 7.0 lacking sha256sum/wget/curl via sha1sum + native ADB tcp:8021,
    re-enables HearthOS after a prior failed install disabled it, and aborts on config-probe error."""
    bundle_dir, pub_hex = _make_test_bundle(tmp_path, monkeypatch)
    # Simulate Android 7.0 WITHOUT sha256sum and with HearthOS previously disabled by a failed earlier run!
    dev = MockAdbDevice(
        verified_boot_state="orange",
        flash_locked="0",
        maxdata=256 * 1024,
        app_ready=True,
        no_sha256sum=True,
    )
    dev.installed_pkgs.add("org.hearthos.panel")
    dev.disabled_pkgs.add("org.hearthos.panel")
    key_path = tmp_path / "adbkey"
    backup_dir = tmp_path / "bak-a7"
    try:
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--bundle-dir", str(bundle_dir),
            "--backup-dir", str(backup_dir), "--pubkey-hex", pub_hex,
            "--apply", "--flash-kernel", "--confirm-brom-recovery",
        ]) == 0
        res = json.loads(capsys.readouterr().out)
        assert res["ok"] is True and res["kernel_flashed"] is True
        assert "org.hearthos.panel" not in dev.disabled_pkgs
        assert res["backup"]["partitions"]["boot"]["device_checksum_alg"] == "sha1"

        # Rollback --restore-kernel also works without on-device sha256sum!
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--backup-dir", str(backup_dir),
            "--rollback", "--restore-kernel",
        ]) == 0
        rb = json.loads(capsys.readouterr().out)
        assert rb["ok"] is True

        # Pass-4 H5: Config existence probe failure MUST abort instead of assuming absent!
        dev.fail_config_probe = True
        with pytest.raises(RuntimeError, match="Failed probing"):
            install_main([
                "--host", "127.0.0.1", "--port", str(dev.port),
                "--key", str(key_path), "--bundle-dir", str(bundle_dir),
                "--backup-dir", str(backup_dir), "--pubkey-hex", pub_hex,
                "--room", "Living", "--apply",
            ])
    finally:
        dev.stop()


def test_manifest_and_installer_reject_boot_image_without_base_stock_sha256(tmp_path: Path):
    """Pass-4 H6 / Mythos #5: Signed boot_image MUST include valid 64-hex base_stock_sha256."""
    from ota.crypto import generate_keypair
    from ota.release import build_signed_manifest

    kp = generate_keypair()
    apk = tmp_path / "app.apk"
    apk.write_bytes(b"PK\x03\x04test")
    boot = tmp_path / "boot.img"
    boot.write_bytes(b"BOOT" + b"\x00" * (EXPECTED_BOOT_SIZE - 4))
    with pytest.raises(ValueError, match="base_stock_boot_sha256"):
        build_signed_manifest(
            version="0.5.3",
            version_code=503,
            apk_path=apk,
            apk_url="https://example.invalid/app.apk",
            private_key_hex=kp.private_hex,
            boot_img_path=boot,
            base_stock_boot_sha256="",
        )


def test_installer_quarantined_config_preserves_polarity_and_post_replace_failure_restores_stargate(
    tmp_path: Path, capsys, monkeypatch
):
    """Pass-5 C1 + H5: Quarantined config MUST NOT lose relayInverted=True on --room --apply,
    requires --clear-corrupt-lock --relay-inverted, and post-replacement copy failure restores Stargate."""
    bundle_dir, pub_hex = _make_test_bundle(tmp_path, monkeypatch)
    dev = MockAdbDevice(verified_boot_state="orange", flash_locked="0", maxdata=256 * 1024, app_ready=True)
    dev.installed_pkgs.add("org.hearthos.panel")
    # Simulate quarantined corrupt config: config.json absent, commissioning.json has relayInverted=True, lock exists!
    comm_path = "/data/data/org.hearthos.panel/files/commissioning.json"
    lock_path = "/data/data/org.hearthos.panel/files/config.corrupt.lock"
    dev.files[comm_path] = json.dumps({"relayInverted": True, "coolingInstalled": False}).encode("utf-8")
    dev.files[lock_path] = b"corrupt:12345\n"
    key_path = tmp_path / "adbkey"
    bak_dir = tmp_path / "bak-q"
    try:
        # 1. Ordinary --room --apply MUST refuse and leave commissioning.json untouched!
        with pytest.raises(RuntimeError, match="config.corrupt.lock"):
            install_main([
                "--host", "127.0.0.1", "--port", str(dev.port),
                "--key", str(key_path), "--bundle-dir", str(bundle_dir),
                "--backup-dir", str(bak_dir), "--pubkey-hex", pub_hex,
                "--room", "Bedroom", "--apply",
            ])
        assert json.loads(dev.files[comm_path].decode("utf-8"))["relayInverted"] is True
        assert lock_path in dev.files
        capsys.readouterr()

        # 1b. Pass-7 CRITICAL: "relayInverted": null in config.json MUST be rejected, never silently flattened to False!
        cfg_path = "/data/data/org.hearthos.panel/files/config.json"
        dev.files.pop(lock_path, None)
        dev.files[cfg_path] = json.dumps({"relayInverted": None, "roomName": "Old"}).encode("utf-8")
        with pytest.raises(RuntimeError, match="non-boolean relayInverted"):
            install_main([
                "--host", "127.0.0.1", "--port", str(dev.port),
                "--key", str(key_path), "--bundle-dir", str(bundle_dir),
                "--backup-dir", str(bak_dir), "--pubkey-hex", pub_hex,
                "--room", "Bedroom", "--apply",
            ])
        assert json.loads(dev.files[comm_path].decode("utf-8"))["relayInverted"] is True
        dev.files.pop(cfg_path, None)
        dev.files[lock_path] = b"corrupt:12345\n"
        capsys.readouterr()

        # 2. Explicit recovery with --clear-corrupt-lock --relay-inverted true succeeds and removes lock!
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--bundle-dir", str(bundle_dir),
            "--backup-dir", str(bak_dir), "--pubkey-hex", pub_hex,
            "--room", "Bedroom", "--relay-inverted", "true", "--clear-corrupt-lock", "--apply",
        ]) == 0
        res = json.loads(capsys.readouterr().out)
        assert res["ok"] is True
        assert lock_path not in dev.files
        assert json.loads(dev.files[comm_path].decode("utf-8"))["relayInverted"] is True

        # 3. Pass-5 H5: Post-replacement config-copy failure MUST disable HearthOS & re-enable Stargate!
        dev.fail_config_copy = True
        with pytest.raises(RuntimeError, match="Failed merging config"):
            install_main([
                "--host", "127.0.0.1", "--port", str(dev.port),
                "--key", str(key_path), "--bundle-dir", str(bundle_dir),
                "--backup-dir", str(bak_dir), "--pubkey-hex", pub_hex,
                "--room", "Office", "--apply",
            ])
        assert "org.hearthos.panel" in dev.disabled_pkgs
        assert "cloud.shelly.stargate" not in dev.disabled_pkgs
    finally:
        dev.stop()


def test_installer_debloat_and_reversible_rollback(tmp_path: Path, capsys, monkeypatch):
    """v0.6.5: --debloat disables only present bloat packages, never protected packages, reports meminfo,
    and --rollback re-enables every package tracked in /data/local/tmp/hearthos-debloated.list."""
    from installer.install import DEBLOAT_CANDIDATE_PACKAGES, PROTECTED_PACKAGES, DEBLOAT_STATE_FILE

    # Invariant: no protected package can ever appear in DEBLOAT_CANDIDATE_PACKAGES
    assert not (set(DEBLOAT_CANDIDATE_PACKAGES) & set(PROTECTED_PACKAGES))

    bundle_dir, pub_hex = _make_test_bundle(tmp_path, monkeypatch)
    dev = MockAdbDevice(verified_boot_state="orange", flash_locked="0", maxdata=256 * 1024, app_ready=True)
    dev.installed_pkgs.update({
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.bluetooth",
        "com.android.email",
        "com.android.calendar",
        "com.android.deskclock",
        "com.mediatek.mtklogger",
    })
    key_path = tmp_path / "adbkey"
    bak_dir = tmp_path / "bak-debloat"
    try:
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--bundle-dir", str(bundle_dir),
            "--backup-dir", str(bak_dir), "--pubkey-hex", pub_hex,
            "--debloat", "--apply",
        ]) == 0
        res = json.loads(capsys.readouterr().out)
        assert res["ok"] is True
        db = res["debloat"]
        assert set(db["disabled_now"]) == {
            "com.android.email",
            "com.android.calendar",
            "com.android.deskclock",
            "com.mediatek.mtklogger",
        }
        assert db["mem_after"]["available_mb"] > db["mem_before"]["available_mb"]
        assert DEBLOAT_STATE_FILE in dev.files
        # Core packages remain enabled
        for core in ("android", "com.android.systemui", "com.android.settings", "com.android.bluetooth"):
            assert core not in dev.disabled_pkgs

        # Rollback MUST re-enable all debloated packages and remove state file!
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--backup-dir", str(bak_dir),
            "--rollback",
        ]) == 0
        rb = json.loads(capsys.readouterr().out)
        assert rb["ok"] is True
        assert set(rb["rollback"]["restored_debloated_packages"]) == {
            "com.android.email",
            "com.android.calendar",
            "com.android.deskclock",
            "com.mediatek.mtklogger",
        }
        for pkg in ("com.android.email", "com.android.calendar", "com.android.deskclock", "com.mediatek.mtklogger"):
            assert pkg not in dev.disabled_pkgs
        assert DEBLOAT_STATE_FILE not in dev.files
    finally:
        dev.stop()


def test_installer_install_priv_app_via_adb_root_remount_and_rollback(tmp_path: Path, capsys, monkeypatch):
    """v0.6.6: --install-priv-app uses ADB root: + remount: (bypassing Android 7 toybox EBUSY),
    verifies SHA-1 readback of /system/priv-app/HearthOS/HearthOS.apk, and --rollback removes it."""
    bundle_dir, pub_hex = _make_test_bundle(tmp_path, monkeypatch)
    dev = MockAdbDevice(verified_boot_state="orange", flash_locked="0", maxdata=256 * 1024, app_ready=True)
    key_path = tmp_path / "adbkey"
    bak_dir = tmp_path / "bak-priv"
    try:
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--bundle-dir", str(bundle_dir),
            "--backup-dir", str(bak_dir), "--pubkey-hex", pub_hex,
            "--install-priv-app", "--apply",
        ]) == 0
        res = json.loads(capsys.readouterr().out)
        assert res["ok"] is True
        assert res["priv_app"]["installed"] is True
        assert dev.root_calls == 1
        assert dev.remount_calls == 1
        assert "/system/priv-app/HearthOS/HearthOS.apk" in dev.files

        # Simulate reboot back to ro + non-root adbd, then verify --rollback removes priv-app via root:+remount:
        dev.adbd_is_root = False
        dev.system_rw = False
        assert install_main([
            "--host", "127.0.0.1", "--port", str(dev.port),
            "--key", str(key_path), "--backup-dir", str(bak_dir),
            "--rollback",
        ]) == 0
        rb = json.loads(capsys.readouterr().out)
        assert rb["ok"] is True
        assert rb["rollback"]["priv_app_removed"] is True
        assert "/system/priv-app/HearthOS/HearthOS.apk" not in dev.files
        assert dev.root_calls == 2
        assert dev.remount_calls == 2
    finally:
        dev.stop()
