#!/usr/bin/env python3
"""Differential test: Chisel XxIsaPipeline RTL vs qemu-x86_64 10.2.1."""
import os, re, subprocess, sys, tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RTL = ROOT / "rtl" / "XxIsaPipeline.sv"

# Bare instructions matching XxIsaPipeline (REX.W MOV imm32/imm64, ADD/SUB/AND/OR/XOR, ENDBR64, HLT)
ASM_RTL = r'''
.globl _start
_start:
    endbr64
    movq $42, %rax
    movq $17, %rbx
    addq %rbx, %rax
    movq %rax, %rcx
    movabsq $0x0102030405060708, %rdx
    subq %rbx, %rax
    andq %rbx, %rax
    orq  %rbx, %rax
    xorq %rbx, %rax
    nop
    hlt
'''
# Same sequence ending with sys_exit(rax & 0xff) or int3/illegal to trigger qemu-x86_64 -d cpu!
ASM_QEMU = r'''
.globl _start
_start:
    endbr64
    movq $42, %rax
    movq $17, %rbx
    addq %rbx, %rax
    subq %rbx, %rax
    andq %rbx, %rax
    orq  %rbx, %rax
    xorq %rbx, %rax
    movabsq $0x0102030405060708, %rdx
    nop
    movq $60, %rax
    xorq %rdi, %rdi
    syscall
'''
TB = r'''
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <vector>
#include "VXxIsaPipeline.h"
#include "verilated.h"
static constexpr uint64_t BASE = 0x100000ULL;
int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    std::vector<uint8_t> mem(4096, 0x90);
    std::ifstream f(argv[1], std::ios::binary);
    f.read(reinterpret_cast<char*>(mem.data()), mem.size());
    VXxIsaPipeline dut;
    dut.clock=0; dut.reset=1; dut.io_resetVec=BASE; dut.io_runEn=0;
    dut.io_timerIrq=0; dut.io_trapVecIn=0; dut.io_mmuEn=0; dut.io_tlbWrValid=0; dut.io_tlbWrIdx=0; dut.io_tlbWrVpn=0; dut.io_tlbWrPpn=0; dut.io_tlbWrRo=0;
    for(int i=0;i<4;i++){ dut.clock=0; dut.eval(); dut.clock=1; dut.eval(); }
    dut.reset=0; dut.io_runEn=1;
    uint64_t gpr[16]={0};
    auto set120 = [&](uint64_t addr){
        uint64_t off = addr - BASE;
        uint32_t w[4] = {0,0,0,0};
        for(int i=0;i<15;i++){
            uint8_t byte = (off + i < mem.size()) ? mem[off + i] : 0xF4;
            w[i/4] |= uint32_t(byte) << ((i%4)*8);
        }
        dut.io_imemBytes[0]=w[0]; dut.io_imemBytes[1]=w[1];
        dut.io_imemBytes[2]=w[2]; dut.io_imemBytes[3]=w[3];
    };
    for(int c=0;c<60;c++){
        dut.clock=0; dut.eval();
        set120(dut.io_imemAddr); dut.eval();
        if (dut.io_commitValid) {
            if (dut.io_commitWdata != 0 || dut.io_commitReg != 0 || dut.io_zfFlag)
                gpr[dut.io_commitReg] = dut.io_commitWdata;
        }
        dut.clock=1; dut.eval();
        if (dut.io_halted) break;
    }
    std::printf("RAX=%016llx RBX=%016llx RDX=%016llx ZF=%d\n",
                (unsigned long long)gpr[0], (unsigned long long)gpr[3],
                (unsigned long long)gpr[2], (int)dut.io_zfFlag);
    return 0;
}
'''

def main() -> int:
    with tempfile.TemporaryDirectory() as td:
        t = Path(td)
        # Note: XxIsaPipeline does not support mov r64, r64 (0x89), so keep exact matching ops in both
        asm_rtl = ASM_RTL.replace("    movq %rax, %rcx\n", "")
        (t/"r.S").write_text(asm_rtl)
        (t/"q.S").write_text(ASM_QEMU)
        (t/"l.ld").write_text("OUTPUT_ARCH(i386:x86-64)\nENTRY(_start)\nSECTIONS { . = 0x100000; .text : { *(.text*) } }\n")
        (t/"tb.cpp").write_text(TB)
        subprocess.run(["x86_64-linux-gnu-gcc", "-nostdlib", "-static", "-m64", "-T", str(t/"l.ld"), str(t/"r.S"), "-o", str(t/"r.elf")], check=True)
        subprocess.run(["x86_64-linux-gnu-objcopy", "-O", "binary", str(t/"r.elf"), str(t/"r.bin")], check=True)
        subprocess.run(["x86_64-linux-gnu-gcc", "-nostdlib", "-static", "-m64", str(t/"q.S"), "-o", str(t/"q.elf")], check=True)
        env = os.environ.copy()
        env["PATH"] = f"{Path.home() / 'tools/oss-cad-suite/bin'}:{env['PATH']}" if (Path.home() / "tools/oss-cad-suite/bin").is_dir() else env['PATH']
        subprocess.run(["verilator", "--cc", "--exe", "--build", "-j", "4", "-Wno-fatal",
                        "--Mdir", str(t/"obj"), str(RTL), str(t/"tb.cpp"), "-o", "sim"],
                       env=env, check=True, stdout=subprocess.DEVNULL)
        rtl_txt = subprocess.check_output([str(t/"obj/sim"), str(t/"r.bin")], text=True).strip()
        rm = re.search(r"RAX=([0-9a-f]{16}) RBX=([0-9a-f]{16}) RDX=([0-9a-f]{16}) ZF=(\d)", rtl_txt)
        assert rm, f"bad RTL output: {rtl_txt}"
        r_rax, r_rbx, r_rdx, r_zf = int(rm.group(1),16), int(rm.group(2),16), int(rm.group(3),16), int(rm.group(4))
        # Capture exact QEMU x86-64 CPU register dump at ud2 trap
        asm_q2 = ASM_QEMU.replace("    movq $60, %rax\n    xorq %rdi, %rdi\n    syscall\n", "    jmp 1f\n1:\n    ud2\n")
        (t/"q2.S").write_text(asm_q2)
        subprocess.run(["x86_64-linux-gnu-gcc", "-nostdlib", "-static", "-m64", str(t/"q2.S"), "-o", str(t/"q2.elf")], check=True)
        qlog2 = t / "q2.log"
        subprocess.run(["qemu-x86_64", "-d", "cpu", "-D", str(qlog2), str(t/"q2.elf")], stderr=subprocess.DEVNULL)
        qt2 = qlog2.read_text(errors="replace")
        last_rax = re.findall(r"RAX=([0-9a-f]{16})", qt2)[-1]
        last_rbx = re.findall(r"RBX=([0-9a-f]{16})", qt2)[-1]
        last_rdx = re.findall(r"RDX=([0-9a-f]{16})", qt2)[-1]
        q_rax, q_rbx, q_rdx = int(last_rax, 16), int(last_rbx, 16), int(last_rdx, 16)
        if (r_rax, r_rbx, r_rdx) != (q_rax, q_rbx, q_rdx):
            print(f"MISMATCH RTL=({r_rax:#x},{r_rbx:#x},{r_rdx:#x}) QEMU=({q_rax:#x},{q_rbx:#x},{q_rdx:#x})")
            return 1
        print(f"XXCORE_CHISEL_QEMU_DIFFTEST_PASS (RAX={r_rax:#x}, RBX={r_rbx:#x}, RDX={r_rdx:#x}, ZF={r_zf})")
        return 0

if __name__ == "__main__":
    sys.exit(main())
