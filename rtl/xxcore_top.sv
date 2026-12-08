`timescale 1ns/1ps
module xxcore_top (
  input  logic        clk,
  input  logic        rst_n,
  input  logic        imem_we,
  input  logic [5:0]  imem_addr,
  input  logic [31:0] imem_wdata,
  output logic        done_o,
  output logic        err_o,
  output logic [31:0] result_o
);
  logic [31:0] imem [0:63];
  logic [31:0] dmem [0:63];
  logic [31:0] reg32 [0:7]; // EAX=0, ECX=1, EDX=2, EBX=3
  logic [5:0]  eip;

  always_ff @(posedge clk) begin
    if (imem_we) imem[imem_addr] <= imem_wdata;
  end

  always_ff @(posedge clk or negedge rst_n) begin
    if (!rst_n) begin
      eip <= 6'd0; done_o <= 1'b0; err_o <= 1'b0; result_o <= 32'd0;
      for (int i = 0; i < 8; i++) reg32[i] <= 32'd0;
      for (int i = 0; i < 64; i++) dmem[i] <= 32'd0;
    end else if (!done_o) begin
      logic [31:0] ir;
      logic [7:0]  op;
      ir = imem[eip]; op = ir[7:0];
      if (op >= 8'hB8 && op <= 8'hBF) begin
        // MOV r32, imm24 (compact 32-bit slot)
        reg32[op[2:0]] <= {8'd0, ir[31:8]};
        eip <= eip + 6'd1;
      end else if (op == 8'h01) begin
        // ADD dst(ir[10:8]), src(ir[18:16])
        reg32[ir[10:8]] <= reg32[ir[10:8]] + reg32[ir[18:16]];
        eip <= eip + 6'd1;
      end else if (op == 8'h29) begin
        // SUB dst(ir[10:8]), src(ir[18:16])
        reg32[ir[10:8]] <= reg32[ir[10:8]] - reg32[ir[18:16]];
        eip <= eip + 6'd1;
      end else if (op == 8'hA3) begin
        // MOV [idx], reg(ir[10:8])
        dmem[ir[21:16]] <= reg32[ir[10:8]];
        eip <= eip + 6'd1;
      end else if (op == 8'hA1) begin
        // MOV reg(ir[10:8]), [idx]
        reg32[ir[10:8]] <= dmem[ir[21:16]];
        result_o <= dmem[ir[21:16]];
        eip <= eip + 6'd1;
      end else if (op == 8'hF4) begin
        // HLT
        done_o <= 1'b1;
      end else begin
        err_o <= 1'b1; done_o <= 1'b1;
      end
    end
  end
endmodule
