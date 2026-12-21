`timescale 1ns/1ps
module xxcore_tb;
  logic clk, rst_n = 0, imem_we = 0, done_o, err_o;
  logic [5:0] imem_addr = 0;
  logic [31:0] imem_wdata = 0, result_o;
  initial clk = 0;
  always #5 clk <= ~clk;
  xxcore_top dut (.*);

  task automatic wr(input int a, input logic [31:0] d);
    @(negedge clk); imem_we = 1; imem_addr = a[5:0]; imem_wdata = d;
    @(posedge clk); #1; imem_we = 0;
  endtask

  initial begin
    wr(0, 32'h00001E_B8); // MOV EAX, 30
    wr(1, 32'h00000C_BB); // MOV EBX, 12
    wr(2, 32'h000300_01); // ADD EAX, EBX -> 42
    wr(3, 32'h000200_A3); // MOV [2], EAX
    wr(4, 32'h000201_A1); // MOV ECX, [2]
    wr(5, 32'h000000_F4); // HLT
    @(negedge clk); rst_n = 1;
    for (int i = 0; i < 40; i++) begin @(posedge clk); if (done_o) break; end
    if (!done_o || err_o || result_o !== 32'd42) $finish(1);
    $display("PASS xxcore: x86-32 MOV/ADD/MEM result=%0d verified", result_o);
    $finish(0);
  end
endmodule
