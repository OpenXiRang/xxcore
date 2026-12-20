module xxcore_sva (
  input logic         clk,
  input logic [119:0] fetch_bytes,
  input logic [63:0]  sa, sb, da, db, ret_rip, ssp_top,
  input logic         start, is_ret
);
  logic rst = 1'b1;
  always @(posedge clk) rst <= 1'b0;
  logic [3:0] ilen;
  logic [1:0] ucnt;
  logic ba, da_o, bb, db_o, cp_trap;
  logic [5:0] cp_vec;
  XxCoreChisel copy_a (
    .clock(clk), .reset(rst), .io_fetchBytes(fetch_bytes),
    .io_start(start), .io_op(4'd6), .io_a(sa), .io_b(da), .io_ctMode(1'b1),
    .io_isRet(is_ret), .io_retRip(ret_rip), .io_sspTop(ssp_top), .io_isIndBr(1'b0),
    .io_busPending(1'b0), .io_busRsp(1'b0),
    .io_instLen(ilen), .io_uopCount(ucnt),
    .io_busy(ba), .io_done(da_o), .io_cpTrap(cp_trap), .io_cpVector(cp_vec)
  );
  XxCoreChisel copy_b (
    .clock(clk), .reset(rst), .io_fetchBytes(fetch_bytes),
    .io_start(start), .io_op(4'd6), .io_a(sb), .io_b(db), .io_ctMode(1'b1),
    .io_isRet(1'b0), .io_retRip(64'd0), .io_sspTop(64'd0), .io_isIndBr(1'b0),
    .io_busPending(1'b0), .io_busRsp(1'b0),
    .io_busy(bb), .io_done(db_o)
  );
  always @(posedge clk) begin
    if (!rst) begin
      p_x86_len_bounds: assert (ilen >= 4'd1 && ilen <= 4'd15);
      p_x86_uop_bounds: assert (ucnt >= 2'd1 && ucnt <= 2'd3);
      p_ct_busy: assert (ba == bb);
      p_ct_done: assert (da_o == db_o);
      if (is_ret && (ret_rip != ssp_top)) begin
        p_cet_trap: assert (cp_trap == 1'b1);
        p_cet_vec:  assert (cp_vec == 6'd21);
      end
    end
  end
endmodule
