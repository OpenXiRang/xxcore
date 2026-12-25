<div align="center">
  <h1>xxcore</h1>
  <p><strong>x86-64 coherent 64-bit processor tile</strong></p>
  <p>Part of the OpenXiRang hardware ecosystem · Managed by XiRang</p>
</div><hr>
<p>Synthesizable x86-64 Chisel 7 coherent 5-stage variable-length processor tile (<code>XxCoreTile</code>) with 24-byte instruction window buffer, parameterized <code>CohL1Cache</code> (<code>l1dWays</code> / <code>mshrs</code>), IA-32e 4-level (<code>PML4-&gt;PDPT-&gt;PD-&gt;PT</code>) hardware PTW (<code>XxPtw</code>), <code>LOCK XADD</code> atomics, dual-ALU lane, and <code>CoreSocketIO</code>, verified against QEMU 10.2.1.</p>
<ul>
  <li><code>ran test xxcore</code></li>
  <li><code>python3 htest/c_kernel_ptw_difftest.py</code></li>
</ul>
