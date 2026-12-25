package xxcore.cache

import chisel3._
import chisel3.util._
import xxcore.cfg.XxConfig
import xxcore.bus.CohBusIO

/// Parameterized Set-Associative Write-Back Coherent L1 I$/D$ + MSHR engine wired to XxConfig.
/// Supports unaligned 16-byte instruction fetch windows (two consecutive 8-byte lines) for x86-64.
class CohL1Cache(val cfg: XxConfig, val sets: Int = 8) extends Module {
  require((sets & (sets - 1)) == 0 && sets >= 4)
  val ways = cfg.l1dWays
  val nMshrs = cfg.mshrs
  val idxBits = log2Ceil(sets)
  val tagBits = 64 - 3 - idxBits

  val io = IO(new Bundle {
    val ifReqValid  = Input(Bool())
    val ifReqAddr   = Input(UInt(64.W))
    val ifHit       = Output(Bool())
    val ifRdata     = Output(UInt(64.W))
    val dReqValid   = Input(Bool())
    val dReqWrite   = Input(Bool())
    val dReqAddr    = Input(UInt(64.W))
    val dReqWdata   = Input(UInt(64.W))
    val dReqWstrb   = Input(UInt(8.W))
    val dHit        = Output(Bool())
    val dRdata      = Output(UInt(64.W))
    val ptwReqValid = Input(Bool())
    val ptwReqAddr  = Input(UInt(64.W))
    val ptwHit      = Output(Bool())
    val ptwRdata    = Output(UInt(64.W))
    val iflush      = Input(Bool())
    val coh         = new CohBusIO
    val mshrBusy    = Output(Bool())
    val evictPulse  = Output(Bool())
  })

  val dValid = RegInit(VecInit(Seq.fill(sets)(VecInit(Seq.fill(ways)(false.B)))))
  val dDirty = RegInit(VecInit(Seq.fill(sets)(VecInit(Seq.fill(ways)(false.B)))))
  val dPerm  = RegInit(VecInit(Seq.fill(sets)(VecInit(Seq.fill(ways)(0.U(2.W))))))
  val dTag   = RegInit(VecInit(Seq.fill(sets)(VecInit(Seq.fill(ways)(0.U(tagBits.W))))))
  val dData  = RegInit(VecInit(Seq.fill(sets)(VecInit(Seq.fill(ways)(0.U(64.W))))))
  val dRepl  = RegInit(VecInit(Seq.fill(sets)(0.U(log2Ceil(ways.max(2)).W))))

  val iValid = RegInit(VecInit(Seq.fill(sets)(false.B)))
  val iTag   = RegInit(VecInit(Seq.fill(sets)(0.U(tagBits.W))))
  val iData  = RegInit(VecInit(Seq.fill(sets)(0.U(64.W))))

  val mshrV    = RegInit(VecInit(Seq.fill(nMshrs)(false.B)))
  val mshrAddr = RegInit(VecInit(Seq.fill(nMshrs)(0.U(64.W))))
  val mshrExcl = RegInit(VecInit(Seq.fill(nMshrs)(false.B)))

  val sIdle :: sEvict :: sAcq :: sGrant :: sAck :: Nil = Enum(5)
  val st       = RegInit(sIdle)
  val reqKind  = RegInit(0.U(2.W))
  val reqAddr  = RegInit(0.U(64.W))
  val reqExcl  = RegInit(false.B)
  val reqWay   = RegInit(0.U(log2Ceil(ways.max(2)).W))
  val evictAdr = RegInit(0.U(64.W))
  val evictDat = RegInit(0.U(64.W))
  val ptwBufV  = RegInit(false.B)
  val ptwBufA  = RegInit(0.U(64.W))
  val ptwBufD  = RegInit(0.U(64.W))

  val prbPend  = RegInit(false.B)
  val prbAddr  = RegInit(0.U(64.W))
  val prbToP   = RegInit(0.U(2.W))
  val prbHasD  = RegInit(false.B)
  val prbDat   = RegInit(0.U(64.W))

  def mergeBytes(oldV: UInt, newV: UInt, strb: UInt): UInt = {
    Cat((0 until 8).reverse.map(i => Mux(strb(i), newV(8 * i + 7, 8 * i), oldV(8 * i + 7, 8 * i))))
  }

  val dIdx = io.dReqAddr(2 + idxBits, 3)
  val dTg  = io.dReqAddr(63, 3 + idxBits)
  val dWayTagHit = (0 until ways).map(w => dValid(dIdx)(w) && dTag(dIdx)(w) === dTg)
  val dWayPermOk = (0 until ways).map(w => !io.dReqWrite || dPerm(dIdx)(w) === 3.U)
  val dWayHit    = (0 until ways).map(w => dWayTagHit(w) && dWayPermOk(w))
  val dHitAny    = dWayHit.reduce(_ || _)
  val dHitData   = Mux1H(dWayHit, dData(dIdx))
  val dAnyTagHit = dWayTagHit.reduce(_ || _)
  val dTagHitWay = OHToUInt(VecInit(dWayTagHit))

  val iIdx = io.ifReqAddr(2 + idxBits, 3)
  val iTg  = io.ifReqAddr(63, 3 + idxBits)
  val iDWayHit = (0 until ways).map(w => dValid(iIdx)(w) && dTag(iIdx)(w) === iTg)
  val iDHitAny = iDWayHit.reduce(_ || _)
  val iHitOwn  = iValid(iIdx) && iTag(iIdx) === iTg
  val iHitAny  = iHitOwn || iDHitAny
  val iHitData = Mux(iDHitAny, Mux1H(iDWayHit, dData(iIdx)), iData(iIdx))

  val pIdx = io.ptwReqAddr(2 + idxBits, 3)
  val pTg  = io.ptwReqAddr(63, 3 + idxBits)
  val pDWayHit = (0 until ways).map(w => dValid(pIdx)(w) && dTag(pIdx)(w) === pTg)
  val pDHitAny = pDWayHit.reduce(_ || _)
  val pBufHit  = ptwBufV && ptwBufA === Cat(io.ptwReqAddr(63, 3), 0.U(3.W))
  val pHitAny  = pDHitAny || pBufHit
  val pHitData = Mux(pDHitAny, Mux1H(pDWayHit, dData(pIdx)), ptwBufD)

  val doGrant = (st === sGrant) && io.coh.grantValid
  val canProbe = !prbPend && (st =/= sGrant)
  val evictPulseR = RegInit(false.B)
  evictPulseR := false.B
  io.evictPulse := evictPulseR

  io.ifHit    := iHitAny
  io.ifRdata  := iHitData
  io.dHit     := dHitAny && !prbPend && !doGrant && !(canProbe && io.coh.probeValid)
  io.dRdata   := dHitData
  io.ptwHit   := pHitAny
  io.ptwRdata := pHitData
  io.mshrBusy := mshrV.reduce(_ || _)

  when(io.iflush) {
    for (s <- 0 until sets) { iValid(s) := false.B }
  }

  when(io.dReqValid && io.dReqWrite && dHitAny && !prbPend && !(canProbe && io.coh.probeValid) && !doGrant) {
    val hw = OHToUInt(VecInit(dWayHit))
    dData(dIdx)(hw)  := mergeBytes(dHitData, io.dReqWdata, io.dReqWstrb)
    dDirty(dIdx)(hw) := true.B
    dRepl(dIdx)      := hw + 1.U
    when(ptwBufV && ptwBufA === Cat(io.dReqAddr(63, 3), 0.U(3.W))) {
      ptwBufV := false.B
    }
  }

  when(prbPend && io.coh.relReady) {
    prbPend := false.B
  }.elsewhen(canProbe && io.coh.probeValid) {
    val pa  = Cat(io.coh.probeAddr(63, 3), 0.U(3.W))
    val psi = pa(2 + idxBits, 3)
    val ptg = pa(63, 3 + idxBits)
    val ph  = (0 until ways).map(w => dValid(psi)(w) && dTag(psi)(w) === ptg)
    val pAny = ph.reduce(_ || _)
    when(io.coh.probeCapPerm === 0.U && iValid(psi) && iTag(psi) === ptg) {
      iValid(psi) := false.B
    }
    when(io.coh.probeCapPerm === 0.U && ptwBufV && ptwBufA === pa) {
      ptwBufV := false.B
    }
    prbPend := true.B
    prbAddr := pa
    when(pAny) {
      val pw = OHToUInt(VecInit(ph))
      val wasDirty = dDirty(psi)(pw)
      val curPerm  = dPerm(psi)(pw)
      val newPerm  = Mux(io.coh.probeCapPerm === 0.U, 0.U(2.W),
                     Mux(curPerm === 3.U && io.coh.probeCapPerm === 1.U, 1.U(2.W), curPerm))
      dValid(psi)(pw) := (newPerm =/= 0.U)
      dDirty(psi)(pw) := false.B
      dPerm(psi)(pw)  := newPerm
      prbToP  := newPerm
      prbHasD := wasDirty
      prbDat  := dData(psi)(pw)
    }.otherwise {
      prbToP  := 0.U
      prbHasD := false.B
      prbDat  := 0.U
    }
  }

  switch(st) {
    is(sIdle) {
      when(io.ptwReqValid && !pHitAny) {
        val aligned = Cat(io.ptwReqAddr(63, 3), 0.U(3.W))
        reqKind := 2.U; reqAddr := aligned; reqExcl := false.B
        mshrV(nMshrs - 1) := true.B; mshrAddr(nMshrs - 1) := aligned; mshrExcl(nMshrs - 1) := false.B
        st := sAcq
      }.elsewhen(io.dReqValid && !dHitAny) {
        val aligned = Cat(io.dReqAddr(63, 3), 0.U(3.W))
        val wSel = Mux(dAnyTagHit, dTagHitWay, dRepl(dIdx))
        reqKind := 0.U; reqAddr := aligned; reqExcl := io.dReqWrite; reqWay := wSel
        mshrV(0) := true.B; mshrAddr(0) := aligned; mshrExcl(0) := io.dReqWrite
        when(!dAnyTagHit && dValid(dIdx)(wSel) && dDirty(dIdx)(wSel)) {
          evictAdr := Cat(dTag(dIdx)(wSel), dIdx, 0.U(3.W))
          evictDat := dData(dIdx)(wSel)
          dValid(dIdx)(wSel) := false.B
          dDirty(dIdx)(wSel) := false.B
          dPerm(dIdx)(wSel)  := 0.U
          st := sEvict
        }.otherwise {
          st := sAcq
        }
      }.elsewhen(io.ifReqValid && !iHitAny) {
        val aligned = Cat(io.ifReqAddr(63, 3), 0.U(3.W))
        reqKind := 1.U; reqAddr := aligned; reqExcl := false.B
        mshrV(nMshrs - 1) := true.B; mshrAddr(nMshrs - 1) := aligned; mshrExcl(nMshrs - 1) := false.B
        st := sAcq
      }
    }
    is(sEvict) {
      when(!prbPend && io.coh.relReady) {
        evictPulseR := true.B
        st := sAcq
      }
    }
    is(sAcq) {
      when(io.coh.acqReady) { st := sGrant }
    }
    is(sGrant) {
      when(io.coh.grantValid) {
        val si = reqAddr(2 + idxBits, 3)
        val tg = reqAddr(63, 3 + idxBits)
        when(reqKind === 0.U) {
          dValid(si)(reqWay) := true.B
          dDirty(si)(reqWay) := false.B
          dPerm(si)(reqWay)  := io.coh.grantToPerm
          dTag(si)(reqWay)   := tg
          dData(si)(reqWay)  := io.coh.grantData
          dRepl(si)          := reqWay + 1.U
        }.elsewhen(reqKind === 1.U) {
          iValid(si) := true.B
          iTag(si)   := tg
          iData(si)  := io.coh.grantData
        }.otherwise {
          ptwBufV := true.B
          ptwBufA := reqAddr
          ptwBufD := io.coh.grantData
        }
        st := sAck
      }
    }
    is(sAck) {
      when(reqKind === 0.U) { mshrV(0) := false.B }.otherwise { mshrV(nMshrs - 1) := false.B }
      st := sIdle
    }
  }

  val sendEvict = !prbPend && (st === sEvict)
  io.coh.acqValid      := (st === sAcq)
  io.coh.acqAddr       := reqAddr
  io.coh.acqToPerm     := Mux(reqExcl, 3.U(2.W), 1.U(2.W))
  io.coh.probeReady    := canProbe
  io.coh.relValid      := prbPend || sendEvict
  io.coh.relAddr       := Mux(prbPend, prbAddr, evictAdr)
  io.coh.relToPerm     := Mux(prbPend, prbToP, 0.U(2.W))
  io.coh.relHasData    := Mux(prbPend, prbHasD, true.B)
  io.coh.relData       := Mux(prbPend, prbDat, evictDat)
  io.coh.grantAckValid := (st === sAck)
}
