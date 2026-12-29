#include <cassert>
#include <cstdint>
#include <cstdio>
#include "VXxElevateWrap.h"
#include "verilated.h"

static void tick(VXxElevateWrap &dut) {
  dut.clock = 0;
  dut.eval();
  dut.clock = 1;
  dut.eval();
}

static void clear_inputs(VXxElevateWrap &dut) {
  dut.io_dispValid_0 = 0; dut.io_dispValid_1 = 0;
  dut.io_dispValid_2 = 0; dut.io_dispValid_3 = 0;
  dut.io_dispIsBr_0  = 0; dut.io_dispIsBr_1  = 0;
  dut.io_dispIsBr_2  = 0; dut.io_dispIsBr_3  = 0;
  dut.io_wbValid     = 0; dut.io_brMispred   = 0;
  dut.io_vecValid    = 0; dut.io_vecOp       = 0;
  dut.io_mmaStart    = 0;
  dut.io_virtEn      = 0; dut.io_hfence      = 0;
  dut.io_reqValid    = 0; dut.io_reqGpa      = 0;
  dut.io_s2WrValid   = 0; dut.io_s2WrGpa     = 0;
  dut.io_s2WrHpa     = 0; dut.io_s2WrPerm    = 0;
}

int main(int argc, char **argv) {
  Verilated::commandArgs(argc, argv);
  VXxElevateWrap dut;
  clear_inputs(dut);

  // Reset
  dut.reset = 1;
  for (int i = 0; i < 4; i++) tick(dut);
  dut.reset = 0;
  tick(dut);

  // 1. 4-wide OoO dispatch, checkpoint rollback, writeback drain
  if (dut.io_robCount != 0 || dut.io_robFull != 0) {
    std::fprintf(stderr, "FAIL reset robCount=%u full=%u\n", dut.io_robCount, dut.io_robFull);
    return 1;
  }
  dut.io_dispValid_0 = 1; dut.io_dispValid_1 = 1;
  dut.io_dispValid_2 = 1; dut.io_dispValid_3 = 1;
  dut.io_dispIsBr_0  = 1;
  tick(dut);
  dut.io_dispIsBr_0  = 0;
  unsigned cnt_after_br = dut.io_robCount;
  if (cnt_after_br != 4) {
    std::fprintf(stderr, "FAIL dispatch4 robCount=%u (expected 4)\n", cnt_after_br);
    return 2;
  }
  // Dispatch 4 speculative uops
  tick(dut);
  clear_inputs(dut);
  unsigned cnt_spec = dut.io_robCount;
  if (cnt_spec != 8) {
    std::fprintf(stderr, "FAIL dispatch8 robCount=%u (expected 8)\n", cnt_spec);
    return 3;
  }
  // Mispredict rollback to checkpoint
  dut.io_brMispred = 1;
  tick(dut);
  dut.io_brMispred = 0;
  unsigned cnt_rb = dut.io_robCount;
  if (cnt_rb >= cnt_spec) {
    std::fprintf(stderr, "FAIL rollback robCount=%u >= spec=%u\n", cnt_rb, cnt_spec);
    return 4;
  }
  // Writeback drain
  dut.io_wbValid = 1;
  for (int i = 0; i < 16 && dut.io_robCount != 0; i++) tick(dut);
  dut.io_wbValid = 0;
  std::printf("[OOO] reset=0 disp4=%u spec=%u rollback=%u drained=%u\n",
              cnt_after_br, cnt_spec, cnt_rb, dut.io_robCount);

  // 2. 256-bit SIMD + 4x4 Matrix MAC handshake
  dut.io_vecValid = 1;
  dut.io_vecOp = 1;
  bool vec_done = false;
  for (int i = 0; i < 8; i++) {
    tick(dut);
    if (dut.io_vecDone) vec_done = true;
    dut.io_vecValid = 0;
  }
  if (!vec_done) {
    std::fprintf(stderr, "FAIL vecDone never asserted\n");
    return 5;
  }
  dut.io_mmaStart = 1;
  bool mma_done = false;
  for (int i = 0; i < 16; i++) {
    tick(dut);
    if (dut.io_mmaDone) mma_done = true;
    dut.io_mmaStart = 0;
  }
  if (!mma_done) {
    std::fprintf(stderr, "FAIL mmaDone never asserted\n");
    return 6;
  }
  std::printf("[VEC+MMA] vecDone=1 mmaDone=1\n");

  // 3. 2-stage Hypervisor MMU: unmapped fault -> S2 map hit -> hfence flush fault
  dut.io_virtEn = 1;
  dut.io_reqValid = 1;
  dut.io_reqGpa = 0x10000000u;
  tick(dut);
  if (!dut.io_guestFault || dut.io_respHit) {
    std::fprintf(stderr, "FAIL unmapped fault=%u hit=%u\n", dut.io_guestFault, dut.io_respHit);
    return 7;
  }
  // Install S2 PTE
  dut.io_reqValid = 0;
  dut.io_s2WrValid = 1;
  dut.io_s2WrGpa = 0x10000000u;
  dut.io_s2WrHpa = 0x80000000u;
  dut.io_s2WrPerm = 1;
  tick(dut);
  dut.io_s2WrValid = 0;
  // Lookup again -> expect hit
  dut.io_reqValid = 1;
  dut.io_reqGpa = 0x10000000u;
  tick(dut);
  if (!dut.io_respHit || dut.io_guestFault) {
    std::fprintf(stderr, "FAIL mapped hit=%u fault=%u\n", dut.io_respHit, dut.io_guestFault);
    return 8;
  }
  // hfence flush -> expect fault again
  dut.io_reqValid = 0;
  dut.io_hfence = 1;
  tick(dut);
  dut.io_hfence = 0;
  dut.io_reqValid = 1;
  dut.io_reqGpa = 0x10000000u;
  tick(dut);
  if (!dut.io_guestFault || dut.io_respHit) {
    std::fprintf(stderr, "FAIL post-hfence fault=%u hit=%u\n", dut.io_guestFault, dut.io_respHit);
    return 9;
  }
  std::printf("[HYP] unmapped=fault mapped=hit hfence=fault\n");
  std::printf("XX_ELEVATE_VERILATOR_SIM_PASS\n");
  return 0;
}
