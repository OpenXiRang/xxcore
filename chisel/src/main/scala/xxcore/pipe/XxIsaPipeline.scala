package xxcore.pipe

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}

/// Variable-length x86-64 instruction-executing pipeline with commit trace.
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
  })
  val rip = RegInit(0x100000L.U(64.W))
  val booted = RegInit(false.B)
  val halted = RegInit(false.B)
  val gpr = RegInit(VecInit(Seq.fill(16)(0.U(64.W))))
  val zf = RegInit(false.B)

  def b(i: Int): UInt = io.imemBytes(i * 8 + 7, i * 8)
  val b0 = b(0); val b1 = b(1); val b2 = b(2); val b3 = b(3)
  val isEndbr = b0 === 0xF3.U && b1 === 0x0F.U && b2 === 0x1E.U && b3 === 0xFA.U
  val hasRexW = b0(7, 4) === 4.U && b0(3) === 1.U
  val rexR = b0(2); val rexB = b0(0)
  val op = Mux(hasRexW, b1, b0)
  val modrm = Mux(hasRexW, b2, b1)
  val regF = Cat(rexR, modrm(5, 3))
  val rmF  = Cat(rexB, modrm(2, 0))
  val imm32 = Cat(b(5), b(4), b(3), b(2))
  val imm32s = Cat(Mux(imm32(31), Fill(32, 1.U(1.W)), 0.U(32.W)), imm32)

  val active = io.runEn && booted && !halted
  when(!booted && io.runEn) { rip := io.resetVec; booted := true.B }

  val ilen = WireDefault(1.U(4.W))
  val wbEn = WireDefault(false.B); val wbReg = WireDefault(0.U(4.W)); val wbD = WireDefault(0.U(64.W))
  val updZf = WireDefault(false.B)
  val doHalt = WireDefault(false.B)

  when(op === 0xF4.U) { doHalt := true.B; ilen := 1.U }                                             // HLT
  .elsewhen(isEndbr) { ilen := 4.U }                                                                // ENDBR64
  .elsewhen(op === 0x90.U) { ilen := 1.U }                                                          // NOP
  .elsewhen(hasRexW && op(7, 3) === "b10111".U) {                                                   // REX.W MOV r64, imm32? (B8+rd) -> use C7 /0 for imm32
    wbEn := true.B; wbReg := Cat(rexB, op(2, 0)); wbD := Cat(b(9), b(8), b(7), b(6), b(5), b(4), b(3), b(2))
    ilen := 10.U
  }.elsewhen(hasRexW && op === 0xC7.U) {                                                            // MOV r64, sign-ext imm32
    wbEn := true.B; wbReg := rmF; wbD := Cat(Mux(b(6)(7), Fill(32, 1.U(1.W)), 0.U(32.W)), b(6), b(5), b(4), b(3))
    ilen := 7.U
  }.elsewhen(hasRexW && op === 0x01.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) + gpr(regF); updZf := true.B; ilen := 3.U } // ADD r/m64, r64
  .elsewhen(hasRexW && op === 0x29.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) - gpr(regF); updZf := true.B; ilen := 3.U }  // SUB r/m64, r64
  .elsewhen(hasRexW && op === 0x21.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) & gpr(regF); updZf := true.B; ilen := 3.U }  // AND r/m64, r64
  .elsewhen(hasRexW && op === 0x09.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) | gpr(regF); updZf := true.B; ilen := 3.U }  // OR r/m64, r64
  .elsewhen(hasRexW && op === 0x31.U) { wbEn := true.B; wbReg := rmF; wbD := gpr(rmF) ^ gpr(regF); updZf := true.B; ilen := 3.U }  // XOR r/m64, r64

  when(active) {
    when(doHalt) { halted := true.B }
    .otherwise {
      rip := rip + ilen
      when(wbEn) { gpr(wbReg) := wbD }
      when(updZf) { zf := wbD === 0.U }
    }
  }
  io.imemAddr := rip; io.halted := halted; io.commitValid := active && !doHalt; io.commitRip := rip
  io.commitReg := wbReg; io.commitWdata := wbD; io.zfFlag := zf
}

object GenXxIsaPipeline extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val sv = ChiselStage.emitSystemVerilog(
    new XxIsaPipeline,
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info", "--lowering-options=disallowLocalVariables,disallowPackedArrays", "-disable-layers=Verification")
  )
  val clean = sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") + "\n"
  Files.writeString(Paths.get(outDir, "XxIsaPipeline.sv"), clean)
}
