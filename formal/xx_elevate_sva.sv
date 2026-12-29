module xx_elevate_sva (
  input logic        clk,
  input logic [3:0]  disp_valid,
  input logic [3:0]  disp_br,
  input logic        wb_valid,
  input logic        br_mispred,
  input logic        vec_valid,
  input logic [2:0]  vec_op,
  input logic        mma_start,
  input logic        virt_en,
  input logic        hfence,
  input logic        req_valid,
  input logic [31:0] req_gpa,
  input logic        s2_wr_valid,
  input logic [31:0] s2_wr_gpa,
  input logic [31:0] s2_wr_hpa,
  input logic        s2_wr_perm
);
  logic rst = 1'b1;
  always @(posedge clk) rst <= 1'b0;
  logic prev_rst = 1'b1;
  logic prev_vec = 1'b0;
  logic prev_mma = 1'b0;
  always @(posedge clk) begin
    prev_rst <= rst;
    prev_vec <= vec_valid;
    prev_mma <= mma_start;
  end

  logic rob_full, vec_done, mma_done, guest_fault, resp_hit;
  logic [5:0] rob_count;

  XxElevateWrap dut (
    .clock(clk), .reset(rst),
    .io_dispValid_0(disp_valid[0]), .io_dispValid_1(disp_valid[1]),
    .io_dispValid_2(disp_valid[2]), .io_dispValid_3(disp_valid[3]),
    .io_dispIsBr_0(disp_br[0]), .io_dispIsBr_1(disp_br[1]),
    .io_dispIsBr_2(disp_br[2]), .io_dispIsBr_3(disp_br[3]),
    .io_wbValid(wb_valid), .io_brMispred(br_mispred),
    .io_robFull(rob_full), .io_robCount(rob_count),
    .io_vecValid(vec_valid), .io_vecOp(vec_op), .io_vecDone(vec_done),
    .io_mmaStart(mma_start), .io_mmaDone(mma_done),
    .io_virtEn(virt_en), .io_hfence(hfence),
    .io_reqValid(req_valid), .io_reqGpa(req_gpa),
    .io_s2WrValid(s2_wr_valid), .io_s2WrGpa(s2_wr_gpa),
    .io_s2WrHpa(s2_wr_hpa), .io_s2WrPerm(s2_wr_perm),
    .io_guestFault(guest_fault), .io_respHit(resp_hit)
  );

  always @(posedge clk) begin
    if (!rst) begin
      assert (rob_count <= 6'd16);
      if (virt_en && req_valid && !resp_hit) assert (guest_fault);
      if (!virt_en) assert (!guest_fault);
      if (!prev_rst) begin
        assert (vec_done == prev_vec);
        assert (mma_done == prev_mma);
      end
    end
  end
endmodule
