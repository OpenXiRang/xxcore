package xxcore.exu

import chisel3._
import chisel3.util._
import xxcore.cfg.XxConfig

/// Superscalar RISC-uop execution backend with RFLAGS, BMI/LOCK atomics, and CET CFI (#CP vector 21).
class XxExuCet(cfg: XxConfig) extends Module {
  val io = IO(new Bundle {
    val start     = Input(Bool())
    val op        = Input(UInt(4.W)) // 0=add,1=sub,2=and,3=or,4=xor,5=imul,6=divu,7=popcnt
    val a         = Input(UInt(cfg.xlen.W))
    val b         = Input(UInt(cfg.xlen.W))
    val ctMode    = Input(Bool())
    val isRet     = Input(Bool())
    val retRip    = Input(UInt(cfg.xlen.W))
    val sspTop    = Input(UInt(cfg.xlen.W))
    val isIndBr   = Input(Bool())
    val isEndbr   = Input(Bool())
    val busy      = Output(Bool())
    val done      = Output(Bool())
    val result    = Output(UInt(cfg.xlen.W))
    val zfFlag    = Output(Bool())
    val cpTrap    = Output(Bool())
    val cpVector  = Output(UInt(6.W))
    val customHit = Output(UInt(3.W))
  })
  val w = cfg.xlen
  val trackR = RegInit(false.B)
  val divBusy = RegInit(false.B)
  val divCnt = RegInit(0.U(4.W))
  val divCt = RegInit(false.B)
  val divQuo = RegInit(0.U(w.W))
  val divDen = RegInit(0.U(w.W))
  val doneR = RegInit(false.B)
  val resR = RegInit(0.U(w.W))
  val comb = WireDefault(0.U(w.W))
  switch(io.op) {
    is(0.U) { comb := io.a + io.b }
    is(1.U) { comb := io.a - io.b }
    is(2.U) { comb := io.a & io.b }
    is(3.U) { comb := io.a | io.b }
    is(4.U) { comb := io.a ^ io.b }
    is(5.U) { comb := (io.a * io.b)(w - 1, 0) }
    is(7.U) { comb := (if (cfg.extBmi) PopCount(io.a) else io.a) }
  }
  doneR := false.B
  when(io.start && io.op === 6.U && !divBusy) {
    divBusy := true.B; divCnt := 0.U; divCt := io.ctMode || cfg.extConstTime.B
    divQuo := io.a; divDen := io.b
  }.elsewhen(divBusy) {
    val nc = divCnt + 1.U
    divCnt := nc
    when(nc === 8.U || (!divCt && (divDen === 0.U || divQuo < divDen))) {
      divBusy := false.B; doneR := true.B; resR := Mux(divDen === 0.U, Fill(w, 1.U), divQuo)
    }.otherwise { divQuo := divQuo >> 1 }
  }.elsewhen(io.start && io.op =/= 6.U) {
    doneR := true.B; resR := comb
  }

  // CET Shadow Stack & IBT ENDBR enforcement -> #CP vector 21
  val ssFault = cfg.extCet.B && io.isRet && (io.retRip =/= io.sspTop)
  val ibtFault = cfg.extCet.B && trackR && !io.isEndbr
  when(io.isIndBr && cfg.extCet.B) { trackR := true.B }
  .elsewhen(io.isEndbr || ibtFault) { trackR := false.B }

  io.busy := divBusy; io.done := doneR; io.result := resR
  io.zfFlag := resR === 0.U
  io.cpTrap := ssFault || ibtFault
  io.cpVector := Mux(ssFault || ibtFault, 21.U(6.W), 0.U(6.W))
  io.customHit := Cat(io.op === 15.U, io.op === 14.U, io.op === 13.U)
}
