"""Phase 1 Unicorn ARMv7 tests: reproduce stock infinite loop and prove patched fix."""

from pathlib import Path
import pytest

from kernel.patches import (
    PATCH_SILENCE_SO6212D_SPAM,
    PATCH_WLAN_TSM_LOOP_FIX,
    apply_patches,
    verify_patches_applied,
)
from kernel.unicorn_verify import NODES_BASE, NODE_STRIDE, CmdNodeSpec, run_wlan_release_emulation

VMLINUX_PATH = Path(__file__).resolve().parent.parent / "captures" / "artifacts" / "wd-vmlinux.bin"


@pytest.fixture(scope="module")
def stock_vmlinux() -> bytes:
    if not VMLINUX_PATH.exists():
        pytest.skip("captures/artifacts/wd-vmlinux.bin not present (gitignored proprietary dump)")
    return VMLINUX_PATH.read_bytes()


@pytest.fixture(scope="module")
def patched_vmlinux(stock_vmlinux: bytes) -> bytes:
    patched = apply_patches(stock_vmlinux, [PATCH_WLAN_TSM_LOOP_FIX, PATCH_SILENCE_SO6212D_SPAM])
    assert verify_patches_applied(patched, [PATCH_WLAN_TSM_LOOP_FIX, PATCH_SILENCE_SO6212D_SPAM])
    return patched


def test_stock_reproduces_infinite_loop_on_non_matching_before_tsm(stock_vmlinux: bytes):
    res = run_wlan_release_emulation(
        stock_vmlinux,
        [CmdNodeSpec(cid=0x41), CmdNodeSpec(cid=0x5F)],
        target_cid=0x5F,
        max_instructions=2500,
    )
    assert res.hit_infinite_loop is True
    assert res.terminated is False
    assert res.loop_pc_0xc06aa530_hits > 100
    assert res.queue_num_elem > 100
    assert res.spin_lock_calls == 1
    assert res.spin_unlock_calls == 0


def test_stock_reproduces_infinite_loop_on_single_non_matching(stock_vmlinux: bytes):
    res = run_wlan_release_emulation(
        stock_vmlinux,
        [CmdNodeSpec(cid=0x12)],
        target_cid=0x5F,
        max_instructions=2000,
    )
    assert res.hit_infinite_loop is True
    assert res.spin_unlock_calls == 0


@pytest.mark.parametrize(
    "label,specs,expected_remaining,expected_cb,expected_oid",
    [
        ("empty", [], [], 0, 0),
        ("single_match_cb", [CmdNodeSpec(cid=0x5F, has_callback=True)], [], 1, 0),
        ("single_match_oid", [CmdNodeSpec(cid=0x5F, has_callback=False, is_set_oid=True, seq_num=7)], [], 0, 1),
        ("non_match_then_match", [CmdNodeSpec(cid=0x41), CmdNodeSpec(cid=0x5F)], [0x41], 1, 0),
        ("match_then_non_match", [CmdNodeSpec(cid=0x5F), CmdNodeSpec(cid=0x42)], [0x42], 1, 0),
        ("multiple_non_matching", [CmdNodeSpec(cid=0x11), CmdNodeSpec(cid=0x22), CmdNodeSpec(cid=0x33)], [0x11, 0x22, 0x33], 0, 0),
        (
            "interleaved_mixed",
            [
                CmdNodeSpec(cid=0x10),
                CmdNodeSpec(cid=0x5F, has_callback=True),
                CmdNodeSpec(cid=0x20),
                CmdNodeSpec(cid=0x5F, has_callback=False, is_set_oid=True),
                CmdNodeSpec(cid=0x30),
            ],
            [0x10, 0x20, 0x30],
            1,
            1,
        ),
        ("all_matching", [CmdNodeSpec(cid=0x5F), CmdNodeSpec(cid=0x5F), CmdNodeSpec(cid=0x5F)], [], 3, 0),
    ],
)
def test_patched_terminates_and_preserves_queue_and_abi(
    patched_vmlinux: bytes, label, specs, expected_remaining, expected_cb, expected_oid
):
    res = run_wlan_release_emulation(patched_vmlinux, specs, target_cid=0x5F, max_instructions=2000)
    assert res.terminated is True, f"{label} failed to terminate"
    assert res.hit_infinite_loop is False
    assert res.instruction_count < 400
    assert res.spin_lock_calls == 1
    assert res.spin_unlock_calls == 1
    assert res.lock_flags_matched is True
    assert res.remaining_cids == expected_remaining
    assert res.queue_num_elem == len(expected_remaining)
    assert res.tail_next_is_null is True
    expected_cb_addrs = [NODES_BASE + i * NODE_STRIDE for i, s in enumerate(specs) if s.cid == 0x5F and s.has_callback]
    expected_freed_addrs = [NODES_BASE + i * NODE_STRIDE for i, s in enumerate(specs) if s.cid == 0x5F]
    assert res.callback_nodes == expected_cb_addrs
    assert len(res.oid_complete_nodes) == expected_oid
    assert res.freed_nodes == expected_freed_addrs
    assert res.callee_regs_preserved is True
