package xxcore.ooo

import chisel3._
import chisel3.util._
import xxcore.cfg.XxConfig

/// Parameterized wide superscalar Rename + Checkpoint RAT + circular ROB + PRF scoreboard.
class XxOoOEngine(val cfg: XxConfig) extends Module {
  val iw   = cfg.issueWidth
  val robN = cfg.oooRobEntries
  val robW = log2Ceil(robN)
  val pN   = 64
  val pW   = log2Ceil(pN)
  val cN   = 4
  val cW   = log2Ceil(cN)

  val io = IO(new Bundle {
    val dispValid   = Input(Vec(iw, Bool()))
    val dispArchRd  = Input(Vec(iw, UInt(5.W)))
    val dispPhysRd  = Input(Vec(iw, UInt(pW.W)))
    val dispIsBr    = Input(Vec(iw, Bool()))
    val wbValid     = Input(Bool())
    val wbRobIdx    = Input(UInt(robW.W))
    val wbPhysRd    = Input(UInt(pW.W))
    val brMispred   = Input(Bool())
    val brCkptId    = Input(UInt(cW.W))
    val robFull     = Output(Bool())
    val robCount    = Output(UInt((robW + 1).W))
    val robHead     = Output(UInt(robW.W))
    val robTail     = Output(UInt(robW.W))
    val commitValid = Output(Vec(iw, Bool()))
    val commitCount = Output(UInt((log2Ceil(iw + 1)).W))
    val ckptValid   = Output(UInt(cN.W))
    val prfRdyOut   = Output(UInt(pN.W))
  })

  val robValid  = RegInit(VecInit(Seq.fill(robN)(false.B)))
  val robDone   = RegInit(VecInit(Seq.fill(robN)(false.B)))
  val robPrd    = RegInit(VecInit(Seq.fill(robN)(0.U(pW.W))))
  val robHeadR  = RegInit(0.U(robW.W))
  val robTailR  = RegInit(0.U(robW.W))
  val robCntR   = RegInit(0.U((robW + 1).W))
  val prfRdyR   = RegInit(Fill(pN, 1.U(1.W)).asUInt)
  val ratR      = RegInit(VecInit((0 until 32).map(_.U(pW.W))))
  val ckptTail  = RegInit(VecInit(Seq.fill(cN)(0.U(robW.W))))
  val ckptCnt   = RegInit(VecInit(Seq.fill(cN)(0.U((robW + 1).W))))
  val ckptVldR  = RegInit(0.U(cN.W))
  val ckptPtr   = RegInit(0.U(cW.W))

  val full = robCntR > (robN - iw).U
  io.robFull := full

  // In-order multi-commit from head
  val cmtVec = Wire(Vec(iw, Bool()))
  var chain = true.B
  for (i <- 0 until iw) {
    val idx = (robHeadR + i.U)(robW - 1, 0)
    val ok = chain && (i.U < robCntR) && robValid(idx) && robDone(idx) && !io.brMispred
    cmtVec(i) := ok
    chain = ok
  }
  io.commitValid := cmtVec
  val cmtN = PopCount(cmtVec)
  io.commitCount := cmtN

  // Writeback completes ROB entry and sets PRF ready bit
  val nextPrf = WireDefault(prfRdyR)
  when(io.wbValid && io.wbRobIdx < robN.U) {
    robDone(io.wbRobIdx) := true.B
    nextPrf := prfRdyR | (1.U << io.wbPhysRd)(pN - 1, 0)
  }

  when(io.brMispred) {
    val recTail = ckptTail(io.brCkptId)
    val recCnt  = ckptCnt(io.brCkptId)
    robTailR := recTail
    robCntR  := recCnt
    for (i <- 0 until robN) {
      val age = (i.U - robHeadR)(robW - 1, 0)
      when(age >= recCnt) {
        robValid(i) := false.B
        robDone(i)  := false.B
      }
    }
    ckptVldR := 0.U
    prfRdyR  := Fill(pN, 1.U(1.W)).asUInt
  }.otherwise {
    // Clear committed slots
    for (i <- 0 until iw) {
      val idx = (robHeadR + i.U)(robW - 1, 0)
      when(cmtVec(i)) {
        robValid(idx) := false.B
        robDone(idx)  := false.B
      }
    }
    robHeadR := (robHeadR + cmtN)(robW - 1, 0)

    // Multi-issue dispatch (scope-safe Chisel 7 prefix sums)
    val reqN = Mux(full, 0.U((log2Ceil(iw + 1)).W), PopCount(io.dispValid))
    val dOffs = (0 until iw).map(i => if (i == 0) 0.U((robW + 1).W) else PopCount(io.dispValid.take(i)))
    val prevBr = (0 until iw).map(i => if (i == 0) false.B else io.dispValid.take(i).zip(io.dispIsBr.take(i)).map { case (v, b) => v && b }.reduce(_ || _))
    val clrMasks = (0 until iw).map(i => Mux(!full && io.dispValid(i) && (io.dispPhysRd(i) =/= 0.U), ((1.U(pN.W)) << io.dispPhysRd(i))(pN - 1, 0), 0.U(pN.W)))
    val pMask = nextPrf & ~clrMasks.reduce(_ | _)
    for (i <- 0 until iw) {
      val slot = (robTailR + dOffs(i))(robW - 1, 0)
      when(!full && io.dispValid(i)) {
        robValid(slot) := true.B
        robDone(slot)  := false.B
        robPrd(slot)   := io.dispPhysRd(i)
        ratR(io.dispArchRd(i)) := io.dispPhysRd(i)
        when(!prevBr(i) && io.dispIsBr(i)) {
          ckptTail(ckptPtr) := (slot + 1.U)(robW - 1, 0)
          ckptCnt(ckptPtr)  := (robCntR - cmtN + dOffs(i) + 1.U)(robW, 0)
          ckptVldR          := ckptVldR | (1.U(cN.W) << ckptPtr)(cN - 1, 0)
          ckptPtr           := (ckptPtr + 1.U)(cW - 1, 0)
        }
      }
    }
    robTailR := (robTailR + reqN)(robW - 1, 0)
    val nextCnt = robCntR - cmtN + reqN
    robCntR := Mux(nextCnt > robN.U, robN.U, nextCnt)
    prfRdyR := pMask
  }

  io.robCount  := robCntR
  io.robHead   := robHeadR
  io.robTail   := robTailR
  io.ckptValid := ckptVldR
  io.prfRdyOut := prfRdyR
}
