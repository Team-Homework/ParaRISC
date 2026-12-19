#include "check.h"
#include "VDecoder.h"
#include "VExecute.h"
#include "VMulDiv.h"
#include "VIssueChoice.h"
#include "VSourceOperand.h"
#include "VOperandEntry.h"
#include <algorithm>
#include <array>
#include <numeric>

static void testDecodeExecute() {
    VDecoder dec;
    VExecute alu;
    dec.io_inst_0 = 0xfff10093;  // addi x1, x2, -1
#if DISPATCH == 2
    dec.io_inst_1 = 0x022081b3;  // mul x3, x1, x2
#endif
    dec.eval();
    CHECK(dec.io_d_0_imm == 0xffffffff && dec.io_d_0_immB && dec.io_d_0_writes);
#if DISPATCH == 2
    CHECK(dec.io_d_1_muldiv && dec.io_d_1_rd == 3 && dec.io_d_1_rs1 == 1 && dec.io_d_1_rs2 == 2);
#endif

    alu.io_in_0_a = 7;
    alu.io_in_0_d_imm = dec.io_d_0_imm;
    alu.io_in_0_d_immB = dec.io_d_0_immB;
    alu.io_in_0_tag_generation = 2;
#if ISSUE >= 2
    alu.io_in_1_d_jalr = 1;
    alu.io_in_1_pc = 0x24;
    alu.io_in_1_a = 0x101;
    alu.io_in_1_d_imm = 4;
#endif
#if ISSUE == 3
    alu.io_in_2_d_fn = 5;
    alu.io_in_2_d_sub = 1;
    alu.io_in_2_a = 0x80000000;
    alu.io_in_2_b = 31;
#endif
    alu.eval();
    CHECK(alu.io_out_0_data == 6 && alu.io_out_0_tag_generation == 2);
#if ISSUE >= 2
    CHECK(alu.io_out_1_taken && alu.io_out_1_actualNext == 0x104 && alu.io_out_1_data == 0x28);
#endif
#if ISSUE == 3
    CHECK(alu.io_out_2_data == 0xffffffff);
#endif

    // 用相同寄存器值区分有符号和无符号比较，同时验证负分支偏移。
    dec.io_inst_0 = 0xfe208ee3; // beq x1, x2, -4
    dec.eval();
    CHECK(dec.io_d_0_branch && dec.io_d_0_imm == 0xfffffffc);
    alu.io_in_0_pc = 12;
    alu.io_in_0_a = 0xffffffff;
    alu.io_in_0_b = 1;
    alu.io_in_0_d_immB = 0;
    alu.io_in_0_d_branch = dec.io_d_0_branch;
    alu.io_in_0_d_imm = dec.io_d_0_imm;
    for (int fn : {0, 1, 4, 5, 6, 7}) {
        alu.io_in_0_d_fn = fn;
        alu.eval();
        bool taken = fn == 1 || fn == 4 || fn == 7;
        CHECK(alu.io_out_0_taken == taken && alu.io_out_0_actualNext == (taken ? 8 : 16));
    }
    dec.io_inst_0 = 0xffdff0ef;  // jal x1, -4
    dec.eval();
    CHECK(dec.io_d_0_jal && dec.io_d_0_imm == 0xfffffffc);
    dec.final();
    alu.final();
}

static uint32_t expectedMDU(uint32_t a, uint32_t b, unsigned fn) {
    int64_t x = int32_t(a), y = int32_t(b);
    switch (fn) {
    case 0: return a * b;
    case 1: return uint64_t(x * y) >> 32;
    case 2: return uint64_t(x * b) >> 32;
    case 3: return (uint64_t(a) * b) >> 32;
    case 4: return b ? x / y : -1;
    case 5: return b ? a / b : 0xffffffff;
    case 6: return b ? x % y : a;
    default: return b ? a % b : a;
    }
}

static void testMDU() {
    VMulDiv dut;
    dut.reset = 1;
    tick(dut);
    dut.reset = 0;
    std::mt19937 rng(815);
    auto run = [&](unsigned a, unsigned b, unsigned fn, int cancel = -1, bool reuse = false) {
        dut.io_reqValid = 1;
        dut.io_req_a = a;
        dut.io_req_b = b;
        dut.io_req_fn = fn;
        dut.io_req_tag_index = 1;
        dut.io_req_tag_generation = 3;
        dut.eval();
        CHECK(dut.io_reqReady);
        tick(dut);
        dut.io_reqValid = 0;
        unsigned delay = fn < 4 ? 1 : (reuse ? 0 : 32);
        for (unsigned i = 0; i <= delay; ++i) {
            dut.io_kill = int(i) == cancel;
            dut.eval();
            CHECK(!dut.io_reqReady && dut.io_activeTag_generation == 3);
            CHECK(dut.io_rspValid == (i == delay && !dut.io_kill));
            if (dut.io_rspValid) {
                CHECK(dut.io_rsp_tag_index == 1 && dut.io_rsp_tag_generation == 3);
                CHECK(dut.io_rsp_data == expectedMDU(a, b, fn));
            }
            tick(dut);
            if (dut.io_kill) break;
        }
        dut.io_kill = 0;
        dut.eval();
        CHECK(dut.io_reqReady && !dut.io_rspValid);
    };
    for (unsigned fn = 0; fn < 8; ++fn) {
        for (unsigned a : {0u, 1u, 0xffffffffu, 0x80000000u, 0x7fffffffu})
            for (unsigned b : {0u, 1u, 0xffffffffu, 0x80000000u, 7u}) run(a, b, fn);
        for (int i = 0; i < 200; ++i) run(rng(), rng(), fn);
        run(3, 7, fn, 0);
        run(3, 7, fn, fn < 4 ? 1 : 32);
    }
    // 完整结果可跨乘法复用，切换符号类型、输入或取消试除都不能错误命中。
    for (unsigned b : {0u, 0xffffffffu, 17u}) {
        run(0x80000000u, b, 4);
        run(3, 9, 0);
        run(0x80000000u, b, 6, -1, true);
        run(0x80000000u, b, 7);
        run(0x80000000u, b, 5, -1, true);
        run(37, b, 7, 13);
        run(37, b, 5);
        run(37, b, 7, -1, true);
    }
    dut.final();
}

static void testOperands() {
    VSourceOperand src;
    VOperandEntry entry;
    src.io_used_0_0 = 1;
    src.io_architectural_0_0 = 17;
    src.eval();
    CHECK(src.io_operands_0_0_ready && src.io_operands_0_0_data == 17);
    src.io_sources_0_0_mapped = 1;
    src.io_sources_0_0_tag_index = 1;
    src.io_sources_0_0_tag_generation = 2;
    src.io_writebacks_0_valid = 1;
    src.io_writebacks_0_bits_tag_index = 1;
    src.io_writebacks_0_bits_tag_generation = 1;
    src.io_writebacks_0_bits_data = 99;
    src.eval();
    CHECK(!src.io_operands_0_0_ready);
    src.io_results_0_0_valid = 1;
    src.io_results_0_0_bits = 23;
    src.eval();
    CHECK(src.io_operands_0_0_ready && src.io_operands_0_0_data == 23);
    src.io_writebacks_0_bits_tag_generation = 2;
#if DISPATCH == 2
    src.io_used_1_1 = 1;
    src.io_sources_1_1_mapped = src.io_sources_1_1_intraGroup = 1;
    src.io_sources_1_1_tag_index = 1;
    src.io_sources_1_1_tag_generation = 2;
    src.io_results_1_1_valid = 1;
#endif
    src.eval();
    CHECK(src.io_operands_0_0_ready && src.io_operands_0_0_data == 99);
#if DISPATCH == 2
    CHECK(!src.io_operands_1_1_ready);
#endif
    entry.reset = 1;
    tick(entry);
    entry.reset = 0;
    entry.io_prepareValid = 1;
    entry.io_prepare_tag_index = 1;
    entry.io_prepare_tag_generation = 2;
    entry.io_prepare_ready = 0;
    tick(entry);
    entry.io_prepareValid = 0;
    entry.io_writebacks_0_valid = 1;
    entry.io_writebacks_0_bits_tag_index = 1;
    entry.io_writebacks_0_bits_tag_generation = 1;
    entry.io_writebacks_0_bits_data = 66;
    tick(entry);
    CHECK(!entry.io_ready);
#if ISSUE == 3
    entry.io_writebacks_2_valid = 1;
    entry.io_writebacks_2_bits_tag_index = 1;
    entry.io_writebacks_2_bits_tag_generation = 2;
    entry.io_writebacks_2_bits_data = 66;
#else
    entry.io_writebacks_0_bits_tag_generation = 2;
#endif
    entry.eval();
    CHECK(entry.io_ready && entry.io_data == 66);
    tick(entry);
    entry.io_writebacks_0_valid = 0;
#if ISSUE == 3
    entry.io_writebacks_2_valid = 0;
#endif
    entry.eval();
    CHECK(entry.io_ready && entry.io_data == 66);
    entry.io_clear = 1;
    tick(entry);
    CHECK(!entry.io_ready);
    entry.final();
    src.final();
}

static void testIssue() {
    VIssueChoice dut;
    std::mt19937 rng(137);
    std::array<unsigned, IQ> order;
    std::iota(order.begin(), order.end(), 0);
    for (int n = 0; n < 1000; ++n) {
        std::shuffle(order.begin(), order.end(), rng);
        unsigned older[IQ], mask = 0;
        for (auto slot : order) {
            older[slot] = mask;
            mask |= 1u << slot;
        }
        dut.io_older_0 = older[0]; dut.io_older_1 = older[1];
        dut.io_older_2 = older[2]; dut.io_older_3 = older[3];
#if IQ >= 8
        dut.io_older_4 = older[4]; dut.io_older_5 = older[5];
        dut.io_older_6 = older[6]; dut.io_older_7 = older[7];
#endif
#if IQ >= 10
        dut.io_older_8 = older[8]; dut.io_older_9 = older[9];
#endif
        unsigned ready = rng() & mask;
        dut.io_ready = ready;
        // 按程序顺序搜索每个端口，并排除前面端口已选中的槽。
        auto pick = [&](unsigned allowed) {
            for (auto slot : order) {
                unsigned bit = 1u << slot;
                if (bit & allowed & ready) { ready ^= bit; return bit; }
            }
            return 0u;
        };
        dut.io_allowed_0 = rng() & mask;
#if ISSUE >= 2
        dut.io_allowed_1 = rng() & mask;
#endif
#if ISSUE == 3
        dut.io_allowed_2 = rng() & mask;
#endif
        tick(dut);
        CHECK(dut.io_grant_0 == pick(dut.io_allowed_0));
#if ISSUE >= 2
        CHECK(dut.io_grant_1 == pick(dut.io_allowed_1));
#endif
#if ISSUE == 3
        CHECK(dut.io_grant_2 == pick(dut.io_allowed_2));
#endif
    }
    dut.final();
}

int main() {
    testRob();
    testDecodeExecute();
    testMDU();
    testOperands();
    testIssue();
    std::printf("PASS backend dispatch=%d commit=%d issue=%d rob=%d iq=%d\n",
                DISPATCH, COMMIT, ISSUE, ROB, IQ);
}
