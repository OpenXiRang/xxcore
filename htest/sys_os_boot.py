#!/usr/bin/env python3
"""Supervisor OS-boot, CPL0/CPL3 SYSCALL/SYSRET, 4-entry TLB, #PF fault, timer IRQ, and mutation kill test for XxIsaPipeline."""
import os, re, subprocess, sys, tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RTL = ROOT / "rtl" / "XxIsaPipeline.sv"

TB = r'''
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>
#include "VXxIsaPipeline.h"
#include "verilated.h"

static constexpr uint64_t BASE  = 0x100000ULL;
static constexpr uint64_t VEC   = 0x100100ULL;
static constexpr uint64_t VA_RW = 0x200000ULL;
static constexpr uint64_t PA_RW = 0x208000ULL;
static constexpr uint64_t VA_RO = 0x210000ULL;
static constexpr uint64_t PA_RO = 0x218000ULL;
static constexpr uint64_t VA_UN = 0x220000ULL;

static void tick(VXxIsaPipeline& d) { d.clock=0; d.eval(); d.clock=1; d.eval(); }

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    std::vector<uint8_t> mem(512, 0x90);
    auto emit = [&](uint64_t& p, std::initializer_list<uint8_t> bs){ for(auto b:bs) mem[p++ - BASE] = b; };
    uint64_t p = BASE;
    emit(p, {0x48,0xC7,0xC0,0xAA,0x00,0x00,0x00}); // mov rax, 0xaa (7)
    emit(p, {0x48,0xC7,0xC3,0x00,0x00,0x20,0x00}); // mov rbx, VA_RW (7)
    emit(p, {0x48,0x89,0x03});                     // mov [rbx], rax (3) -> PA_RW
    emit(p, {0x0F,0x05});                          // syscall (2) -> cause=1
    uint64_t p_ro = p + 7;
    emit(p, {0x48,0xC7,0xC3,0x00,0x00,0x21,0x00}); // mov rbx, VA_RO (7)
    emit(p, {0x48,0x89,0x03});                     // mov [rbx], rax (3) -> RO #PF cause=3
    uint64_t p_un = p + 7;
    emit(p, {0x48,0xC7,0xC3,0x00,0x00,0x22,0x00}); // mov rbx, VA_UN (7)
    emit(p, {0x48,0x89,0x03});                     // mov [rbx], rax (3) -> unmapped #PF cause=2
    uint64_t p_irq = p;
    emit(p, {0x90});                               // nop (timer IRQ)
    emit(p, {0xF4});                               // hlt
    uint64_t pv = VEC;
    emit(pv, {0x48,0x0F,0x07});                    // sysretq

    VXxIsaPipeline dut;
    dut.clock=0; dut.reset=1; dut.io_resetVec=BASE; dut.io_runEn=0;
    dut.io_timerIrq=0; dut.io_trapVecIn=VEC; dut.io_mmuEn=1;
    dut.io_tlbWrValid=0; dut.io_tlbWrIdx=0; dut.io_tlbWrVpn=0; dut.io_tlbWrPpn=0; dut.io_tlbWrRo=0;
    for (int i=0;i<4;i++) tick(dut);
    dut.reset=0; dut.io_runEn = 0;
    auto wr_tlb = [&](int idx, uint64_t va, uint64_t pa, int ro){
        dut.io_tlbWrValid=1; dut.io_tlbWrIdx=idx; dut.io_tlbWrVpn=va>>12; dut.io_tlbWrPpn=pa>>12; dut.io_tlbWrRo=ro;
        tick(dut); dut.io_tlbWrValid=0;
    };
    wr_tlb(0, VA_RW, PA_RW, 0);
    wr_tlb(1, VA_RO, PA_RO, 1);
    dut.io_runEn = 1;

    auto set120 = [&](uint64_t addr){
        uint64_t off = addr - BASE; uint32_t w[4]={0,0,0,0};
        for(int i=0;i<15;i++){ uint8_t b=(off+i<mem.size())?mem[off+i]:0xF4; w[i/4]|=uint32_t(b)<<((i%4)*8); }
        dut.io_imemBytes[0]=w[0]; dut.io_imemBytes[1]=w[1]; dut.io_imemBytes[2]=w[2]; dut.io_imemBytes[3]=w[3];
    };

    bool saw_rw_pa=false, saw_sc=false, saw_ro=false, saw_un=false, saw_irq=false, ro_blk=true, un_blk=true;
    int irq_done=0;
    for (int c=0;c<60;c++) {
        dut.clock=0; dut.eval();
        uint64_t rip = dut.io_imemAddr;
        set120(rip);
        dut.io_timerIrq = (rip == p_irq && !irq_done) ? 1 : 0;
        dut.eval();
        if (dut.io_dmemValid && dut.io_dmemWrite && dut.io_dmemAddr == PA_RW && dut.io_dmemWdata == 0xAA) saw_rw_pa=true;
        if (rip == p_ro && !saw_ro && dut.io_dmemWrite) ro_blk=false;
        if (rip == p_un && !saw_un && dut.io_dmemWrite) un_blk=false;
        if (dut.io_trapValid) {
            if (dut.io_trapCause==1) { saw_sc=true; if (dut.io_privLevel!=3) return 11; }
            if (dut.io_trapCause==3) { saw_ro=true; dut.io_tlbWrValid=1; dut.io_tlbWrIdx=1; dut.io_tlbWrVpn=VA_RO>>12; dut.io_tlbWrPpn=PA_RO>>12; dut.io_tlbWrRo=0; }
            if (dut.io_trapCause==2) { saw_un=true; dut.io_tlbWrValid=1; dut.io_tlbWrIdx=2; dut.io_tlbWrVpn=VA_UN>>12; dut.io_tlbWrPpn=PA_RO>>12; dut.io_tlbWrRo=0; }
            if (dut.io_trapCause==7) { saw_irq=true; irq_done=1; }
        } else dut.io_tlbWrValid=0;
        dut.clock=1; dut.eval(); dut.io_tlbWrValid=0;
        if (dut.io_halted) break;
    }
    if (!saw_rw_pa) { std::puts("FAIL_TLB_RW"); return 1; }
    if (!saw_sc)    { std::puts("FAIL_SYSCALL"); return 2; }
    if (!saw_ro || !ro_blk) { std::puts("FAIL_RO_PF"); return 3; }
    if (!saw_un || !un_blk) { std::puts("FAIL_UN_PF"); return 4; }
    if (!saw_irq)   { std::puts("FAIL_IRQ"); return 5; }
    std::puts("XXCORE_SYS_OS_BOOT_PASS");
    return 0;
}
'''

def run_tb(rtl: Path, td: Path) -> subprocess.CompletedProcess:
    env = os.environ.copy()
    env["PATH"] = f"{Path.home() / 'tools/oss-cad-suite/bin'}:{env['PATH']}" if (Path.home() / "tools/oss-cad-suite/bin").is_dir() else env['PATH']
    subprocess.run(["verilator", "--cc", "--exe", "--build", "-j", "4", "-Wno-fatal",
                    "--Mdir", str(td / "obj"), str(rtl), str(td / "tb.cpp"), "-o", "sim"],
                   env=env, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return subprocess.run([str(td / "obj/sim")], text=True, capture_output=True)

def main() -> int:
    with tempfile.TemporaryDirectory() as td:
        t = Path(td); (t / "tb.cpp").write_text(TB)
        r = run_tb(RTL, t)
        print(r.stdout.strip())
        assert r.returncode == 0 and "XXCORE_SYS_OS_BOOT_PASS" in r.stdout, r.stdout + r.stderr
        src = RTL.read_text(encoding="utf-8")
        mut_src, n = re.subn(r"assign io_dmemWrite = dWr &[^;]+;", "assign io_dmemWrite = dWr;", src, count=1)
        assert n == 1
        t2 = t / "mut"; t2.mkdir(); (t2 / "tb.cpp").write_text(TB); (t2 / "XxIsaPipeline.sv").write_text(mut_src)
        rm = run_tb(t2 / "XxIsaPipeline.sv", t2)
        assert rm.returncode != 0 and "FAIL_RO_PF" in rm.stdout, f"Mutation survived: {rm.returncode} {rm.stdout}"
        print("XXCORE_SYS_MUTATION_KILLED (FAIL_RO_PF)")
    return 0

if __name__ == "__main__":
    sys.exit(main())
