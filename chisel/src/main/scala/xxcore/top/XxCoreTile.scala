package xxcore.top

import chisel3._
import chisel3.util._
import _root_.circt.stage.ChiselStage
import java.nio.file.{Files, Paths}
import xxcore.cfg.XxConfig
import xxcore.bus.CoreSocketIO
import xxcore.cache.CohL1Cache
import xxcore.mmu.XxPtw
import xxcore.pipe.XxTilePipe

/// Modular x86-64 coherent tile combining variable-length 5-stage XxTilePipe + 16B fetch window
/// assembler + parameterized CohL1Cache + IA-32e 4-level XxPtw + CoreSocketIO.
class XxCoreTile(val cfg: XxConfig = XxConfig.x8664) extends Module {
  val io = IO(new Bundle {
    val resetVec    = Input(UInt(64.W))
    val runEn       = Input(Bool())
    val socket      = new CoreSocketIO
    val halted      = Output(Bool())
    val pcOut       = Output(UInt(64.W))
    val commitCount = Output(UInt(64.W))
    val dualCount   = Output(UInt(64.W))
    val trapCount   = Output(UInt(32.W))
    val ptwWalks    = Output(UInt(32.W))
    val raxOut      = Output(UInt(64.W))
  })

  val pipe = Module(new XxTilePipe(cfg))
  val l1   = Module(new CohL1Cache(cfg))
  val ptw  = Module(new XxPtw(8))

  pipe.io.resetVec := io.resetVec
  pipe.io.runEn    := io.runEn
  pipe.io.extIrq   := io.socket.extIrq

  // 24-byte (3 x 8-byte chunk) instruction window buffer for cross-boundary x86-64 fetch
  val fbBase = RegInit(0.U(64.W))
  val fbV    = RegInit(VecInit(Seq.fill(3)(false.B)))
  val fbDat  = RegInit(VecInit(Seq.fill(3)(0.U(64.W))))

  val wantBase = Cat(pipe.io.ifVa(63, 3), 0.U(3.W))
  val wantOff  = pipe.io.ifVa(2, 0)
  val need2    = wantOff >= 2.U
  val sameBase = fbBase === wantBase
  val haveWin  = sameBase && fbV(0) && fbV(1) && (!need2 || fbV(2))
  val missIdx  = Mux(!sameBase || !fbV(0), 0.U(2.W), Mux(!fbV(1), 1.U(2.W), 2.U(2.W)))
  val ifNeedVa = wantBase + (missIdx << 3)
  val ifNeedFill = pipe.io.ifValid && !haveWin

  when(pipe.io.tlbi) {
    for (i <- 0 until 3) { fbV(i) := false.B }
  }

  val dNeedsPtw = pipe.io.memValid
  ptw.io.pgEn     := pipe.io.pgEn
  ptw.io.wpEn     := pipe.io.wpEn
  ptw.io.cr3      := pipe.io.cr3
  ptw.io.tlbi     := pipe.io.tlbi
  ptw.io.reqValid := dNeedsPtw || ifNeedFill
  ptw.io.reqWrite := dNeedsPtw && pipe.io.memWrite
  ptw.io.reqVa    := Mux(dNeedsPtw, pipe.io.memVa, ifNeedVa)

  l1.io.ptwReqValid := ptw.io.ptwValid
  l1.io.ptwReqAddr  := ptw.io.ptwAddr
  ptw.io.ptwHit     := l1.io.ptwHit
  ptw.io.ptwRdata   := l1.io.ptwRdata
  l1.io.iflush      := pipe.io.tlbi

  val dPa     = ptw.io.respPa
  val dIsMmio = dPa < 0x40000000L.U(64.W)

  // Atomic RMW / LOCK XADD helper in L1D (when hit in exclusive Tip state!)
  val rmwRes = MuxLookup(pipe.io.memRmwOp, pipe.io.memWdata)(Seq(
    1.U -> (l1.io.dRdata + pipe.io.memWdata),
    2.U -> (l1.io.dRdata - pipe.io.memWdata),
    3.U -> (l1.io.dRdata & pipe.io.memWdata),
    4.U -> (l1.io.dRdata | pipe.io.memWdata),
    5.U -> (l1.io.dRdata ^ pipe.io.memWdata)
  ))
  val l1Wdata = Mux(pipe.io.memRmw, rmwRes, pipe.io.memWdata)

  val dXlatOk = dNeedsPtw && ptw.io.respHit && !ptw.io.respFault

  // CoreTier=Big elevation unit (4-wide OoO tracker + 256b SIMD/4x4 Matrix MAC + Stage-2 Hypervisor MMU)
  val elevCfg = XxConfig(issueWidth = 4, oooRobEntries = 16, vlen = 256, matrixTile = 4, extHypervisor = true)
  val elev    = Module(new XxElevateWrap(elevCfg))
  val elevVirtEn   = RegInit(false.B)
  val elevVecDone  = RegInit(false.B)
  val elevMmaDone  = RegInit(false.B)
  val elevProbeGpa = RegInit(0.U(32.W))
  val elevProbeV   = RegInit(false.B)
  val elevS2Gpa    = RegInit(0.U(32.W))
  val elevS2WrV    = RegInit(false.B)
  val elevHfence   = RegInit(false.B)
  val elevVecGo    = RegInit(false.B)
  val elevMmaGo    = RegInit(false.B)

  elevHfence := false.B
  elevS2WrV  := false.B
  elevProbeV := false.B
  elevVecGo  := false.B
  elevMmaGo  := false.B

  val dIsElev = dXlatOk && (dPa >= 0x09010000L.U(64.W)) && (dPa < 0x09010020L.U(64.W))
  when(dIsElev && pipe.io.memWrite) {
    val off = dPa(4, 0)
    when(off === 0.U) {
      elevVirtEn  := pipe.io.memWdata(0)
      elevHfence  := pipe.io.memWdata(1)
      elevVecGo   := pipe.io.memWdata(2)
      elevMmaGo   := pipe.io.memWdata(3)
    }.elsewhen(off === 8.U) {
      elevS2Gpa := pipe.io.memWdata(31, 0)
      elevS2WrV := true.B
    }.elsewhen(off === 16.U) {
      elevProbeGpa := pipe.io.memWdata(31, 0)
      elevProbeV   := true.B
    }
  }
  when(elev.io.vecDone) { elevVecDone := true.B }
  when(elev.io.mmaDone) { elevMmaDone := true.B }

  elev.io.dispValid(0) := pipe.io.ifValid && pipe.io.ifReady
  for (i <- 1 until 4) { elev.io.dispValid(i) := false.B }
  for (i <- 0 until 4) { elev.io.dispIsBr(i)  := false.B }
  elev.io.wbValid   := true.B
  elev.io.brMispred := false.B
  elev.io.vecValid  := elevVecGo
  elev.io.vecOp     := 1.U
  elev.io.mmaStart  := elevMmaGo
  elev.io.virtEn    := elevVirtEn
  elev.io.hfence    := elevHfence
  elev.io.reqValid  := elevProbeV
  elev.io.reqGpa    := elevProbeGpa
  elev.io.s2WrValid := elevS2WrV
  elev.io.s2WrGpa   := elevS2Gpa
  elev.io.s2WrHpa   := 0x80000000L.U(32.W)
  elev.io.s2WrPerm  := true.B

  val elevRdata = Mux(dPa(4, 0) === 0.U,
    chisel3.util.Cat(0.U(60.W), elev.io.guestFault, elev.io.respHit, elevMmaDone, elevVecDone),
    chisel3.util.Cat(0.U(57.W), elev.io.robFull, elev.io.robCount))

  l1.io.dReqValid := dXlatOk && !dIsMmio && !dIsElev
  l1.io.dReqWrite := pipe.io.memWrite
  l1.io.dReqAddr  := dPa
  l1.io.dReqWdata := l1Wdata
  l1.io.dReqWstrb := pipe.io.memWstrb

  val mmioIssued = RegInit(false.B)
  val mmioReqGo  = dXlatOk && dIsMmio && !dIsElev && !mmioIssued
  when(mmioReqGo && io.socket.mmio.ready) { mmioIssued := true.B }
  when(io.socket.mmio.rspValid) { mmioIssued := false.B }
  io.socket.mmio.valid := mmioReqGo
  io.socket.mmio.write := pipe.io.memWrite
  io.socket.mmio.addr  := dPa
  io.socket.mmio.wdata := pipe.io.memWdata
  io.socket.mmio.wstrb := pipe.io.memWstrb

  pipe.io.memReady := dXlatOk && Mux(dIsElev, true.B, Mux(dIsMmio, io.socket.mmio.rspValid, l1.io.dHit))
  pipe.io.memRdata := Mux(dIsElev, elevRdata, Mux(dIsMmio, io.socket.mmio.rdata, l1.io.dRdata))
  pipe.io.memFault := dNeedsPtw && ptw.io.respFault
  pipe.io.memErr   := ptw.io.respErr

  val iXlatOk = !dNeedsPtw && ifNeedFill && ptw.io.respHit && !ptw.io.respFault
  val iPa     = ptw.io.respPa
  l1.io.ifReqValid := iXlatOk
  l1.io.ifReqAddr  := iPa

  when(iXlatOk && l1.io.ifHit) {
    when(!sameBase) {
      fbBase := wantBase
      fbV(0) := true.B; fbDat(0) := l1.io.ifRdata
      fbV(1) := false.B; fbV(2) := false.B
    }.otherwise {
      fbV(missIdx)   := true.B
      fbDat(missIdx) := l1.io.ifRdata
    }
  }

  val full192 = Cat(fbDat(2), fbDat(1), fbDat(0))
  pipe.io.ifReady := haveWin
  pipe.io.ifBytes := (full192 >> (wantOff << 3))(127, 0)

  io.socket.coh <> l1.io.coh

  io.halted      := pipe.io.halted
  io.pcOut       := pipe.io.pcOut
  io.commitCount := pipe.io.commitCount
  io.dualCount   := pipe.io.dualCount
  io.trapCount   := pipe.io.trapCount
  io.ptwWalks    := ptw.io.walkCount
  io.raxOut      := pipe.io.raxOut
}

object GenXxCoreTile extends App {
  val outDir = if (args.nonEmpty) args(0) else "../rtl"
  Files.createDirectories(Paths.get(outDir))
  val sv = ChiselStage.emitSystemVerilog(
    new XxCoreTile(XxConfig.x8664),
    firtoolOpts = Array(
      "-disable-all-randomization",
      "-strip-debug-info",
      "--lowering-options=disallowLocalVariables,disallowPackedArrays",
      "-disable-layers=Verification"
    )
  )
  val clean = "/* verilator lint_off DECLFILENAME */\n/* verilator lint_off UNUSEDSIGNAL */\n" +
    sv.linesIterator.filterNot(_.contains("layers-")).mkString("\n") +
    "\n/* verilator lint_on UNUSEDSIGNAL */\n/* verilator lint_on DECLFILENAME */\n"
  Files.writeString(Paths.get(outDir, "XxCoreTile.sv"), clean)
}
