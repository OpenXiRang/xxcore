package xxcore

import org.scalatest.funsuite.AnyFunSuite
import _root_.circt.stage.ChiselStage
import xxcore.cfg.{CoreTier, XxConfig}
import xxcore.top.{XxCoreChisel, XxCoreTile}

class XxConfigSpec extends AnyFunSuite {
  test("presets and composed tiers elaborate cleanly") {
    assert(ChiselStage.emitSystemVerilog(new XxCoreChisel(XxConfig.ia32)).contains("module XxCoreChisel"))
    assert(ChiselStage.emitSystemVerilog(new XxCoreChisel(XxConfig.x8664)).contains("module XxCoreChisel"))
    val huge = (XxConfig.WithTier(CoreTier.Huge) ++ XxConfig.WithTargetMhz(1000))(XxConfig())
    assert(huge.tier == CoreTier.Huge && huge.l1dWays == 8 && huge.mshrs == 4 && huge.pipeCuts)
    assert(ChiselStage.emitSystemVerilog(new XxCoreChisel(huge)).contains("module XxCoreChisel"))
    assert(ChiselStage.emitSystemVerilog(new XxCoreTile(XxConfig.x8664)).contains("module XxCoreTile"))
    assert(ChiselStage.emitSystemVerilog(new XxCoreTile(huge)).contains("module XxCoreTile"))
  }
  test("dual-barrier rejects illegal tier and frequency combinations") {
    assertThrows[IllegalArgumentException] { XxConfig(xlen = 32, extIa32ePaging = true) }
    assertThrows[IllegalArgumentException] { XxConfig(tier = CoreTier.Tiny, issueWidth = 2) }
    assertThrows[IllegalArgumentException] { XxConfig(targetMhz = 400, pipeCuts = false) }
  }
}
