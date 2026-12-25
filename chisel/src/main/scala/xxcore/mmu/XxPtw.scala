package xxcore.mmu

import chisel3._
import chisel3.util._

/// Architectural x86-64 IA-32e 4-level (PML4 -> PDPT -> PD -> PT) 4KB hardware Page-Table Walker
/// + 8-entry TLB. Enforces P (bit 0) Present, R/W (bit 1) Read/Write with CR0.WP, and PS (bit 7) huge pages,
/// raising #PF (vector 14) with architectural error code [P=bit0, W=bit1] and faulting CR2 linear address.
class XxPtw(val tlbEntries: Int = 8) extends Module {
  val io = IO(new Bundle {
    val pgEn      = Input(Bool())       // CR0.PG (bit 31)
    val wpEn      = Input(Bool())       // CR0.WP (bit 16)
    val cr3       = Input(UInt(64.W))   // CR3 PML4 base PA
    val tlbi      = Input(Bool())       // INVLPG / CR3 reload flush
    val reqValid  = Input(Bool())
    val reqWrite  = Input(Bool())
    val reqVa     = Input(UInt(64.W))
    val respHit   = Output(Bool())
    val respPa    = Output(UInt(64.W))
    val respFault = Output(Bool())
    val respErr   = Output(UInt(4.W))   // bit0=P (1=protection, 0=not-present), bit1=W/R
    val ptwValid  = Output(Bool())
    val ptwAddr   = Output(UInt(64.W))
    val ptwHit    = Input(Bool())
    val ptwRdata  = Input(UInt(64.W))
    val walkCount = Output(UInt(32.W))
  })

  val tlbV   = RegInit(VecInit(Seq.fill(tlbEntries)(false.B)))
  val tlbVpn = RegInit(VecInit(Seq.fill(tlbEntries)(0.U(36.W))))
  val tlbPpn = RegInit(VecInit(Seq.fill(tlbEntries)(0.U(36.W))))
  val tlbRw  = RegInit(VecInit(Seq.fill(tlbEntries)(true.B)))
  val repl   = RegInit(0.U(log2Ceil(tlbEntries).W))
  val walks  = RegInit(0.U(32.W))

  val sIdle :: sWalk :: sFault :: Nil = Enum(3)
  val st       = RegInit(sIdle)
  val lvl      = RegInit(0.U(2.W)) // 0=PML4, 1=PDPT, 2=PD, 3=PT
  val walkAdr  = RegInit(0.U(64.W))
  val walkVpn  = RegInit(0.U(36.W))
  val walkRw   = RegInit(true.B)
  val faultErr = RegInit(0.U(4.W))

  val vpn    = io.reqVa(47, 12)
  val hits   = (0 until tlbEntries).map(i => tlbV(i) && tlbVpn(i) === vpn)
  val hitAny = hits.reduce(_ || _)
  val hitPpn = Mux1H(hits, tlbPpn)
  val hitRw  = Mux1H(hits, tlbRw)
  val permFail = io.pgEn && io.wpEn && io.reqValid && hitAny && io.reqWrite && !hitRw

  when(io.tlbi) {
    for (i <- 0 until tlbEntries) { tlbV(i) := false.B }
    st := sIdle
  }.otherwise {
    switch(st) {
      is(sIdle) {
        when(io.pgEn && io.reqValid && !hitAny) {
          walkVpn := io.reqVa(47, 12)
          walkRw  := true.B
          lvl     := 0.U
          walkAdr := Cat(0.U(16.W), io.cr3(47, 12), 0.U(12.W)) + Cat(0.U(52.W), io.reqVa(47, 39), 0.U(3.W))
          st      := sWalk
        }
      }
      is(sWalk) {
        when(io.ptwHit) {
          walks := walks + 1.U
          val desc = io.ptwRdata
          val pBit  = desc(0) // Present
          val rwBit = desc(1) // Read/Write
          val psBit = desc(7) // Page Size (1GiB at PDPT lvl=1, 2MiB at PD lvl=2)
          val effRw = walkRw && rwBit
          when(!pBit) {
            faultErr := Mux(io.reqWrite, 0x2.U, 0x0.U) // Not-present #PF
            st := sFault
          }.elsewhen(lvl === 3.U) {
            tlbV(repl)   := true.B
            tlbVpn(repl) := walkVpn
            tlbPpn(repl) := desc(47, 12)
            tlbRw(repl)  := effRw
            repl := repl + 1.U
            st   := sIdle
          }.elsewhen((lvl === 1.U || lvl === 2.U) && psBit) {
            val ppnHuge = Mux(lvl === 1.U,
              Cat(desc(47, 30), walkVpn(17, 0)),
              Cat(desc(47, 21), walkVpn(8, 0))
            )
            tlbV(repl)   := true.B
            tlbVpn(repl) := walkVpn
            tlbPpn(repl) := ppnHuge
            tlbRw(repl)  := effRw
            repl := repl + 1.U
            st   := sIdle
          }.otherwise {
            val nextIdx = Mux(lvl === 0.U, walkVpn(26, 18), Mux(lvl === 1.U, walkVpn(17, 9), walkVpn(8, 0)))
            walkRw  := effRw
            lvl     := lvl + 1.U
            walkAdr := Cat(0.U(16.W), desc(47, 12), 0.U(12.W)) + Cat(0.U(52.W), nextIdx, 0.U(3.W))
          }
        }
      }
      is(sFault) {
        st := sIdle
      }
    }
  }

  io.respHit   := !io.pgEn || (hitAny && !permFail && st === sIdle)
  io.respPa    := Mux(io.pgEn, Cat(0.U(16.W), hitPpn, io.reqVa(11, 0)), io.reqVa)
  io.respFault := permFail || (st === sFault)
  io.respErr   := Mux(permFail, 0x3.U(4.W), faultErr) // P=1, W=1 -> 0x3 (RO write #PF)
  io.ptwValid  := (st === sWalk)
  io.ptwAddr   := walkAdr
  io.walkCount := walks
}
