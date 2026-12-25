package xxcore.pipe

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}

/// Variable-length x86-64 pipeline with CPL0/3, SYSCALL/SYSRET, 4-entry page TLB, #PF fault, and timer IRQ.
class XxIsaPipeline extends Module {
  val io = IO(new Bundle {
    val resetVec    = Input(UInt(64.W))
    val runEn       = Input(Bool())
    val imemAddr    = Output(UInt(64.W))
    val imemBytes   = Input(UInt(120.W)) // 15-byte fetch window at RIP
    val halted      = Output(Bool())
    val commitValid = Output(Bool())
    val commitRip   = Output(UInt(64.W))
    val commitReg   = Output(UInt(4.W))
    val commitWdata = Output(UInt(64.W))
    val zfFlag      = Output(Bool())
    val dmemValid   = Output(Bool())
    val dmemWrite   = Output(Bool())
    val dmemAddr    = Output(UInt(64.W))
    val dmemWdata   = Output(UInt(64.W))
    val timerIrq    = Input(Bool())
    val trapVecIn   = Input(UInt(64.W))
    val mmuEn       = Input(Bool())
    val tlbWrValid  = Input(Bool())
    val tlbWrIdx    = Input(UInt(2.W))
    val tlbWrVpn    = Input(UInt(52.W))
    val tlbWrPpn    = Input(UInt(52.W))
    val tlbWrRo     = Input(Bool())
    val privLevel   = Output(UInt(2.W))
    val trapValid   = Output(Bool())
    val trapCause   = Output(UInt(8.W))
    val epcOut      = Output(UInt(64.W))
  })
  val rip = RegInit(0x100000L.U(64.W))
  val booted = RegInit(false.B)
  val halted = RegInit(false.B)
  val gpr = RegInit(VecInit(Seq.fill(16)(0.U(64.W))))
  val zf = RegInit(false.B)
  val cpl = RegInit(3.U(2.W))        // 0=ring0, 3=ring3
  val savedRip = RegInit(0.U(64.W))  // RCX
  val savedCpl = RegInit(3.U(2.W))
  val causeR = RegInit(0.U(8.W))
  val inHandler = RegInit(false.B)

  val tlbV = RegInit(VecInit(Seq.fill(4)(false.B)))
  val tlbVpn = RegInit(VecInit(Seq.fill(4)(0.U(52.W))))
  val tlbPpn = RegInit(VecInit(Seq.fill(4)(0.U(52.W))))
  val tlbRo = RegInit(VecInit(Seq.fill(4)(false.B)))
  when(io.tlbWrValid) {
    tlbV(io.tlbWrIdx) := true.B
    tlbVpn(io.tlbWrIdx) := io.tlbWrVpn
    tlbPpn(io.tlbWrIdx) := io.tlbWrPpn
    tlbRo(io.tlbWrIdx) := io.tlbWrRo
  }

  def b(i: Int): UInt = io.imemBytes(i * 8 + 7, i * 8)
  val b0 = b(0); val b1 = b(1); val b2 = b(2); val b3 = b(3)
  val isEndbr = b0 === 0xF3.U && b1 === 0x0F.U && b2 === 0x1E.U && b3 === 0xFA.U
  val isSyscall = b0 === 0x0F.U && b1 === 0x05.U
  val hasRexW = b0(7, 4) === 4.U && b0(3) === 1.U
  val isSysret = hasRexW && b1 === 0x0F.U && b2 === 0x07.U
  val rexR = b0(2); val rexB = b0(0)
  val op = Mux(hasRexW, b1, b0)
  val modrm = Mux(hasRexW, b2, b1)
  val regF = Cat(rexR, modrm(5, 3))
  val rmF  = Cat(rexB, modrm(2, 0))

  val active = io.runEn && booted && !halted
  when(!booted && io.runEn) { rip := io.resetVec; booted := true.B }

  val ilen = WireDefault(1.U(4.W))
  val wbEn = WireDefault(false.B); val wbReg = WireDefault(0.U(4.W)); val wbD = WireDefault(0.U(64.W))
  val updZf = WireDefault(false.B)
  val dVal = WireDefault(false.B); val dWr = WireDefault(false.B)
  val dAddr = WireDefault(0.U(64.W)); val dWdat = WireDefault(0.U(64.W))
  val doHalt = WireDefault(false.B)

  when(op === 0xF4.U) { doHalt := true.B; ilen := 1.U }                                             // HLT
  .elsewhen(isEndbr) { ilen := 4.U }                                                                // ENDBR64
  .elsewhen(isSyscall) { ilen := 2.U }                                                              // SYSCALL
  .elsewhen(isSysret) { ilen := 3.U }                                                               // SYSRETQ
  .elsewhen(op === 0x90.U) { ilen := 1.U }                                                          // NOP
  .elsewhen(hasRexW && op === 0x89.U && modrm(7, 6) === 0.U) {                                      // MOV [rm], r64 (e.g. 48 89 03: mov [rbx], rax)
    dVal := active; dWr := true.B; dAddr := gpr(rmF); dWdat := gpr(regF); ilen := 3.U
  }.elsewhen(hasRexW && op(7, 3) === "b10111".U) {                                                  // MOV r64, imm64
    wbEn := true.B; wbReg := Cat(rexB, op(2, 0)); wbD := Cat(b(9), b(8), b(7), b(6), b(5), b(4), b(3), b(2))
    ilen := 10.U
  }.elsewhen(hasRexW && op === 0xC7.U) {                                                            // MOV r64, sign-ext imm32
    wbEn := true.B; wbReg := rmF; wbD := Cat(Mux(b(6)(7), Fill(32, 1.U(1.W)), 0.U(32.W)), b(6), b(5), b(4), b(3))
    ilen := 7.U
  }.elsewhen(hasRexW && op === 0x01.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) + gpr(regF); updZf := true.B; ilen := 3.U } // ADD
  .elsewhen(hasRexW && op === 0x29.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) - gpr(regF); updZf := true.B; ilen := 3.U }  // SUB
  .elsewhen(hasRexW && op === 0x21.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) & gpr(regF); updZf := true.B; ilen := 3.U }  // AND
  .elsewhen(hasRexW && op === 0x09.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) | gpr(regF); updZf := true.B; ilen := 3.U }  // OR
  .elsewhen(hasRexW && op === 0x31.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) ^ gpr(regF); updZf := true.B; ilen := 3.U }  // XOR

  val hits = (0 until 4).map(i => tlbV(i) && tlbVpn(i) === dAddr(63, 12))
  val tlbHit = hits.reduce(_ || _)
  val tlbPpnHit = Mux1H(hits, tlbPpn)
  val tlbRoHit = Mux1H(hits, tlbRo)
  val physAddr = Mux(io.mmuEn, Cat(tlbPpnHit, dAddr(11, 0)), dAddr)
  val pfUnmapped = io.mmuEn && dVal && !tlbHit
  val pfRo = io.mmuEn && dVal && tlbHit && dWr && tlbRoHit
  val takeIrq = active && !doHalt && !isSysret && io.timerIrq && !inHandler && (io.trapVecIn =/= 0.U)
  val takeTrap = active && !doHalt && (takeIrq || isSyscall || pfUnmapped || pfRo) && (io.trapVecIn =/= 0.U)
  val causeW = Mux(takeIrq, 7.U(8.W), Mux(pfUnmapped, 2.U(8.W), Mux(pfRo, 3.U(8.W), 1.U(8.W))))

  when(active) {
    when(doHalt) { halted := true.B }
    .elsewhen(takeTrap) {
      savedRip := Mux(isSyscall, rip + 2.U, rip)
      gpr(1) := Mux(isSyscall, rip + 2.U, rip) // RCX mirror
      causeR := causeW
      savedCpl := cpl
      cpl := 0.U
      inHandler := true.B
      rip := io.trapVecIn
    }.elsewhen(isSysret) {
      cpl := savedCpl
      inHandler := false.B
      rip := savedRip
    }.otherwise {
      rip := rip + ilen
      when(wbEn) { gpr(wbReg) := wbD }
      when(updZf) { zf := wbD === 0.U }
    }
  }
  io.imemAddr := rip
  io.dmemValid := dVal && !pfUnmapped && !pfRo
  io.dmemWrite := dWr && !pfUnmapped && !pfRo
  io.dmemAddr := physAddr
  io.dmemWdata := dWdat
  io.halted := halted
  io.commitValid := active && !doHalt && !takeTrap
  io.commitRip := rip
  io.commitReg := wbReg
  io.commitWdata := wbD
  io.zfFlag := zf
  io.privLevel := cpl
  io.trapValid := takeTrap
  io.trapCause := Mux(takeTrap, causeW, causeR)
  io.epcOut := savedRip
}

object GenXxIsaPipeline extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val sv = ChiselStage.emitSystemVerilog(
    new XxIsaPipeline,
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info", "--lowering-options=disallowLocalVariables,disallowPackedArrays", "-disable-layers=Verification")
  )
  val clean = "/* verilator lint_off DECLFILENAME */\n/* verilator lint_off UNUSEDSIGNAL */\n" +
    sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") +
    "\n/* verilator lint_on UNUSEDSIGNAL */\n/* verilator lint_on DECLFILENAME */\n"
  Files.writeString(Paths.get(outDir, "XxIsaPipeline.sv"), clean)
}
