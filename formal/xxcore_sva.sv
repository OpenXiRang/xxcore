module xxcore_sva (
  input logic         clk,
  input logic [119:0] fetch_bytes,
  input logic [63:0]  sa, sb, da, db, ret_rip, ssp_top,
  input logic         start, is_ret,
  input logic         pg_en, wp_en, ptw_tlbi, ptw_req_valid, ptw_req_write, ptw_mem_hit,
  input logic [63:0]  ptw_cr3, ptw_va, ptw_mem_rdata
);
  logic rst = 1'b1;
  always @(posedge clk) rst <= 1'b0;

  logic prev_tlbi = 1'b0;
  always @(posedge clk) begin
    if (rst) prev_tlbi <= 1'b0;
    else     prev_tlbi <= ptw_tlbi;
  end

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

  logic        ptw_hit, ptw_fault, ptw_valid;
  logic [63:0] ptw_pa;
  XxPtw u_ptw (
    .clock(clk), .reset(rst),
    .io_pgEn(pg_en), .io_wpEn(wp_en), .io_cr3(ptw_cr3), .io_tlbi(ptw_tlbi),
    .io_reqValid(ptw_req_valid), .io_reqWrite(ptw_req_write), .io_reqVa(ptw_va),
    .io_respHit(ptw_hit), .io_respPa(ptw_pa), .io_respFault(ptw_fault), .io_respErr(),
    .io_ptwValid(ptw_valid), .io_ptwAddr(), .io_ptwHit(ptw_mem_hit), .io_ptwRdata(ptw_mem_rdata),
    .io_walkCount()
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

      if (!pg_en) begin
        p_ptw_bypass_hit: assert (ptw_hit == 1'b1);
        p_ptw_bypass_pa:  assert (ptw_pa == ptw_va);
      end
      if (pg_en) begin
        p_ptw_hit_fault_mutex: assert (!(ptw_hit && ptw_fault));
        p_ptw_hit_walk_mutex:  assert (!(ptw_hit && ptw_valid));
      end
      if (prev_tlbi) begin
        p_ptw_tlbi_quiesce: assert (!ptw_valid && !ptw_fault);
        if (pg_en) p_ptw_tlbi_flush: assert (!ptw_hit);
      end
    end
  end
endmodule
