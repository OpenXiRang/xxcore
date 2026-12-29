package xxcore.top

import chisel3._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}
import xxcore.cfg.XxConfig
import xxcore.ooo.XxOoOEngine
import xxcore.vec.XxVecMatUnit
import xxcore.hyp.XxHypMmu

class XxElevateWrap(val cfg: XxConfig) extends Module {
  val ooo = Module(new XxOoOEngine(cfg))
  val vec = Module(new XxVecMatUnit(cfg))
  val hyp = Module(new XxHypMmu(cfg))
  val io = IO(new Bundle {
    val dispValid   = Input(Vec(cfg.issueWidth, Bool()))
    val dispIsBr    = Input(Vec(cfg.issueWidth, Bool()))
    val wbValid     = Input(Bool())
    val brMispred   = Input(Bool())
    val robFull     = Output(Bool())
    val robCount    = Output(UInt(6.W))
    val vecValid    = Input(Bool())
    val vecOp       = Input(UInt(3.W))
    val vecDone     = Output(Bool())
    val mmaStart    = Input(Bool())
    val mmaDone     = Output(Bool())
    val virtEn      = Input(Bool())
    val hfence      = Input(Bool())
    val reqValid    = Input(Bool())
    val reqGpa      = Input(UInt(32.W))
    val s2WrValid   = Input(Bool())
    val s2WrGpa     = Input(UInt(32.W))
    val s2WrHpa     = Input(UInt(32.W))
    val s2WrPerm    = Input(Bool())
    val guestFault  = Output(Bool())
    val respHit     = Output(Bool())
  })
  ooo.io.dispValid := io.dispValid
  ooo.io.dispArchRd.foreach(_ := 1.U)
  ooo.io.dispPhysRd.foreach(_ := 32.U)
  ooo.io.dispIsBr := io.dispIsBr
  ooo.io.wbValid := io.wbValid
  ooo.io.wbRobIdx := 0.U
  ooo.io.wbPhysRd := 32.U
  ooo.io.brMispred := io.brMispred
  ooo.io.brCkptId := 0.U
  io.robFull := ooo.io.robFull
  io.robCount := ooo.io.robCount

  vec.io.vecValid := io.vecValid
  vec.io.vecOp := io.vecOp
  vec.io.vecA.foreach(_ := 3.U)
  vec.io.vecB.foreach(_ := 5.U)
  vec.io.vecC.foreach(_ := 7.U)
  io.vecDone := vec.io.vecDone
  vec.io.mmaStart := io.mmaStart
  vec.io.mmaA.foreach(_ := 1.S)
  vec.io.mmaB.foreach(_ := 2.S)
  vec.io.mmaAccIn.foreach(_ := 0.S)
  io.mmaDone := vec.io.mmaDone

  hyp.io.virtEn := io.virtEn
  hyp.io.hfence := io.hfence
  hyp.io.reqValid := io.reqValid
  hyp.io.reqGpa := io.reqGpa
  hyp.io.s2WrValid := io.s2WrValid
  hyp.io.s2WrIdx := 0.U
  hyp.io.s2WrGpa := io.s2WrGpa
  hyp.io.s2WrHpa := io.s2WrHpa
  hyp.io.s2WrPerm := io.s2WrPerm
  hyp.io.eptp := 0.U
  hyp.io.vmcs := 0.U
  io.guestFault := hyp.io.guestFault
  io.respHit := hyp.io.respHit
}

object GenXxElevate extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val cfg = XxConfig(issueWidth = 4, oooRobEntries = 16, vlen = 256, matrixTile = 4, extHypervisor = true)
  val sv = ChiselStage.emitSystemVerilog(
    new XxElevateWrap(cfg),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info", "--lowering-options=disallowLocalVariables,disallowPackedArrays", "-disable-layers=Verification")
  )
  val clean = "/* verilator lint_off DECLFILENAME */\n/* verilator lint_off UNUSEDSIGNAL */\n" +
    sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") +
    "\n/* verilator lint_on UNUSEDSIGNAL */\n/* verilator lint_on DECLFILENAME */\n"
  Files.writeString(Paths.get(outDir, "XxElevateWrap.sv"), clean)
}
