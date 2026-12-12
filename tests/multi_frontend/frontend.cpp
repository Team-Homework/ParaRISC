#include "VMultiFrontend.h"
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <map>
#include <random>
#include <tuple>
#include <vector>

using Word = uint32_t;
constexpr unsigned lineWords = LINE_BYTES / 4;
static unsigned cycle = 0;
#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "cycle %u, line %d: %s\n", cycle, __LINE__, #cond); \
    std::exit(1); \
} } while (0)

struct Packet {
    Word pc, inst, next, history, fault;
    auto fields() const { return std::tie(pc, inst, next, history, fault); }
};

// MemPort 按请求握手顺序返回。请求和响应分别施加背压，保留未消费的队首作逐拍比对。
struct Sim {
    VMultiFrontend dut;
    std::deque<Word> pending;
    std::vector<Word> requests;
    std::vector<Packet> held;
    std::map<Word, Word> program;
    Word errorAddress = ~0u;
    Word stalledAddress = 0;
    bool stalled = false;

    Word instruction(Word pc) const {
        auto it = program.find(pc);
        if (it != program.end()) return it->second;
        return ((pc * 0x9e3779b9u) & 0xffffff80u) | 0x13u;
    }

    void reset() {
        pending.clear();
        requests.clear();
        held.clear();
        program.clear();
        errorAddress = ~0u;
        stalled = false;
        dut.io_stop = dut.io_redirect_valid = dut.io_train_valid = 0;
        dut.reset = 1;
        tick(0);
        tick(0);
        dut.reset = 0;
    }

    std::vector<Packet> tick(unsigned take, bool ready = true, bool reply = true) {
        ++cycle;
        dut.clock = 0;
        dut.io_mem_req_ready = ready;
        dut.io_mem_rsp_valid = reply && !pending.empty();
        dut.io_mem_rsp_bits_data = pending.empty() ? 0 : instruction(pending.front());
        dut.io_mem_rsp_bits_error = !pending.empty() && pending.front() == errorAddress;
        dut.io_popCount = 0;
        dut.eval();
        std::vector<Packet> out;
        if (dut.io_out_0_valid)
            out.push_back({dut.io_out_0_bits_pc, dut.io_out_0_bits_inst, dut.io_out_0_bits_next,
                           dut.io_out_0_bits_history, dut.io_out_0_bits_fault});
#if FETCH_WIDTH == 2
        if (dut.io_out_1_valid) {
            CHECK(dut.io_out_0_valid);
            out.push_back({dut.io_out_1_bits_pc, dut.io_out_1_bits_inst, dut.io_out_1_bits_next,
                           dut.io_out_1_bits_history, dut.io_out_1_bits_fault});
        }
#endif
        if (dut.reset || dut.io_redirect_valid) {
            CHECK(out.empty());
            held.clear();
        }
        CHECK(out.size() >= held.size());
        for (unsigned i = 0; i < held.size(); ++i) CHECK(out[i].fields() == held[i].fields());
        take = std::min(take, unsigned(out.size()));
        dut.io_popCount = take;
        dut.eval();
        held.assign(out.begin() + take, out.end());

        if (stalled) CHECK(dut.io_mem_req_valid && dut.io_mem_req_bits_addr == stalledAddress);
        if (dut.reset) CHECK(!dut.io_mem_req_valid && !dut.io_mem_rsp_ready);
        if (dut.io_mem_rsp_valid) {
            CHECK(dut.io_mem_rsp_ready);
            pending.pop_front();
        }
        stalled = dut.io_mem_req_valid && !ready;
        if (dut.io_mem_req_valid) {
            Word addr = dut.io_mem_req_bits_addr;
            CHECK(!dut.io_mem_req_bits_write && !dut.io_mem_req_bits_mask && !dut.io_mem_req_bits_data);
            CHECK((addr & 3u) == 0 && addr < 0x10000000u);
            stalledAddress = addr;
            if (ready) {
                pending.push_back(addr);
                requests.push_back(addr);
            }
        }
        dut.clock = 1;
        dut.eval();
        dut.io_redirect_valid = dut.io_train_valid = 0;
        out.resize(take);
        return out;
    }

    void redirect(Word pc, bool ready = true, bool reply = true) {
        dut.io_redirect_valid = 1;
        dut.io_redirect_bits = pc;
        tick(0, ready, reply);
    }

    Packet next() {
        for (int i = 0; i < 200; ++i) {
            auto got = tick(1);
            if (!got.empty()) return got[0];
        }
        CHECK(false);
        return {};
    }

    void train(Word pc, Word target, bool conditional, Word history, bool taken = true) {
        dut.io_train_valid = 1;
        dut.io_train_bits_pc = pc;
        dut.io_train_bits_target = target;
        dut.io_train_bits_taken = taken;
        dut.io_train_bits_conditional = conditional;
        dut.io_train_bits_history = history;
        tick(0);
    }

    void checkSequential(const Packet &packet, Word pc) {
        CHECK(packet.pc == pc && packet.inst == instruction(pc));
        CHECK(!packet.fault && packet.next == pc + 4);
    }
};

static void refillAndRecovery(Sim &s) {
    s.reset();
    Word start = LINE_BYTES - 4;
    s.redirect(start);
    for (unsigned i = 0; i <= lineWords; ++i) s.tick(0, true, false);
    CHECK(s.requests.size() == lineWords);
    for (unsigned i = 0; i < lineWords; ++i) CHECK(s.requests[i] == (start + 4 * i) % LINE_BYTES);
    s.tick(0);  // 只返回关键字，其余响应暂不返回
    s.tick(0, true, false);
    auto first = s.tick(2, true, false);
    CHECK(first.size() == 1 && !s.pending.empty());
    s.checkSequential(first[0], start);

    // 连续 redirect 与旧回填返回同拍，最后只允许目标路径进入队列。
    for (unsigned i = 0; i < 32; ++i) s.redirect(0x1000 + 4 * i, false, false);
    s.redirect(0x2004);
    s.checkSequential(s.next(), 0x2004);
    s.reset();
    s.tick(0);
    s.tick(0, false);
    CHECK(s.stalled);
    s.redirect(0x304, false);
    s.dut.io_stop = 1;
    for (unsigned i = 0; i < lineWords + 5; ++i) CHECK(s.tick(2).empty());
    CHECK(s.dut.io_idle && s.pending.empty() && s.requests.size() == lineWords);
    s.dut.io_stop = 0;
    s.checkSequential(s.next(), 0x304);

    // 同步复位同时清空前端和内存模型中的在途状态。
    s.reset();
    s.tick(0);
    s.tick(0);
    CHECK(!s.pending.empty());
    s.reset();
    s.checkSequential(s.next(), 0);
}

static void hitsAndConflicts(Sim &s) {
    s.reset();
    // 同组装满之前不能提前驱逐。满组再放一行时，第一个填入的 way 被轮转替换。
    constexpr Word stride = ICACHE_BYTES / ICACHE_WAYS;
    auto fetch = [&](Word pc) {
        s.redirect(pc);
        for (unsigned i = 0; i < lineWords + 4; ++i) s.tick(0);
        // 只观察已入队的字，避免 pop 腾出的空间触发下一行的请求。
        s.dut.io_stop = 1;
        s.checkSequential(s.next(), pc);
        s.dut.io_stop = 0;
    };
    for (unsigned i = 0; i < ICACHE_WAYS; ++i) fetch(i * stride);
    auto count = s.requests.size();
    fetch(0);
    CHECK(s.requests.size() == count);
    fetch(stride * ICACHE_WAYS);
    fetch(0);
    CHECK(s.requests.size() == count + 2 * lineWords);

    s.reset();
    // 预热相邻两行，检查暖命中能连续每拍送出 fetchWidth 条。
    fetch(0);
    fetch(LINE_BYTES);
    s.redirect(0);
    s.tick(0);
    for (unsigned i = 0; i < 2 * lineWords; i += FETCH_WIDTH) {
        // 取走最后一组时停止继续取指。最小配置只有两行，第三行会驱逐首行。
        s.dut.io_stop = (i + FETCH_WIDTH == 2 * lineWords);
        auto packets = s.tick(FETCH_WIDTH);
        CHECK(packets.size() == FETCH_WIDTH);
        for (unsigned lane = 0; lane < FETCH_WIDTH; ++lane)
            s.checkSequential(packets[lane], 4 * (i + lane));
    }
    s.dut.io_stop = 0;
    s.redirect(4);
    s.tick(0);
    auto one = s.tick(1);
    CHECK(one.size() == 1);
    s.checkSequential(one[0], 4);
    s.checkSequential(s.next(), 8);
}

static void controlFlow(Sim &s) {
    s.reset();
    s.program[4] = 0x00c0006f;   // jal x0, +12
    s.program[16] = 0xff1ff06f;  // jal x0, -16
    for (int i = 0; i < 16; ++i) {
        s.checkSequential(s.next(), 0);
        auto forward = s.next();
        CHECK(forward.pc == 4 && forward.next == 16);
        auto back = s.next();
        CHECK(back.pc == 16 && back.next == 0);
    }
    s.reset();
    s.program[4] = 0xfe000ee3;  // beq x0, x0, -4
    s.program[8] = 0x00008067;  // jalr x0, x1, 0
    s.checkSequential(s.next(), 0);
    auto branch = s.next();
    CHECK(branch.pc == 4 && branch.next == 8 && branch.history == 0);
    CHECK(s.next().next == 12);
    s.train(8, 0x100, false, 0);
    s.train(8, 0x102, false, 0);  // 非对齐训练目标不能覆盖有效 BTB 项
    s.redirect(8);
    CHECK(s.next().next == 0x100);
    s.checkSequential(s.next(), 0x100);

    // 局部历史依次到达 0、1、3（取决于位宽）。训练后回到该历史才命中已更新的计数器。
    Word history = 0;
    for (unsigned i = 0; i <= HISTORY_BITS; ++i) {
        s.train(4, 0, true, history);
        history = (2 * history + 1) & ((1u << HISTORY_BITS) - 1);
        s.redirect(0);
        s.checkSequential(s.next(), 0);
        auto b = s.next();
        CHECK(b.pc == 4 && b.history == history);
        CHECK(b.next == (i == HISTORY_BITS ? 0u : 8u));
    }
    s.checkSequential(s.next(), 0);

    // 同一条分支多次执行后才回传训练。计数器按快照寻址，局部历史按实际结果推进。
    s.reset();
    s.program[4] = 0xfe000ee3;
    s.train(4, 0, true, 0);
    s.train(4, 8, true, 0, false);
    if (HISTORY_BITS == 2) s.train(4, 8, true, 2, false);
    s.redirect(4);
    auto updated = s.next();
    CHECK(updated.pc == 4 && updated.history == 0 && updated.next == 8);
}

static void faults(Sim &s) {
    s.reset();
    s.errorAddress = 4;
    s.checkSequential(s.next(), 0);
    auto bad = s.next();
    CHECK(bad.pc == 4 && bad.fault == 4 && bad.inst == 0);
    for (int i = 0; i < 25; ++i) CHECK(s.tick(2).empty());
    auto count = s.requests.size();
    s.redirect(2);
    CHECK(s.next().fault == 2);
    s.redirect(0x10000000);
    CHECK(s.next().fault == 3);
    CHECK(s.requests.size() == count);
    s.redirect(0x0ffffffc);
    s.checkSequential(s.next(), 0x0ffffffc);
    CHECK(s.next().fault == 3);
    s.redirect(0x400);
    s.checkSequential(s.next(), 0x400);
}

static void stress(Sim &s) {
    s.reset();
    std::mt19937 rng(0x621);
    Word pc = 0;
    unsigned consumed = 0;
    for (unsigned i = 0; i < 30000; ++i) {
        bool ready = rng() % 4 != 0, reply = rng() % 3 != 0;
        if (rng() % 53 == 0) {
            pc = 4 * (rng() % 1024);
            s.redirect(pc, ready, reply);
        } else {
            for (auto packet : s.tick(rng() % (FETCH_WIDTH + 1), ready, reply)) {
                s.checkSequential(packet, pc);
                pc += 4;
                ++consumed;
            }
        }
    }
    CHECK(consumed > 4000);
    std::printf("PASS width=%d ways=%d line=%d history=%d cycles=%u random_packets=%u\n",
                FETCH_WIDTH, ICACHE_WAYS, LINE_BYTES, HISTORY_BITS, cycle, consumed);
}

int main() {
    Sim s;
    refillAndRecovery(s);
    hitsAndConflicts(s);
    controlFlow(s);
    faults(s);
    stress(s);
}
