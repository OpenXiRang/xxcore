package xxcore.top

import chisel3._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}
import xxcore.cfg.XxConfig
import xxcore.predec.XxPredecoder
import xxcore.exu.XxExuCet

class XxCoreChisel(val cfg: XxConfig = XxConfig.x8664) extends Module {
  val io = IO(new Bundle {
    val fetchBytes = Input(UInt(120.W))
    val start      = Input(Bool())
    val op         = Input(UInt(4.W))
    val a          = Input(UInt(cfg.xlen.W))
    val b          = Input(UInt(cfg.xlen.W))
    val ctMode     = Input(Bool())
    val isRet      = Input(Bool())
    val retRip     = Input(UInt(cfg.xlen.W))
    val sspTop     = Input(UInt(cfg.xlen.W))
    val isIndBr    = Input(Bool())
    val busPending = Input(Bool())
    val busRsp     = Input(Bool())
    val instLen    = Output(UInt(4.W))
    val uopCount   = Output(UInt(2.W))
    val isEndbr    = Output(Bool())
    val busy       = Output(Bool())
    val done       = Output(Bool())
    val result     = Output(UInt(cfg.xlen.W))
    val zfFlag     = Output(Bool())
    val cpTrap     = Output(Bool())
    val cpVector   = Output(UInt(6.W))
    val busTimeout = Output(Bool())
    val customHit  = Output(UInt(3.W))
  })
  val pd = Module(new XxPredecoder(cfg))
  val exu = Module(new XxExuCet(cfg))
  pd.io.bytes := io.fetchBytes
  exu.io.start := io.start; exu.io.op := io.op; exu.io.a := io.a; exu.io.b := io.b
  exu.io.ctMode := io.ctMode; exu.io.isRet := io.isRet; exu.io.retRip := io.retRip
  exu.io.sspTop := io.sspTop; exu.io.isIndBr := io.isIndBr; exu.io.isEndbr := pd.io.isEndbr

  val wd = RegInit(0.U(16.W))
  val wdErr = RegInit(false.B)
  when(io.busPending && !io.busRsp) {
    when(wd >= cfg.busTimeoutCycles.U) { wdErr := true.B; wd := 0.U }
    .otherwise { wd := wd + 1.U }
  }.otherwise { wd := 0.U; when(io.busRsp) { wdErr := false.B } }

  io.instLen := pd.io.instLen; io.uopCount := pd.io.uopCount; io.isEndbr := pd.io.isEndbr
  io.busy := exu.io.busy; io.done := exu.io.done; io.result := exu.io.result
  io.zfFlag := exu.io.zfFlag; io.cpTrap := exu.io.cpTrap; io.cpVector := exu.io.cpVector
  io.busTimeout := wdErr; io.customHit := exu.io.customHit
}

object GenXxCore extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val sv = ChiselStage.emitSystemVerilog(
    new XxCoreChisel(XxConfig.x8664),
    firtoolOpts = Array("-disable-all-randomization", "-strip-debug-info", "--lowering-options=disallowLocalVariables,disallowPackedArrays", "-disable-layers=Verification")
  )
  val clean = "/* verilator lint_off DECLFILENAME */\n/* verilator lint_off UNUSEDSIGNAL */\n" +
    sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") +
    "\n/* verilator lint_on UNUSEDSIGNAL */\n/* verilator lint_on DECLFILENAME */\n"
  Files.writeString(Paths.get(outDir, "XxCoreChisel.sv"), clean)
}
