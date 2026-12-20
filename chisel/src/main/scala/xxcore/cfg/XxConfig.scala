package xxcore.cfg

/// Parameterized IA-32 / x86-64 core configuration with CET, BMI, SSE2, and Dual-Barrier checks.
case class XxConfig(
  xlen: Int = 64,
  issueWidth: Int = 2,
  l1dWays: Int = 4,
  mshrs: Int = 2,
  busTimeoutCycles: Int = 64,
  extSse2: Boolean = true,
  extBmi: Boolean = true,
  extCet: Boolean = true, // ENDBR32/64 + Shadow Stack #CP (vector 21)
  extConstTime: Boolean = true,
  extIa32ePaging: Boolean = true,
  customSlots: Int = 3
) {
  require(xlen == 32 || xlen == 64, s"Invalid xlen=$xlen")
  require(issueWidth == 1 || issueWidth == 2, s"Invalid issueWidth=$issueWidth")
  require(l1dWays >= mshrs && (l1dWays & (l1dWays - 1)) == 0, "l1dWays must be pow2 >= mshrs")
  require(!(extIa32ePaging && xlen != 64), "IA-32e 4-level paging requires x86-64 (xlen=64)")
  require(customSlots >= 0 && customSlots <= 3, "customSlots out of range")
}

object XxConfig {
  def ia32: XxConfig = XxConfig(xlen = 32, issueWidth = 1, extIa32ePaging = false)
  def x8664: XxConfig = XxConfig(xlen = 64, issueWidth = 2)
}
