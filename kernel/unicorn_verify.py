"""ARMv7 Unicorn Engine verification harness for wlanReleasePendingCmdById().

Loads the REAL wlanReleasePendingCmdById() machine code directly from wd-vmlinux.bin
(VA 0xc06aa484..0xc06aa640) into an ARMv7 CPU emulator, stubs the three kernel/driver
helper calls (spin_lock, spin_unlock, cmdBufFreeCmdInfo, kalOidComplete), builds
synthetic rPendingCmdQueue linked lists, and proves:

  1. On STOCK wd-vmlinux.bin:
     - Empty queue -> terminates normally.
     - Single matching item (ucCID == 0x5f) -> releases item, queue becomes empty.
     - Non-matching item ahead of 0x5f (or any non-matching item) -> DETERMINISTICALLY
       reproduces the 13-instruction infinite loop at 0xc06aa528..0xc06aa558, hitting
       PC=0xc06aa530 and corrupting u4NumElem / self-linking r4->next = r4!
  2. On PATCHED vmlinux:
     - ALL scenarios (empty, 1 matching, non-matching before matching, multiple non-matching,
       mixed interleaved [non, match, non, match, non], all matching, callback vs OID path)
       terminate in <500 instructions with:
         * Balanced spin_lock == spin_unlock (1 acquire, 1 release, identical saved IRQ flags)
         * Exact surviving queue order, prHead, prTail, u4NumElem, and tail->next == NULL
         * Exact released/freed node list & callbacks invoked ONLY for matching ucCID
         * Callee-saved registers (r4..r11, sp) fully preserved across call!
"""

from __future__ import annotations

import struct
from dataclasses import dataclass, field
from typing import List, Optional, Tuple

from unicorn import UC_ARCH_ARM, UC_HOOK_CODE, UC_MODE_ARM, Uc, UcError
from unicorn.arm_const import (
    UC_ARM_REG_LR,
    UC_ARM_REG_PC,
    UC_ARM_REG_R0,
    UC_ARM_REG_R1,
    UC_ARM_REG_R2,
    UC_ARM_REG_R3,
    UC_ARM_REG_R4,
    UC_ARM_REG_R5,
    UC_ARM_REG_R6,
    UC_ARM_REG_R7,
    UC_ARM_REG_R8,
    UC_ARM_REG_R9,
    UC_ARM_REG_R10,
    UC_ARM_REG_R11,
    UC_ARM_REG_SP,
)

from kernel.patches import VMLINUX_VA_BASE

FN_WLAN_RELEASE_PENDING_CMD_BY_ID = 0xC06AA484
FN_KAL_ACQUIRE_SPIN_LOCK = 0xC06EE820
FN_KAL_RELEASE_SPIN_LOCK = 0xC06EE914
FN_CMD_BUF_FREE_CMD_INFO = 0xC06DCE28
FN_KAL_OID_COMPLETE = 0xC06F00DC
SENTINEL_RETURN_LR = 0xD000F000
STUB_CALLBACK_ADDR = 0xD000E000

ADAPTER_ADDR = 0xD1000000
GLUE_INFO_ADDR = 0xD1020000
QUEUE_OFFSET = 0x1029C
GLUE_OFFSET = 0x102A8
NODES_BASE = 0xD2000000
NODE_STRIDE = 0x80
STACK_TOP = 0xD3008000
GLOBAL_FLAGS_PAGE = 0xC1449000  # read at 0xc06aa4a0 ([0xc14495e8 + 0x1d])


@dataclass
class CmdNodeSpec:
    cid: int
    has_callback: bool = True
    is_set_oid: bool = False
    seq_num: int = 0


@dataclass
class EmulationResult:
    terminated: bool
    hit_infinite_loop: bool
    instruction_count: int
    final_pc: int
    spin_lock_calls: int
    spin_unlock_calls: int
    lock_flags_matched: bool
    callback_nodes: List[int]
    oid_complete_nodes: List[int]
    freed_nodes: List[int]
    remaining_cids: List[int]
    queue_head: int
    queue_tail: int
    queue_num_elem: int
    tail_next_is_null: bool
    callee_regs_preserved: bool
    loop_pc_0xc06aa530_hits: int


def run_wlan_release_emulation(
    vmlinux: bytes,
    nodes: List[CmdNodeSpec],
    target_cid: int = 0x5F,
    max_instructions: int = 5000,
) -> EmulationResult:
    mu = Uc(UC_ARCH_ARM, UC_MODE_ARM)

    # Map kernel code window covering wlanReleasePendingCmdById + stubs
    code_start = 0xC06AA000
    code_size = 0x48000  # 0xc06aa000 .. 0xc06f2000 covers helper call targets
    mu.mem_map(code_start, code_size)
    # Load the actual function bytes from vmlinux
    fn_off = FN_WLAN_RELEASE_PENDING_CMD_BY_ID - VMLINUX_VA_BASE
    fn_bytes = vmlinux[fn_off : fn_off + 0x200]
    mu.mem_write(FN_WLAN_RELEASE_PENDING_CMD_BY_ID, fn_bytes)

    # Write BX LR (`1e ff 2f e1`) at each helper stub address
    bx_lr = bytes.fromhex("1eff2fe1")
    for addr in (
        FN_KAL_ACQUIRE_SPIN_LOCK,
        FN_KAL_RELEASE_SPIN_LOCK,
        FN_CMD_BUF_FREE_CMD_INFO,
        FN_KAL_OID_COMPLETE,
    ):
        mu.mem_write(addr, bx_lr)

    # Map global debug flag page (0xc1449000) zeroed so dbg branch skips printk
    mu.mem_map(GLOBAL_FLAGS_PAGE, 0x2000)
    # Map sentinel return & callback stub page
    mu.mem_map(0xD0000000, 0x10000)
    mu.mem_write(STUB_CALLBACK_ADDR, bx_lr)

    # Map adapter (needs >= 0x11000 bytes for offsets 0x1029c and 0x102a8) + glue + nodes + stack
    mu.mem_map(ADAPTER_ADDR, 0x30000)
    mu.mem_map(NODES_BASE, 0x10000)
    mu.mem_map(0xD3000000, 0x10000)

    # Store prGlueInfo pointer
    mu.mem_write(ADAPTER_ADDR + GLUE_OFFSET, struct.pack("<I", GLUE_INFO_ADDR))

    # Build singly linked list of CMD_INFO_T nodes
    node_addrs: List[int] = []
    for idx, spec in enumerate(nodes):
        addr = NODES_BASE + idx * NODE_STRIDE
        node_addrs.append(addr)

    for idx, (addr, spec) in enumerate(zip(node_addrs, nodes)):
        next_addr = node_addrs[idx + 1] if idx + 1 < len(node_addrs) else 0
        node_buf = bytearray(NODE_STRIDE)
        struct.pack_into("<I", node_buf, 0x00, next_addr)  # rQueEntry.prNext
        struct.pack_into("<I", node_buf, 0x24, STUB_CALLBACK_ADDR if spec.has_callback else 0)
        node_buf[0x28] = 1 if spec.is_set_oid else 0
        node_buf[0x29] = spec.cid & 0xFF
        node_buf[0x2A] = spec.seq_num & 0xFF
        mu.mem_write(addr, bytes(node_buf))

    q_addr = ADAPTER_ADDR + QUEUE_OFFSET
    head = node_addrs[0] if node_addrs else 0
    tail = node_addrs[-1] if node_addrs else 0
    mu.mem_write(q_addr, struct.pack("<III", head, tail, len(node_addrs)))

    # Set registers with known sentinel callee-saved values to prove ABI preservation
    saved_init = {
        UC_ARM_REG_R4: 0x11111114,
        UC_ARM_REG_R5: 0x22222225,
        UC_ARM_REG_R6: 0x33333336,
        UC_ARM_REG_R7: 0x44444447,
        UC_ARM_REG_R8: 0x55555558,
        UC_ARM_REG_R9: 0x66666669,
        UC_ARM_REG_R10: 0x7777777A,
        UC_ARM_REG_R11: 0x8888888B,
        UC_ARM_REG_SP: STACK_TOP,
    }
    for reg, val in saved_init.items():
        mu.reg_write(reg, val)
    mu.reg_write(UC_ARM_REG_R0, ADAPTER_ADDR)
    mu.reg_write(UC_ARM_REG_R1, target_cid)
    mu.reg_write(UC_ARM_REG_LR, SENTINEL_RETURN_LR)

    # Instrumentation state
    inst_count = 0
    spin_lock_calls = 0
    spin_unlock_calls = 0
    saved_irq_flag_val = 0x200E0093
    unlock_flag_seen: Optional[int] = None
    callback_nodes: List[int] = []
    oid_complete_nodes: List[int] = []
    freed_nodes: List[int] = []
    pc_530_hits = 0
    hit_loop = False

    def hook_code(uc: Uc, address: int, size: int, user_data):
        nonlocal inst_count, spin_lock_calls, spin_unlock_calls, unlock_flag_seen, pc_530_hits, hit_loop
        inst_count += 1
        if address == 0xC06AA530:
            pc_530_hits += 1
        if inst_count >= max_instructions:
            # Classify as the known infinite loop ONLY if repeated PC hits occurred inside the bug loop!
            hit_loop = pc_530_hits >= 50 and spin_lock_calls == 1 and spin_unlock_calls == 0
            uc.emu_stop()
            return

        if address == FN_KAL_ACQUIRE_SPIN_LOCK:
            spin_lock_calls += 1
            flags_ptr = uc.reg_read(UC_ARM_REG_R2)
            uc.mem_write(flags_ptr, struct.pack("<I", saved_irq_flag_val))
        elif address == FN_KAL_RELEASE_SPIN_LOCK:
            spin_unlock_calls += 1
            unlock_flag_seen = uc.reg_read(UC_ARM_REG_R2)
        elif address == STUB_CALLBACK_ADDR:
            callback_nodes.append(uc.reg_read(UC_ARM_REG_R1))
        elif address == FN_CMD_BUF_FREE_CMD_INFO:
            freed_nodes.append(uc.reg_read(UC_ARM_REG_R1))
        elif address == FN_KAL_OID_COMPLETE:
            # R1 holds ucSeqNum (uint8_t command sequence byte)
            oid_complete_nodes.append(uc.reg_read(UC_ARM_REG_R1) & 0xFF)

    mu.hook_add(UC_HOOK_CODE, hook_code)

    terminated = False
    try:
        mu.emu_start(FN_WLAN_RELEASE_PENDING_CMD_BY_ID, SENTINEL_RETURN_LR)
        if not hit_loop and mu.reg_read(UC_ARM_REG_PC) == SENTINEL_RETURN_LR:
            terminated = True
    except UcError:
        terminated = False

    final_pc = mu.reg_read(UC_ARM_REG_PC)
    q_head, q_tail, q_num = struct.unpack("<III", mu.mem_read(q_addr, 12))

    # Walk surviving queue safely (with cycle detection and explicit tail reachability!)
    remaining_cids: List[int] = []
    seen = set()
    cur = q_head
    tail_next_ok = (q_head == 0 and q_tail == 0)
    while cur != 0 and cur not in seen and len(remaining_cids) < 64:
        seen.add(cur)
        cid = mu.mem_read(cur + 0x29, 1)[0]
        remaining_cids.append(cid)
        nxt = struct.unpack("<I", mu.mem_read(cur, 4))[0]
        if cur == q_tail:
            tail_next_ok = (nxt == 0)
        cur = nxt
    if cur != 0:
        tail_next_ok = False

    callee_ok = all(mu.reg_read(reg) == val for reg, val in saved_init.items())

    return EmulationResult(
        terminated=terminated,
        hit_infinite_loop=hit_loop,
        instruction_count=inst_count,
        final_pc=final_pc,
        spin_lock_calls=spin_lock_calls,
        spin_unlock_calls=spin_unlock_calls,
        lock_flags_matched=(unlock_flag_seen == saved_irq_flag_val) if spin_unlock_calls else False,
        callback_nodes=callback_nodes,
        oid_complete_nodes=oid_complete_nodes,
        freed_nodes=freed_nodes,
        remaining_cids=remaining_cids,
        queue_head=q_head,
        queue_tail=q_tail,
        queue_num_elem=q_num,
        tail_next_is_null=tail_next_ok,
        callee_regs_preserved=callee_ok,
        loop_pc_0xc06aa530_hits=pc_530_hits,
    )
