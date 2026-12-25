package xxcore.pipe

import chisel3._
import chisel3.util._
import xxcore.cfg.XxConfig

/// 5-stage pipelined x86-64 execution core (IF(16B window) -> ID(Predecode) -> EX/AGU -> MEM -> WB)
/// supporting REX/ModRM/SIB/RIP-relative addressing, ALU/Shift/LEA/MOVZX/MOVSX/CMOVcc/SETcc,
/// 4-cycle MUL/IMUL/DIV/IDIV, PUSH/POP/CALL/RET/JMP/Jcc/ENDBR64, CR0/CR2/CR3/CR4, WRMSR(LSTAR),
/// IRETQ, CLI/STI, INVLPG, LOCK XADD / RMW memory ops, and EX-evaluated dual-ALU lane (cfg.issueWidth >= 2).
class XxTilePipe(val cfg: XxConfig) extends Module {
  val io = IO(new Bundle {
    val resetVec    = Input(UInt(64.W))
    val runEn       = Input(Bool())
    val extIrq      = Input(Bool())
    val ifValid     = Output(Bool())
    val ifVa        = Output(UInt(64.W))
    val ifReady     = Input(Bool())
    val ifBytes     = Input(UInt(128.W)) // 16-byte pre-aligned fetch window at RIP
    val memValid    = Output(Bool())
    val memWrite    = Output(Bool())
    val memRmw      = Output(Bool())
    val memRmwOp    = Output(UInt(3.W))  // 0=none, 1=ADD/XADD, 2=SUB, 3=AND, 4=OR, 5=XOR
    val memVa       = Output(UInt(64.W))
    val memWdata    = Output(UInt(64.W))
    val memWstrb    = Output(UInt(8.W))
    val memReady    = Input(Bool())
    val memRdata    = Input(UInt(64.W))
    val memFault    = Input(Bool())
    val memErr      = Input(UInt(4.W))
    val pgEn        = Output(Bool())
    val wpEn        = Output(Bool())
    val cr3         = Output(UInt(64.W))
    val tlbi        = Output(Bool())
    val halted      = Output(Bool())
    val pcOut       = Output(UInt(64.W))
    val commitCount = Output(UInt(64.W))
    val dualCount   = Output(UInt(64.W))
    val trapCount   = Output(UInt(32.W))
    val raxOut      = Output(UInt(64.W))
  })

  // Architectural state (GPR 0..15: RAX=0,RCX=1,RDX=2,RBX=3,RSP=4,RBP=5,RSI=6,RDI=7,R8..R15)
  val rip    = RegInit(0x40080000L.U(64.W))
  val booted = RegInit(false.B)
  val halted = RegInit(false.B)
  val gpr    = RegInit(VecInit(Seq.fill(16)(0.U(64.W))))
  val fZf    = RegInit(false.B)
  val fSf    = RegInit(false.B)
  val fCf    = RegInit(false.B)
  val fOf    = RegInit(false.B)
  val fIf    = RegInit(false.B) // RFLAGS.IF (interrupt enable)
  val cr0    = RegInit(0x00000001L.U(64.W)) // PE=1, WP(bit16)=0, PG(bit31)=0
  val cr2    = RegInit(0.U(64.W))           // #PF faulting linear address
  val cr3    = RegInit(0.U(64.W))           // PML4 base PA
  val cr4    = RegInit(0x00000020L.U(64.W)) // PAE=1
  val lstar  = RegInit(0.U(64.W))           // Trap/IRQ handler entry (MSR 0xC0000082)
  val trapVecCode = RegInit(0.U(64.W))      // Last exception vector | (err << 32) readable via RDMSR 0xC0000083
  val savedRip = RegInit(0.U(64.W))
  val inTrap   = RegInit(false.B)

  val cmtCnt  = RegInit(0.U(64.W))
  val dualCnt = RegInit(0.U(64.W))
  val trapCnt = RegInit(0.U(32.W))

  // Pipeline registers (IF -> ID -> EX -> MEM -> WB)
  val idValid = RegInit(false.B)
  val idRip   = RegInit(0.U(64.W))
  val idBytes = RegInit(0x90.U(128.W))

  val exValid = RegInit(false.B)
  val exRip   = RegInit(0.U(64.W))
  val exBytes = RegInit(0x90.U(128.W))

  val memValidR  = RegInit(false.B)
  val memRipR    = RegInit(0.U(64.W))
  val memIsLd    = RegInit(false.B)
  val memIsSt    = RegInit(false.B)
  val memIsRmw   = RegInit(false.B)
  val memRmwOpR  = RegInit(0.U(3.W))
  val memIsRet   = RegInit(false.B)
  val memIsIret  = RegInit(false.B)
  val memSize    = RegInit(3.U(2.W)) // 0=8b, 1=16b, 2=32b, 3=64b
  val memSign    = RegInit(false.B)
  val memLdAlu   = RegInit(0.U(4.W)) // 0=MOV, 1=ADD, 2=SUB, 3=AND, 4=OR, 5=XOR, 6=CMP, 7=TEST, 8=IMUL
  val memLdOpA   = RegInit(0.U(64.W))
  val memLd64    = RegInit(true.B)
  val memLdSetF  = RegInit(false.B)
  val memAddrR   = RegInit(0.U(64.W))
  val memWdatR   = RegInit(0.U(64.W))
  val memWbEn    = RegInit(false.B)
  val memRdR     = RegInit(0.U(4.W))
  val memAluRes  = RegInit(0.U(64.W))
  val memWb2En   = RegInit(false.B)
  val memRd2R    = RegInit(0.U(4.W))
  val memVal2R   = RegInit(0.U(64.W))
  val memDualR   = RegInit(false.B)
  val memHaltR   = RegInit(false.B)

  val wbValidR   = RegInit(false.B)
  val wbEnR      = RegInit(false.B)
  val wbRdR      = RegInit(0.U(4.W))
  val wbDataR    = RegInit(0.U(64.W))
  val wb2EnR     = RegInit(false.B)
  val wbRd2R     = RegInit(0.U(4.W))
  val wbData2R   = RegInit(0.U(64.W))
  val wbDualR    = RegInit(false.B)

  val mdBusy = RegInit(false.B)
  val mdCnt  = RegInit(0.U(3.W))
  val mdRes1 = RegInit(0.U(64.W))
  val mdRes2 = RegInit(0.U(64.W))

  when(!booted && io.runEn) {
    rip := io.resetVec
    booted := true.B
  }

  val active = io.runEn && booted && !halted
  val tlbiPulse = WireDefault(false.B)
  io.tlbi := tlbiPulse

  def sext(v: UInt, w: Int): UInt = Cat(Fill(64 - w, v(w - 1)), v(w - 1, 0))

  def readGpr(idx: UInt): UInt = {
    val base = gpr(idx)
    val fromWb = Mux(wbValidR && wbEnR && wbRdR === idx, wbDataR,
                 Mux(wbValidR && wb2EnR && wbRd2R === idx, wbData2R, base))
    val fromMem = Mux(memValidR && !memIsLd && !memIsRmw && memWbEn && memRdR === idx, memAluRes,
                  Mux(memValidR && memWb2En && memRd2R === idx, memVal2R, fromWb))
    fromMem
  }

  // ---- MEM stage handshake & load-ALU completion ----
  val memNeedBus  = memValidR && (memIsLd || memIsSt || memIsRmw)
  val memByteOff  = memAddrR(2, 0)
  val memBaseStrb = MuxLookup(memSize, 0xFF.U(8.W))(Seq(0.U -> 0x01.U, 1.U -> 0x03.U, 2.U -> 0x0F.U, 3.U -> 0xFF.U))
  io.memValid := memNeedBus
  io.memWrite := memValidR && (memIsSt || memIsRmw)
  io.memRmw   := memValidR && memIsRmw
  io.memRmwOp := memRmwOpR
  io.memVa    := memAddrR
  io.memWdata := memWdatR << (memByteOff << 3)
  io.memWstrb := (memBaseStrb << memByteOff)(7, 0)

  val memFaultTake = memNeedBus && io.memFault
  val memStall     = memNeedBus && !io.memReady && !io.memFault

  val shiftedRd = io.memRdata >> (memByteOff << 3)
  val ldVal = MuxLookup(memSize, shiftedRd)(Seq(
    0.U -> Mux(memSign, sext(shiftedRd(7, 0), 8), Cat(0.U(56.W), shiftedRd(7, 0))),
    1.U -> Mux(memSign, sext(shiftedRd(15, 0), 16), Cat(0.U(48.W), shiftedRd(15, 0))),
    2.U -> Mux(memSign, sext(shiftedRd(31, 0), 32), Cat(0.U(32.W), shiftedRd(31, 0))),
    3.U -> shiftedRd
  ))
  val ldAluA = Mux(memLd64, memLdOpA, Cat(0.U(32.W), memLdOpA(31, 0)))
  val ldAluB = Mux(memLd64, ldVal, Cat(0.U(32.W), ldVal(31, 0)))
  val ldSum65 = ldAluA +& ldAluB
  val ldSub65 = ldAluA +& (~ldAluB) + 1.U
  val ldRsub65 = ldAluB +& (~ldAluA) + 1.U
  val ldAluRaw = MuxLookup(memLdAlu, ldVal)(Seq(
    0.U -> ldVal,
    1.U -> ldSum65(63, 0),
    2.U -> ldSub65(63, 0),
    3.U -> (ldAluA & ldAluB),
    4.U -> (ldAluA | ldAluB),
    5.U -> (ldAluA ^ ldAluB),
    6.U -> ldSub65(63, 0),
    7.U -> (ldAluA & ldAluB),
    8.U -> (ldAluA * ldAluB)(63, 0),
    9.U -> ldRsub65(63, 0)
  ))
  val ldFinal = Mux(memLdAlu === 0.U, ldVal, Mux(memLd64, ldAluRaw, Cat(0.U(32.W), ldAluRaw(31, 0))))
  val memRetTake  = memValidR && memIsRet && !memStall && !memFaultTake
  val memIretTake = memValidR && memIsIret && !memStall && !memFaultTake

  // ---- Shared x86-64 Predecode Helper ----
  def bAt(buf: UInt, off: UInt): UInt = (buf >> (off << 3))(7, 0)
  def u16At(buf: UInt, off: UInt): UInt = (buf >> (off << 3))(15, 0)
  def u32At(buf: UInt, off: UInt): UInt = (buf >> (off << 3))(31, 0)
  def u64At(buf: UInt, off: UInt): UInt = (buf >> (off << 3))(63, 0)

  // Decode instruction in EX stage
  val p0 = exBytes(7, 0)
  val isEndbr64 = exBytes(31, 0) === 0xFA1E0FF3L.U(32.W)
  val hasLock   = (p0 === 0xF0.U)
  val has66     = (p0 === 0x66.U)
  val hasF3     = (p0 === 0xF3.U) && !isEndbr64
  val hasF2     = (p0 === 0xF2.U)
  val legLen    = Mux(hasLock || has66 || hasF3 || hasF2, 1.U(4.W), 0.U(4.W))
  val bAfterLeg = bAt(exBytes, legLen)
  val hasRex    = (bAfterLeg(7, 4) === 4.U) && !isEndbr64
  val rexByte   = Mux(hasRex, bAfterLeg, 0.U(8.W))
  val rexW      = rexByte(3)
  val rexR      = rexByte(2)
  val rexX      = rexByte(1)
  val rexB      = rexByte(0)
  val opOff     = legLen + Mux(hasRex, 1.U(4.W), 0.U(4.W))
  val op0       = bAt(exBytes, opOff)
  val is0F      = (op0 === 0x0F.U)
  val op1       = bAt(exBytes, opOff + 1.U)
  val modrmOff  = opOff + Mux(is0F, 2.U(4.W), 1.U(4.W))
  val modrm     = bAt(exBytes, modrmOff)
  val modF      = modrm(7, 6)
  val regF      = Cat(rexR, modrm(5, 3))
  val rm3       = modrm(2, 0)
  val rmF       = Cat(rexB, rm3)
  val isMemRm   = modF =/= 3.U
  val hasSib    = isMemRm && (rm3 === 4.U)
  val sib       = bAt(exBytes, modrmOff + 1.U)
  val sibScale  = sib(7, 6)
  val sibIdx    = Cat(rexX, sib(5, 3))
  val sibBase3  = sib(2, 0)
  val sibBase   = Cat(rexB, sibBase3)
  val isRipRel  = (modF === 0.U) && (rm3 === 5.U)
  val sibDisp32 = hasSib && (modF === 0.U) && (sibBase3 === 5.U)
  val dispOff   = modrmOff + 1.U + Mux(hasSib, 1.U(4.W), 0.U(4.W))
  val dispLen   = Mux(!isMemRm, 0.U(4.W), Mux(modF === 1.U, 1.U(4.W), Mux(modF === 2.U || isRipRel || sibDisp32, 4.U(4.W), 0.U(4.W))))
  val dispVal   = Mux(dispLen === 1.U, sext(bAt(exBytes, dispOff), 8),
                  Mux(dispLen === 4.U, sext(u32At(exBytes, dispOff), 32), 0.U(64.W)))
  val immOff    = dispOff + dispLen
  val imm8Val   = sext(bAt(exBytes, immOff), 8)
  val imm32Val  = sext(u32At(exBytes, immOff), 32)
  val imm32Z    = Cat(0.U(32.W), u32At(exBytes, immOff))

  // Compute ModRM+SIB effective address (uses exIlen for RIP-relative!)
  val exIlen    = WireDefault(1.U(4.W))
  val nextRipEx = exRip + exIlen
  val baseVal   = Mux(isRipRel, nextRipEx,
                  Mux(hasSib, Mux(sibDisp32, 0.U(64.W), readGpr(sibBase)), readGpr(rmF)))
  val idxVal    = Mux(hasSib && sibIdx =/= 4.U, readGpr(sibIdx) << sibScale, 0.U(64.W))
  val modrmEa   = baseVal + idxVal + dispVal

  val is64Op = rexW
  def maskOp(v: UInt): UInt = Mux(is64Op, v, Cat(0.U(32.W), v(31, 0)))

  def evalCc(cc: UInt): Bool = {
    val base = MuxLookup(cc(3, 1), false.B)(Seq(
      0.U -> fOf,                  // O/NO
      1.U -> fCf,                  // B/AE
      2.U -> fZf,                  // E/NE
      3.U -> (fCf || fZf),         // BE/A
      4.U -> fSf,                  // S/NS
      5.U -> false.B,              // P/NP
      6.U -> (fSf =/= fOf),        // L/GE
      7.U -> (fZf || (fSf =/= fOf))// LE/G
    ))
    Mux(cc(0), !base, base)
  }

  // Condition-flag computation helpers
  def addFlags(a: UInt, b: UInt, w64: Bool): (UInt, Bool, Bool, Bool, Bool) = {
    val aOp = Mux(w64, a, Cat(0.U(32.W), a(31, 0)))
    val bOp = Mux(w64, b, Cat(0.U(32.W), b(31, 0)))
    val s65 = aOp +& bOp
    val res = Mux(w64, s65(63, 0), Cat(0.U(32.W), s65(31, 0)))
    val msb = Mux(w64, res(63), res(31))
    val aS  = Mux(w64, aOp(63), aOp(31)); val bS = Mux(w64, bOp(63), bOp(31))
    val cf  = Mux(w64, s65(64), (aOp(31, 0) +& bOp(31, 0))(32))
    val of  = (aS === bS) && (msb =/= aS)
    (res, res === 0.U, msb, cf, of)
  }
  def subFlags(a: UInt, b: UInt, w64: Bool): (UInt, Bool, Bool, Bool, Bool) = {
    val aOp = Mux(w64, a, Cat(0.U(32.W), a(31, 0)))
    val bOp = Mux(w64, b, Cat(0.U(32.W), b(31, 0)))
    val d65 = aOp +& (~bOp) + 1.U
    val res = Mux(w64, d65(63, 0), Cat(0.U(32.W), d65(31, 0)))
    val msb = Mux(w64, res(63), res(31))
    val aS  = Mux(w64, aOp(63), aOp(31)); val bS = Mux(w64, bOp(63), bOp(31))
    val cf  = Mux(w64, aOp < bOp, aOp(31, 0) < bOp(31, 0))
    val of  = (aS =/= bS) && (msb =/= aS)
    (res, res === 0.U, msb, cf, of)
  }

  val exWbEn     = WireDefault(false.B)
  val exWbRd     = WireDefault(0.U(4.W))
  val exWbVal    = WireDefault(0.U(64.W))
  val exWb2En    = WireDefault(false.B)
  val exWb2Rd    = WireDefault(0.U(4.W))
  val exWb2Val   = WireDefault(0.U(64.W))
  val exSetF     = WireDefault(false.B)
  val exNewZf    = WireDefault(fZf)
  val exNewSf    = WireDefault(fSf)
  val exNewCf    = WireDefault(fCf)
  val exNewOf    = WireDefault(fOf)
  val exIsLd     = WireDefault(false.B)
  val exIsSt     = WireDefault(false.B)
  val exIsRmw    = WireDefault(false.B)
  val exRmwOp    = WireDefault(0.U(3.W))
  val exIsRet    = WireDefault(false.B)
  val exIsIret   = WireDefault(false.B)
  val exMemSz    = WireDefault(Mux(is64Op, 3.U(2.W), 2.U(2.W)))
  val exMemSgn   = WireDefault(false.B)
  val exLdAlu    = WireDefault(0.U(4.W))
  val exLdOpA    = WireDefault(0.U(64.W))
  val exLdSetF   = WireDefault(false.B)
  val exMemAdr   = WireDefault(0.U(64.W))
  val exMemWdat  = WireDefault(0.U(64.W))
  val exIsBr     = WireDefault(false.B)
  val exBrTaken  = WireDefault(false.B)
  val exBrTgt    = WireDefault(exRip + 1.U)
  val exDoHalt   = WireDefault(false.B)
  val exIsMulDiv = WireDefault(false.B)
  val exMdVal1   = WireDefault(0.U(64.W))
  val exMdVal2   = WireDefault(0.U(64.W))
  val exMdTwoWb  = WireDefault(false.B)
  val exSysFlush = WireDefault(false.B)

  val regV = readGpr(regF)
  val rmV  = readGpr(rmF)
  val rspV = readGpr(4.U)
  val raxV = readGpr(0.U)
  val rcxV = readGpr(1.U)
  val rdxV = readGpr(2.U)

  when(exValid) {
    // 1. Special / System / ENDBR64 / NOP / HLT / CLI / STI / RET / IRETQ / CDQ / CQO
    when(isEndbr64) {
      exIlen := 4.U
    }.elsewhen(!is0F && op0 === 0x90.U) {
      exIlen := opOff + 1.U
    }.elsewhen(is0F && op1 === 0x1F.U) {
      exIlen := immOff // Multi-byte NOP
    }.elsewhen(!is0F && op0 === 0xF4.U) {
      exIlen := opOff + 1.U; exDoHalt := true.B
    }.elsewhen(!is0F && op0 === 0xFA.U) {
      exIlen := opOff + 1.U; when(!memStall && !mdBusy) { fIf := false.B } // CLI
    }.elsewhen(!is0F && op0 === 0xFB.U) {
      exIlen := opOff + 1.U; when(!memStall && !mdBusy) { fIf := true.B }  // STI
    }.elsewhen(!is0F && op0 === 0xC3.U) {
      exIlen := opOff + 1.U; exIsLd := true.B; exIsRet := true.B; exMemSz := 3.U
      exMemAdr := rspV; exWb2En := true.B; exWb2Rd := 4.U; exWb2Val := rspV + 8.U // RET
    }.elsewhen(!is0F && op0 === 0xCF.U) {
      exIlen := opOff + 1.U; exIsIret := true.B // IRETQ (returns to savedRip, clears inTrap)
    }.elsewhen(!is0F && op0 === 0x99.U) {
      exIlen := opOff + 1.U; exWbEn := true.B; exWbRd := 2.U
      exWbVal := Mux(is64Op, Fill(64, raxV(63)), Cat(0.U(32.W), Fill(32, raxV(31)))) // CQO / CDQ
    // 2. Two-byte system: MOV CRn (0F 20 / 0F 22), WRMSR (0F 30), RDMSR (0F 32), INVLPG (0F 01 /7)
    }.elsewhen(is0F && op1 === 0x20.U) {
      exIlen := modrmOff + 1.U; exWbEn := true.B; exWbRd := rmF
      exWbVal := MuxLookup(modrm(5, 3), 0.U(64.W))(Seq(0.U -> cr0, 2.U -> cr2, 3.U -> cr3, 4.U -> cr4))
    }.elsewhen(is0F && op1 === 0x22.U) {
      exIlen := modrmOff + 1.U
      when(!memStall && !mdBusy) {
        switch(modrm(5, 3)) {
          is(0.U) { cr0 := rmV; exSysFlush := true.B }
          is(2.U) { cr2 := rmV }
          is(3.U) { cr3 := rmV; tlbiPulse := true.B; exSysFlush := true.B }
          is(4.U) { cr4 := rmV }
        }
      }
    }.elsewhen(is0F && op1 === 0x30.U) {
      // WRMSR (ECX=0xC0000082 -> LSTAR trap entry)
      exIlen := opOff + 2.U
      when(!memStall && !mdBusy && rcxV(31, 0) === 0xC0000082L.U(32.W)) {
        lstar := Cat(rdxV(31, 0), raxV(31, 0))
      }
    }.elsewhen(is0F && op1 === 0x32.U) {
      // RDMSR (ECX=0xC0000083 -> trapVecCode into EDX:EAX)
      exIlen := opOff + 2.U
      exWbEn := true.B; exWbRd := 0.U; exWbVal := Cat(0.U(32.W), trapVecCode(31, 0))
      exWb2En := true.B; exWb2Rd := 2.U; exWb2Val := Cat(0.U(32.W), trapVecCode(63, 32))
    }.elsewhen(is0F && op1 === 0x01.U && modrm(5, 3) === 7.U) {
      exIlen := immOff; tlbiPulse := !memStall && !mdBusy; exSysFlush := true.B // INVLPG
    // 3. PUSH / POP r64 (50..5F)
    }.elsewhen(!is0F && op0(7, 3) === "b01010".U) {
      val rIdx = Cat(rexB, op0(2, 0))
      exIlen := opOff + 1.U; exIsSt := true.B; exMemSz := 3.U
      exMemAdr := rspV - 8.U; exMemWdat := readGpr(rIdx)
      exWb2En := true.B; exWb2Rd := 4.U; exWb2Val := rspV - 8.U
    }.elsewhen(!is0F && op0(7, 3) === "b01011".U) {
      val rIdx = Cat(rexB, op0(2, 0))
      exIlen := opOff + 1.U; exIsLd := true.B; exMemSz := 3.U; exMemAdr := rspV
      exWbEn := true.B; exWbRd := rIdx
      exWb2En := true.B; exWb2Rd := 4.U; exWb2Val := rspV + 8.U
    // 4. MOV r, imm (B8..BF)
    }.elsewhen(!is0F && op0(7, 3) === "b10111".U) {
      val rIdx = Cat(rexB, op0(2, 0))
      exWbEn := true.B; exWbRd := rIdx
      when(is64Op) {
        exIlen := opOff + 9.U; exWbVal := u64At(exBytes, opOff + 1.U)
      }.otherwise {
        exIlen := opOff + 5.U; exWbVal := Cat(0.U(32.W), u32At(exBytes, opOff + 1.U))
      }
    // 5. CALL rel32 (E8), JMP rel32 (E9), JMP rel8 (EB), Jcc rel8 (70..7F), Jcc rel32 (0F 80..8F)
    }.elsewhen(!is0F && op0 === 0xE8.U) {
      exIlen := opOff + 5.U
      exIsSt := true.B; exMemSz := 3.U; exMemAdr := rspV - 8.U; exMemWdat := exRip + exIlen
      exWb2En := true.B; exWb2Rd := 4.U; exWb2Val := rspV - 8.U
      exIsBr := true.B; exBrTaken := true.B; exBrTgt := exRip + exIlen + sext(u32At(exBytes, opOff + 1.U), 32)
    }.elsewhen(!is0F && op0 === 0xE9.U) {
      exIlen := opOff + 5.U; exIsBr := true.B; exBrTaken := true.B
      exBrTgt := exRip + exIlen + sext(u32At(exBytes, opOff + 1.U), 32)
    }.elsewhen(!is0F && op0 === 0xEB.U) {
      exIlen := opOff + 2.U; exIsBr := true.B; exBrTaken := true.B
      exBrTgt := exRip + exIlen + sext(bAt(exBytes, opOff + 1.U), 8)
    }.elsewhen(!is0F && op0(7, 4) === 7.U) {
      exIlen := opOff + 2.U; exIsBr := true.B; exBrTaken := evalCc(op0(3, 0))
      exBrTgt := exRip + exIlen + sext(bAt(exBytes, opOff + 1.U), 8)
    }.elsewhen(is0F && op1(7, 4) === 8.U) {
      exIlen := opOff + 6.U; exIsBr := true.B; exBrTaken := evalCc(op1(3, 0))
      exBrTgt := exRip + exIlen + sext(u32At(exBytes, opOff + 2.U), 32)
    // 6. LEA r, m (8D)
    }.elsewhen(!is0F && op0 === 0x8D.U) {
      exIlen := immOff; exWbEn := true.B; exWbRd := regF; exWbVal := maskOp(modrmEa)
    // 7. MOV r/m, r (89/88) & MOV r, r/m (8B/8A) & MOV r/m, imm (C7/C6)
    }.elsewhen(!is0F && (op0 === 0x89.U || op0 === 0x88.U)) {
      exIlen := immOff
      val sz = Mux(op0 === 0x88.U, 0.U(2.W), Mux(has66, 1.U(2.W), Mux(is64Op, 3.U(2.W), 2.U(2.W))))
      when(isMemRm) {
        exIsSt := true.B; exMemSz := sz; exMemAdr := modrmEa; exMemWdat := regV
      }.otherwise {
        exWbEn := true.B; exWbRd := rmF; exWbVal := Mux(op0 === 0x88.U, Cat(rmV(63, 8), regV(7, 0)), maskOp(regV))
      }
    }.elsewhen(!is0F && (op0 === 0x8B.U || op0 === 0x8A.U)) {
      exIlen := immOff
      val sz = Mux(op0 === 0x8A.U, 0.U(2.W), Mux(has66, 1.U(2.W), Mux(is64Op, 3.U(2.W), 2.U(2.W))))
      when(isMemRm) {
        exIsLd := true.B; exMemSz := sz; exMemAdr := modrmEa; exWbEn := true.B; exWbRd := regF
      }.otherwise {
        exWbEn := true.B; exWbRd := regF; exWbVal := Mux(op0 === 0x8A.U, Cat(regV(63, 8), rmV(7, 0)), maskOp(rmV))
      }
    }.elsewhen(!is0F && op0 === 0xC7.U) {
      exIlen := immOff + 4.U
      val v = Mux(is64Op, imm32Val, imm32Z)
      when(isMemRm) {
        exIsSt := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa; exMemWdat := v
      }.otherwise {
        exWbEn := true.B; exWbRd := rmF; exWbVal := v
      }
    }.elsewhen(!is0F && op0 === 0xC6.U) {
      exIlen := immOff + 1.U
      val b8 = bAt(exBytes, immOff)
      when(isMemRm) {
        exIsSt := true.B; exMemSz := 0.U; exMemAdr := modrmEa; exMemWdat := b8
      }.otherwise {
        exWbEn := true.B; exWbRd := rmF; exWbVal := Cat(rmV(63, 8), b8)
      }
    // 8. MOVZX / MOVSX / MOVSXD (0F B6, 0F B7, 0F BE, 0F BF, 63)
    }.elsewhen(is0F && (op1 === 0xB6.U || op1 === 0xB7.U || op1 === 0xBE.U || op1 === 0xBF.U)) {
      exIlen := immOff
      val sz = Mux(op1 === 0xB6.U || op1 === 0xBE.U, 0.U(2.W), 1.U(2.W))
      val sg = (op1 === 0xBE.U || op1 === 0xBF.U)
      when(isMemRm) {
        exIsLd := true.B; exMemSz := sz; exMemSgn := sg; exMemAdr := modrmEa; exWbEn := true.B; exWbRd := regF
      }.otherwise {
        exWbEn := true.B; exWbRd := regF
        val raw = Mux(sz === 0.U, Mux(sg, sext(rmV(7, 0), 8), Cat(0.U(56.W), rmV(7, 0))),
                                  Mux(sg, sext(rmV(15, 0), 16), Cat(0.U(48.W), rmV(15, 0))))
        exWbVal := maskOp(raw)
      }
    }.elsewhen(!is0F && op0 === 0x63.U) {
      exIlen := immOff
      when(isMemRm) {
        exIsLd := true.B; exMemSz := 2.U; exMemSgn := true.B; exMemAdr := modrmEa; exWbEn := true.B; exWbRd := regF
      }.otherwise {
        exWbEn := true.B; exWbRd := regF; exWbVal := sext(rmV(31, 0), 32)
      }
    // 9. LOCK XADD r/m, r (0F C1) -> atomic RMW returning old value in regF!
    }.elsewhen(is0F && op1 === 0xC1.U) {
      exIlen := immOff
      when(isMemRm) {
        exIsRmw := true.B; exRmwOp := 1.U; exMemSz := Mux(is64Op, 3.U, 2.U)
        exMemAdr := modrmEa; exMemWdat := regV
        exWbEn := true.B; exWbRd := regF
      }.otherwise {
        val (res, z, s, c, o) = addFlags(rmV, regV, is64Op)
        exWbEn := true.B; exWbRd := rmF; exWbVal := res
        exWb2En := true.B; exWb2Rd := regF; exWb2Val := maskOp(rmV)
        exSetF := true.B; exNewZf := z; exNewSf := s; exNewCf := c; exNewOf := o
      }
    // 10. Core ALU r/m, r (01 ADD, 09 OR, 21 AND, 29 SUB, 31 XOR, 39 CMP, 85 TEST)
    }.elsewhen(!is0F && (op0 === 0x01.U || op0 === 0x09.U || op0 === 0x21.U ||
                         op0 === 0x29.U || op0 === 0x31.U || op0 === 0x39.U || op0 === 0x85.U)) {
      exIlen := immOff
      when(isMemRm) {
        when(op0 === 0x39.U || op0 === 0x85.U) {
          exIsLd := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa
          exLdAlu := Mux(op0 === 0x39.U, 6.U, 7.U); exLdOpA := regV; exLdSetF := true.B
        }.otherwise {
          exIsRmw := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa; exMemWdat := regV
          exRmwOp := MuxLookup(op0, 1.U)(Seq(0x01.U -> 1.U, 0x29.U -> 2.U, 0x21.U -> 3.U, 0x09.U -> 4.U, 0x31.U -> 5.U))
        }
      }.otherwise {
        val (addR, addZ, addS, addC, addO) = addFlags(rmV, regV, is64Op)
        val (subR, subZ, subS, subC, subO) = subFlags(rmV, regV, is64Op)
        val logR = maskOp(Mux(op0 === 0x09.U, rmV | regV, Mux(op0 === 0x31.U, rmV ^ regV, rmV & regV)))
        val isAdd = op0 === 0x01.U; val isSub = op0 === 0x29.U || op0 === 0x39.U
        val res = Mux(isAdd, addR, Mux(isSub, subR, logR))
        exWbEn := (op0 =/= 0x39.U && op0 =/= 0x85.U); exWbRd := rmF; exWbVal := res
        exSetF := true.B
        exNewZf := Mux(isAdd, addZ, Mux(isSub, subZ, res === 0.U))
        exNewSf := Mux(isAdd, addS, Mux(isSub, subS, Mux(is64Op, res(63), res(31))))
        exNewCf := Mux(isAdd, addC, Mux(isSub, subC, false.B))
        exNewOf := Mux(isAdd, addO, Mux(isSub, subO, false.B))
      }
    // 11. Core ALU r, r/m (03 ADD, 0B OR, 23 AND, 2B SUB, 33 XOR, 3B CMP)
    }.elsewhen(!is0F && (op0 === 0x03.U || op0 === 0x0B.U || op0 === 0x23.U ||
                         op0 === 0x2B.U || op0 === 0x33.U || op0 === 0x3B.U)) {
      exIlen := immOff
      when(isMemRm) {
        exIsLd := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa
        exWbEn := (op0 =/= 0x3B.U); exWbRd := regF
        exLdOpA := regV; exLdSetF := true.B
        exLdAlu := MuxLookup(op0, 1.U)(Seq(0x03.U -> 1.U, 0x2B.U -> 2.U, 0x23.U -> 3.U, 0x0B.U -> 4.U, 0x33.U -> 5.U, 0x3B.U -> 6.U))
      }.otherwise {
        val (addR, addZ, addS, addC, addO) = addFlags(regV, rmV, is64Op)
        val (subR, subZ, subS, subC, subO) = subFlags(regV, rmV, is64Op)
        val logR = maskOp(Mux(op0 === 0x0B.U, regV | rmV, Mux(op0 === 0x33.U, regV ^ rmV, regV & rmV)))
        val isAdd = op0 === 0x03.U; val isSub = op0 === 0x2B.U || op0 === 0x3B.U
        val res = Mux(isAdd, addR, Mux(isSub, subR, logR))
        exWbEn := (op0 =/= 0x3B.U); exWbRd := regF; exWbVal := res
        exSetF := true.B
        exNewZf := Mux(isAdd, addZ, Mux(isSub, subZ, res === 0.U))
        exNewSf := Mux(isAdd, addS, Mux(isSub, subS, Mux(is64Op, res(63), res(31))))
        exNewCf := Mux(isAdd, addC, Mux(isSub, subC, false.B))
        exNewOf := Mux(isAdd, addO, Mux(isSub, subO, false.B))
      }
    // 12. Immediate ALU (81 /r imm32, 83 /r imm8) & RAX imm32 (05/0D/25/2D/35/3D/A9)
    }.elsewhen(!is0F && (op0 === 0x81.U || op0 === 0x83.U)) {
      val imm = Mux(op0 === 0x83.U, imm8Val, imm32Val)
      exIlen := immOff + Mux(op0 === 0x83.U, 1.U(4.W), 4.U(4.W))
      val subOp = modrm(5, 3) // 0=ADD,1=OR,4=AND,5=SUB,6=XOR,7=CMP
      when(isMemRm) {
        when(subOp === 7.U) {
          exIsLd := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa
          exLdAlu := 9.U; exLdOpA := imm; exLdSetF := true.B
        }.otherwise {
          exIsRmw := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa; exMemWdat := imm
          exRmwOp := MuxLookup(subOp, 1.U)(Seq(0.U -> 1.U, 5.U -> 2.U, 4.U -> 3.U, 1.U -> 4.U, 6.U -> 5.U))
        }
      }.otherwise {
        val (addR, addZ, addS, addC, addO) = addFlags(rmV, imm, is64Op)
        val (subR, subZ, subS, subC, subO) = subFlags(rmV, imm, is64Op)
        val logR = maskOp(Mux(subOp === 1.U, rmV | imm, Mux(subOp === 6.U, rmV ^ imm, rmV & imm)))
        val isAdd = subOp === 0.U; val isSub = subOp === 5.U || subOp === 7.U
        val res = Mux(isAdd, addR, Mux(isSub, subR, logR))
        exWbEn := (subOp =/= 7.U); exWbRd := rmF; exWbVal := res
        exSetF := true.B
        exNewZf := Mux(isAdd, addZ, Mux(isSub, subZ, res === 0.U))
        exNewSf := Mux(isAdd, addS, Mux(isSub, subS, Mux(is64Op, res(63), res(31))))
        exNewCf := Mux(isAdd, addC, Mux(isSub, subC, false.B))
        exNewOf := Mux(isAdd, addO, Mux(isSub, subO, false.B))
      }
    }.elsewhen(!is0F && (op0 === 0x05.U || op0 === 0x0D.U || op0 === 0x25.U ||
                         op0 === 0x2D.U || op0 === 0x35.U || op0 === 0x3D.U || op0 === 0xA9.U)) {
      exIlen := opOff + 5.U
      val imm = sext(u32At(exBytes, opOff + 1.U), 32)
      val (addR, addZ, addS, addC, addO) = addFlags(raxV, imm, is64Op)
      val (subR, subZ, subS, subC, subO) = subFlags(raxV, imm, is64Op)
      val logR = maskOp(Mux(op0 === 0x0D.U, raxV | imm, Mux(op0 === 0x35.U, raxV ^ imm, raxV & imm)))
      val isAdd = op0 === 0x05.U; val isSub = op0 === 0x2D.U || op0 === 0x3D.U
      val res = Mux(isAdd, addR, Mux(isSub, subR, logR))
      exWbEn := (op0 =/= 0x3D.U && op0 =/= 0xA9.U); exWbRd := 0.U; exWbVal := res
      exSetF := true.B
      exNewZf := Mux(isAdd, addZ, Mux(isSub, subZ, res === 0.U))
      exNewSf := Mux(isAdd, addS, Mux(isSub, subS, Mux(is64Op, res(63), res(31))))
      exNewCf := Mux(isAdd, addC, Mux(isSub, subC, false.B))
      exNewOf := Mux(isAdd, addO, Mux(isSub, subO, false.B))
    // 13. Shifts (C1 imm8, D1 by 1, D3 by CL)
    }.elsewhen(!is0F && (op0 === 0xC1.U || op0 === 0xD1.U || op0 === 0xD3.U)) {
      exIlen := immOff + Mux(op0 === 0xC1.U, 1.U(4.W), 0.U(4.W))
      val cntRaw = Mux(op0 === 0xC1.U, bAt(exBytes, immOff), Mux(op0 === 0xD1.U, 1.U(8.W), rcxV(7, 0)))
      val cnt = Mux(is64Op, cntRaw(5, 0), Cat(0.U(1.W), cntRaw(4, 0)))
      val a = maskOp(rmV)
      val subOp = modrm(5, 3) // 4=SHL, 5=SHR, 7=SAR
      val res = maskOp(Mux(subOp === 4.U, a << cnt,
                       Mux(subOp === 5.U, a >> cnt,
                       Mux(is64Op, (a.asSInt >> cnt).asUInt, Cat(0.U(32.W), (a(31, 0).asSInt >> cnt(4, 0)).asUInt)))))
      exWbEn := true.B; exWbRd := rmF; exWbVal := res
      when(cnt =/= 0.U) {
        exSetF := true.B; exNewZf := res === 0.U; exNewSf := Mux(is64Op, res(63), res(31))
      }
    // 14. IMUL (0F AF, 69 imm32, 6B imm8)
    }.elsewhen((is0F && op1 === 0xAF.U) || (!is0F && (op0 === 0x69.U || op0 === 0x6B.U))) {
      exIlen := immOff + Mux(is0F, 0.U(4.W), Mux(op0 === 0x6B.U, 1.U(4.W), 4.U(4.W)))
      val bOp = Mux(is0F, rmV, Mux(op0 === 0x6B.U, imm8Val, imm32Val))
      val aOp = Mux(is0F, regV, rmV)
      when(isMemRm && is0F) {
        exIsLd := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa
        exWbEn := true.B; exWbRd := regF; exLdAlu := 8.U; exLdOpA := regV
      }.otherwise {
        exIsMulDiv := true.B; exWbEn := true.B; exWbRd := regF
        exMdVal1 := maskOp((aOp * bOp)(63, 0)); exWbVal := exMdVal1
      }
    // 15. Unary F7 (/0 TEST imm32, /2 NOT, /3 NEG, /4 MUL, /5 IMUL, /6 DIV, /7 IDIV)
    }.elsewhen(!is0F && op0 === 0xF7.U) {
      val subOp = modrm(5, 3)
      exIlen := immOff + Mux(subOp === 0.U, 4.U(4.W), 0.U(4.W))
      when(subOp === 0.U) {
        val r = maskOp(rmV & imm32Val)
        exSetF := true.B; exNewZf := r === 0.U; exNewSf := Mux(is64Op, r(63), r(31)); exNewCf := false.B; exNewOf := false.B
      }.elsewhen(subOp === 2.U) {
        exWbEn := true.B; exWbRd := rmF; exWbVal := maskOp(~rmV)
      }.elsewhen(subOp === 3.U) {
        val (r, z, s, c, o) = subFlags(0.U(64.W), rmV, is64Op)
        exWbEn := true.B; exWbRd := rmF; exWbVal := r
        exSetF := true.B; exNewZf := z; exNewSf := s; exNewCf := c; exNewOf := o
      }.elsewhen(subOp >= 4.U) {
        // 4-cycle MUL/IMUL/DIV/IDIV writing RAX (quot/lo) & RDX (rem/hi)
        exIsMulDiv := true.B; exMdTwoWb := true.B
        exWbEn := true.B; exWbRd := 0.U; exWb2En := true.B; exWb2Rd := 2.U
        val prodU = raxV * rmV
        val prodS = (raxV.asSInt * rmV.asSInt).asUInt
        val p32U  = raxV(31, 0) * rmV(31, 0)
        val p32S  = (raxV(31, 0).asSInt * rmV(31, 0).asSInt).asUInt
        val d64   = Mux(rmV === 0.U, 1.U(64.W), rmV)
        val d32   = Mux(rmV(31, 0) === 0.U, 1.U(32.W), rmV(31, 0))
        val q64U  = raxV / d64; val r64U = raxV % d64
        val q64S  = (raxV.asSInt / d64.asSInt).asUInt; val r64S = (raxV.asSInt % d64.asSInt).asUInt
        val q32U  = raxV(31, 0) / d32; val r32U = raxV(31, 0) % d32
        val q32S  = (raxV(31, 0).asSInt / d32.asSInt).asUInt(31, 0); val r32S = (raxV(31, 0).asSInt % d32.asSInt).asUInt(31, 0)
        exMdVal1 := Mux(subOp === 4.U, Mux(is64Op, prodU(63, 0), Cat(0.U(32.W), p32U(31, 0))),
                    Mux(subOp === 5.U, Mux(is64Op, prodS(63, 0), Cat(0.U(32.W), p32S(31, 0))),
                    Mux(subOp === 6.U, Mux(is64Op, q64U, Cat(0.U(32.W), q32U)),
                                       Mux(is64Op, q64S, Cat(0.U(32.W), q32S)))))
        exMdVal2 := Mux(subOp === 4.U, Mux(is64Op, prodU(127, 64), Cat(0.U(32.W), p32U(63, 32))),
                    Mux(subOp === 5.U, Mux(is64Op, prodS(127, 64), Cat(0.U(32.W), p32S(63, 32))),
                    Mux(subOp === 6.U, Mux(is64Op, r64U, Cat(0.U(32.W), r32U)),
                                       Mux(is64Op, r64S, Cat(0.U(32.W), r32S)))))
        exWbVal := exMdVal1; exWb2Val := exMdVal2
      }
    // 16. FF (/0 INC, /1 DEC, /2 CALL r/m, /4 JMP r/m, /6 PUSH r/m)
    }.elsewhen(!is0F && op0 === 0xFF.U) {
      exIlen := immOff
      val subOp = modrm(5, 3)
      when(subOp === 0.U || subOp === 1.U) {
        when(isMemRm) {
          exIsRmw := true.B; exRmwOp := Mux(subOp === 0.U, 1.U, 2.U)
          exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa; exMemWdat := 1.U
        }.otherwise {
          val (aR, aZ, aS, _, aO) = addFlags(rmV, 1.U, is64Op)
          val (sR, sZ, sS, _, sO) = subFlags(rmV, 1.U, is64Op)
          val isInc = subOp === 0.U
          exWbEn := true.B; exWbRd := rmF; exWbVal := Mux(isInc, aR, sR)
          exSetF := true.B
          exNewZf := Mux(isInc, aZ, sZ); exNewSf := Mux(isInc, aS, sS); exNewOf := Mux(isInc, aO, sO)
        }
      }.elsewhen(subOp === 2.U) {
        exIsSt := true.B; exMemSz := 3.U; exMemAdr := rspV - 8.U; exMemWdat := exRip + exIlen
        exWb2En := true.B; exWb2Rd := 4.U; exWb2Val := rspV - 8.U
        exIsBr := true.B; exBrTaken := true.B; exBrTgt := rmV
      }.elsewhen(subOp === 4.U) {
        exIsBr := true.B; exBrTaken := true.B; exBrTgt := rmV
      }
    // 17. CMOVcc (0F 40..4F) & SETcc (0F 90..9F)
    }.elsewhen(is0F && op1(7, 4) === 4.U) {
      exIlen := immOff
      when(evalCc(op1(3, 0))) {
        when(isMemRm) {
          exIsLd := true.B; exMemSz := Mux(is64Op, 3.U, 2.U); exMemAdr := modrmEa; exWbEn := true.B; exWbRd := regF
        }.otherwise {
          exWbEn := true.B; exWbRd := regF; exWbVal := maskOp(rmV)
        }
      }
    }.elsewhen(is0F && op1(7, 4) === 9.U) {
      exIlen := immOff
      val bVal = Mux(evalCc(op1(3, 0)), 1.U(8.W), 0.U(8.W))
      exWbEn := true.B; exWbRd := rmF; exWbVal := Cat(rmV(63, 8), bVal)
    }
  }

  // Multi-cycle MulDiv stall control
  val mdStart = exValid && exIsMulDiv && !mdBusy && !memStall && !memFaultTake
  val mdStall = exValid && exIsMulDiv && (!mdBusy || mdCnt =/= 3.U)
  when(mdStart) {
    mdBusy := true.B; mdCnt := 1.U; mdRes1 := exMdVal1; mdRes2 := exMdVal2
  }.elsewhen(mdBusy) {
    when(mdCnt === 3.U) { mdBusy := false.B; mdCnt := 0.U }
    .otherwise { mdCnt := mdCnt + 1.U }
  }

  // Variable-length sequential advance: EX resolves exact exIlen & branch target;
  // for simple 3-byte REX+ALU pairs when cfg.issueWidth >= 2, fuse secondary lane!
  val canDualEx = if (cfg.issueWidth >= 2) {
    val nextOff = exIlen
    val b0n = bAt(exBytes, nextOff)
    val b1n = bAt(exBytes, nextOff + 1.U)
    val b2n = bAt(exBytes, nextOff + 2.U)
    val i1SimpleReg = exValid && !exIsLd && !exIsSt && !exIsRmw && !exIsBr && !exIsMulDiv && !exDoHalt && !exIsIret && !exSysFlush && !exSetF && (exIlen <= 7.U)
    val i2IsRexAdd  = (b0n(7, 4) === 4.U) && b0n(3) && (b1n === 0x01.U) && (b2n(7, 6) === 3.U)
    val i2Dst = Cat(b0n(0), b2n(2, 0))
    val i2Src = Cat(b0n(2), b2n(5, 3))
    i1SimpleReg && i2IsRexAdd && (!exWbEn || (i2Dst =/= exWbRd && i2Src =/= exWbRd))
  } else false.B

  val dualB0  = bAt(exBytes, exIlen)
  val dualB2  = bAt(exBytes, exIlen + 2.U)
  val dualDst = Cat(dualB0(0), dualB2(2, 0))
  val dualSrc = Cat(dualB0(2), dualB2(5, 3))
  val dualRes = readGpr(dualDst) + readGpr(dualSrc)

  // Trap / IRQ / Redirect
  val irqEnabled = fIf && !inTrap && (lstar =/= 0.U)
  val takeIrq    = active && io.extIrq && irqEnabled && !memStall && !mdStall && !memFaultTake && !exValid && !memValidR
  val nextRipSeq = exRip + exIlen + Mux(canDualEx, 3.U, 0.U)

  // WB register file write
  when(wbValidR) {
    cmtCnt := cmtCnt + Mux(wbDualR, 2.U, 1.U)
    when(wbDualR) { dualCnt := dualCnt + 1.U }
    when(wbEnR)  { gpr(wbRdR) := wbDataR }
    when(wb2EnR) { gpr(wbRd2R) := wbData2R }
  }

  // MEM -> WB & Traps
  when(memFaultTake) {
    // #PF Vector 14 -> save RIP, record CR2 & error code, jump to LSTAR handler
    savedRip    := memRipR
    cr2         := memAddrR
    trapVecCode := Cat(0.U(28.W), io.memErr, 14.U(32.W))
    inTrap      := true.B
    trapCnt     := trapCnt + 1.U
    rip         := lstar
    memValidR   := false.B; exValid := false.B; idValid := false.B; wbValidR := false.B
  }.elsewhen(!memStall) {
    when(memValidR && memHaltR) {
      halted := true.B; wbValidR := false.B
    }.elsewhen(memRetTake) {
      rip := ldFinal
      wbValidR := true.B; wbEnR := false.B; wb2EnR := memWb2En; wbRd2R := memRd2R; wbData2R := memVal2R; wbDualR := false.B
      memValidR := false.B; exValid := false.B; idValid := false.B
    }.otherwise {
      wbValidR := memValidR
      wbEnR    := memWbEn
      wbRdR    := memRdR
      wbDataR  := Mux(memIsLd || memIsRmw, ldFinal, memAluRes)
      wb2EnR   := memWb2En
      wbRd2R   := memRd2R
      wbData2R := memVal2R
      wbDualR  := memDualR

      // Update flags on memory-operand load-ALU (CMP/TEST/ADD/SUB/AND/OR/XOR)
      when(memValidR && memIsLd && memLdSetF) {
        val isAdd  = memLdAlu === 1.U
        val isSub  = memLdAlu === 2.U || memLdAlu === 6.U
        val isRsub = memLdAlu === 9.U
        val (_, aZ, aS, aC, aO) = addFlags(memLdOpA, ldVal, memLd64)
        val (_, sZ, sS, sC, sO) = subFlags(memLdOpA, ldVal, memLd64)
        val (_, rZ, rS, rC, rO) = subFlags(ldVal, memLdOpA, memLd64)
        fZf := Mux(isAdd, aZ, Mux(isSub, sZ, Mux(isRsub, rZ, ldFinal === 0.U)))
        fSf := Mux(isAdd, aS, Mux(isSub, sS, Mux(isRsub, rS, Mux(memLd64, ldFinal(63), ldFinal(31)))))
        fCf := Mux(isAdd, aC, Mux(isSub, sC, Mux(isRsub, rC, false.B)))
        fOf := Mux(isAdd, aO, Mux(isSub, sO, Mux(isRsub, rO, false.B)))
      }

      when(takeIrq) {
        savedRip    := rip
        trapVecCode := 0x20.U(64.W) // External IRQ vector 0x20
        inTrap      := true.B
        trapCnt     := trapCnt + 1.U
        rip         := lstar
        memValidR   := false.B; exValid := false.B; idValid := false.B
      }.elsewhen(exValid && exIsIret && !mdStall) {
        inTrap    := false.B
        rip       := savedRip
        memValidR := false.B; exValid := false.B; idValid := false.B
      }.elsewhen(!mdStall) {
        // Because x86-64 instructions are variable length, advance IF on exact EX resolution
        // while keeping MEM & WB fully pipelined in parallel!
        memValidR := exValid
        memRipR   := exRip
        memIsLd   := exIsLd
        memIsSt   := exIsSt
        memIsRmw  := exIsRmw
        memRmwOpR := exRmwOp
        memIsRet  := exIsRet
        memIsIret := false.B
        memSize   := exMemSz
        memSign   := exMemSgn
        memLdAlu  := exLdAlu
        memLdOpA  := exLdOpA
        memLd64   := is64Op
        memLdSetF := exLdSetF
        memAddrR  := exMemAdr
        memWdatR  := exMemWdat
        memWbEn   := exWbEn
        memRdR    := exWbRd
        memAluRes := Mux(exIsMulDiv, mdRes1, exWbVal)
        memWb2En  := Mux(canDualEx, true.B, exWb2En)
        memRd2R   := Mux(canDualEx, dualDst, exWb2Rd)
        memVal2R  := Mux(canDualEx, dualRes, Mux(exIsMulDiv && exMdTwoWb, mdRes2, exWb2Val))
        memDualR  := canDualEx
        memHaltR  := exDoHalt

        when(exValid && exSetF) {
          fZf := exNewZf; fSf := exNewSf; fCf := exNewCf; fOf := exNewOf
        }

        when(exValid) {
          val targetRip = Mux(exIsBr && exBrTaken, exBrTgt, nextRipSeq)
          rip     := targetRip
          exValid := false.B
          idValid := false.B
        }.elsewhen(idValid) {
          exValid := true.B
          exRip   := idRip
          exBytes := idBytes
          idValid := false.B
        }.elsewhen(active && io.ifReady && !memIsRet && !memHaltR) {
          idValid := true.B
          idRip   := rip
          idBytes := io.ifBytes
        }
      }
    }
  }

  // Expose savedRip update on #PF handler via RDMSR/WRMSR? Allow handler to skip faulting insn via WRMSR 0xC0000084!
  when(exValid && is0F && op1 === 0x30.U && !memStall && !mdBusy && rcxV(31, 0) === 0xC0000084L.U(32.W)) {
    savedRip := savedRip + Cat(0.U(32.W), raxV(31, 0))
  }

  io.ifValid     := active && !idValid && !exValid && !memIsRet && !memHaltR && !mdBusy
  io.ifVa        := rip
  io.pgEn        := cr0(31) // CR0.PG
  io.wpEn        := cr0(16) // CR0.WP
  io.cr3         := cr3
  io.halted      := halted
  io.pcOut       := rip
  io.commitCount := cmtCnt
  io.dualCount   := dualCnt
  io.trapCount   := trapCnt
  io.raxOut      := gpr(0)
}
