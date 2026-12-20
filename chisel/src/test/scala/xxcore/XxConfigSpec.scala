package xxcore

import org.scalatest.funsuite.AnyFunSuite
import _root_.circt.stage.ChiselStage
import xxcore.cfg.XxConfig
import xxcore.top.XxCoreChisel

class XxConfigSpec extends AnyFunSuite {
  test("IA-32 and x86-64 elaborate cleanly") {
    assert(ChiselStage.emitSystemVerilog(new XxCoreChisel(XxConfig.ia32)).contains("module XxCoreChisel"))
    assert(ChiselStage.emitSystemVerilog(new XxCoreChisel(XxConfig.x8664)).contains("module XxCoreChisel"))
  }
  test("dual-barrier rejects IA-32 + IA-32e paging") {
    assertThrows[IllegalArgumentException] { XxConfig(xlen = 32, extIa32ePaging = true) }
  }
}
