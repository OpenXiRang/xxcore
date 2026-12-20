package xxcore.predec

import chisel3._
import chisel3.util._
import xxcore.cfg.XxConfig

/// Variable-length 1..15 byte x86 instruction predecoder cracking into RISC micro-op class.
class XxPredecoder(cfg: XxConfig) extends Module {
  val io = IO(new Bundle {
    val bytes     = Input(UInt(120.W)) // 15-byte fetch window (byte0 = LSB)
    val instLen   = Output(UInt(4.W))  // guaranteed in [1..15]
    val hasRex    = Output(Bool())
    val isEndbr   = Output(Bool())
    val is0fEsc   = Output(Bool())
    val uopCount  = Output(UInt(2.W))  // 1..3 RISC micro-ops
    val lenFault  = Output(Bool())     // #GP if decoded > 15 bytes
  })

  def byteAt(idx: Int): UInt = io.bytes(idx * 8 + 7, idx * 8)

  val b0 = byteAt(0)
  val b1 = byteAt(1)
  val b2 = byteAt(2)
  val b3 = byteAt(3)

  val isLegacyPfx = b0 === 0x66.U || b0 === 0x67.U || b0 === 0xF0.U || b0 === 0xF2.U || b0 === 0xF3.U
  val pfxLen = Mux(isLegacyPfx, 1.U(4.W), 0.U(4.W))
  val afterPfx = Mux(isLegacyPfx, b1, b0)
  val hasRex = cfg.xlen.U === 64.U && (afterPfx(7, 4) === 4.U)
  val rexLen = Mux(hasRex, 1.U(4.W), 0.U(4.W))
  val opOff = pfxLen + rexLen
  val opByte = Mux(opOff === 0.U, b0, Mux(opOff === 1.U, b1, b2))
  val is0f = opByte === 0x0F.U
  val op2 = Mux(opOff === 0.U, b1, Mux(opOff === 1.U, b2, b3))

  // Detect CET ENDBR64 (F3 0F 1E FA) / ENDBR32 (F3 0F 1E FB)
  val isEndbr = b0 === 0xF3.U && b1 === 0x0F.U && b2 === 0x1E.U && (b3 === 0xFA.U || b3 === 0xFB.U)
  val rawLen = Mux(isEndbr, 4.U(5.W),
    Mux(opByte === 0x90.U || opByte === 0xC3.U || opByte === 0xF4.U, pfxLen +& rexLen +& 1.U,
    Mux(is0f, pfxLen +& rexLen +& 3.U,
    Mux(opByte === 0xB8.U, pfxLen +& rexLen +& 5.U,
      pfxLen +& rexLen +& 2.U))))

  io.lenFault := rawLen > 15.U
  io.instLen := Mux(rawLen === 0.U, 1.U, Mux(rawLen > 15.U, 15.U, rawLen(3, 0)))
  io.hasRex := hasRex
  io.isEndbr := isEndbr
  io.is0fEsc := is0f
  io.uopCount := Mux(isEndbr || opByte === 0x90.U, 1.U, Mux(is0f && op2 === 0xB1.U, 3.U, 2.U))
}
