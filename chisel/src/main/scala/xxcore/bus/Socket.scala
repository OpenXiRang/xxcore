package xxcore.bus

import chisel3._

/// OpenXiRang uncached MMIO MemManager interface.
class MemBusIO extends Bundle {
  val valid    = Output(Bool())
  val write    = Output(Bool())
  val addr     = Output(UInt(64.W))
  val wdata    = Output(UInt(64.W))
  val wstrb    = Output(UInt(8.W))
  val ready    = Input(Bool())
  val rspValid = Input(Bool())
  val rdata    = Input(UInt(64.W))
}

/// OpenXiRang coherent MESI CohManager interface (aligned with xrabi CohIf).
class CohBusIO extends Bundle {
  val acqValid      = Output(Bool())
  val acqAddr       = Output(UInt(64.W))
  val acqToPerm     = Output(UInt(2.W))
  val acqReady      = Input(Bool())
  val probeValid    = Input(Bool())
  val probeAddr     = Input(UInt(64.W))
  val probeCapPerm  = Input(UInt(2.W))
  val probeReady    = Output(Bool())
  val relValid      = Output(Bool())
  val relAddr       = Output(UInt(64.W))
  val relToPerm     = Output(UInt(2.W))
  val relHasData    = Output(Bool())
  val relData       = Output(UInt(64.W))
  val relReady      = Input(Bool())
  val grantValid    = Input(Bool())
  val grantToPerm   = Input(UInt(2.W))
  val grantData     = Input(UInt(64.W))
  val grantAckValid = Output(Bool())
}

/// Unified CoreSocket boundary (MemBus + CohBus + IRQ).
class CoreSocketIO extends Bundle {
  val mmio   = new MemBusIO
  val coh    = new CohBusIO
  val extIrq = Input(Bool())
}
