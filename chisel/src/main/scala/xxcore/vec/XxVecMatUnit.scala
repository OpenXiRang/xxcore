package xxcore.vec

import chisel3._
import chisel3.util._
import xxcore.cfg.XxConfig

/// SSE2/AVX2 SIMD ALU + AMX 4x4 INT8->INT32 TDPBSSD matrix unit.
class XxVecMatUnit(val cfg: XxConfig) extends Module {
  val lanes = cfg.vlen / 32
  val tile  = cfg.matrixTile
  val io = IO(new Bundle {
    val vecValid  = Input(Bool())
    val vecOp     = Input(UInt(3.W)) // 0=VADD, 1=VSUB, 2=VMUL, 3=VMACC, 4=VXOR
    val vecA      = Input(Vec(lanes, UInt(32.W)))
    val vecB      = Input(Vec(lanes, UInt(32.W)))
    val vecC      = Input(Vec(lanes, UInt(32.W)))
    val vecOut    = Output(Vec(lanes, UInt(32.W)))
    val vecDone   = Output(Bool())
    // 4x4 INT8 -> INT32 tiled matrix MAC
    val mmaStart  = Input(Bool())
    val mmaA      = Input(Vec(tile * tile, SInt(8.W)))
    val mmaB      = Input(Vec(tile * tile, SInt(8.W)))
    val mmaAccIn  = Input(Vec(tile * tile, SInt(32.W)))
    val mmaDone   = Output(Bool())
    val mmaAccOut = Output(Vec(tile * tile, SInt(32.W)))
  })

  val vOutR  = RegInit(VecInit(Seq.fill(lanes)(0.U(32.W))))
  val vDoneR = RegInit(false.B)
  vDoneR := io.vecValid
  when(io.vecValid) {
    for (i <- 0 until lanes) {
      val res = MuxLookup(io.vecOp, io.vecA(i) + io.vecB(i))(Seq(
        0.U -> (io.vecA(i) + io.vecB(i)),
        1.U -> (io.vecA(i) - io.vecB(i)),
        2.U -> (io.vecA(i) * io.vecB(i))(31, 0),
        3.U -> (io.vecC(i) + (io.vecA(i) * io.vecB(i))(31, 0)),
        4.U -> (io.vecA(i) ^ io.vecB(i))
      ))
      vOutR(i) := res
    }
  }
  io.vecOut  := vOutR
  io.vecDone := vDoneR

  val mOutR  = RegInit(VecInit(Seq.fill(tile * tile)(0.S(32.W))))
  val mDoneR = RegInit(false.B)
  mDoneR := io.mmaStart
  when(io.mmaStart) {
    for (r <- 0 until tile) {
      for (c <- 0 until tile) {
        var sum = io.mmaAccIn(r * tile + c)
        for (k <- 0 until tile) {
          val prod = (io.mmaA(r * tile + k) * io.mmaB(k * tile + c)).pad(32)
          sum = sum + prod
        }
        mOutR(r * tile + c) := sum
      }
    }
  }
  io.mmaAccOut := mOutR
  io.mmaDone   := mDoneR
}
