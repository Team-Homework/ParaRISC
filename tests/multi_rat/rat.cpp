#include "VRAT.h"
#include <algorithm>
#include <array>
#include <cstdio>
#include <cstdlib>
#include <random>

static unsigned cycle = 0;
#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "cycle %u, line %d: %s\n", cycle, __LINE__, #cond); \
    std::exit(1); \
} } while (0)

// 用 generation * ROB + index 编码完整 tag。-1 表示无映射，0 是合法 tag。
using Table = std::array<int, 32>;
struct Update {
    int rd = 0, tag = 0;
    bool valid = false, writes = false;
    bool writer() const { return valid && writes && rd != 0; }
};
struct Inputs {
    Update dispatch[2], retire[2];
    std::array<int, 4> rs{};
    bool flush = false, reset = false;
};

struct Model {
    Table map;

    void advance(const Inputs &in) {
        if (in.reset || in.flush) {
            map.fill(-1);
            return;
        }
        for (int i = 0; i < COMMIT; ++i) {
            auto t = in.retire[i];
            if (!t.writer()) continue;
            if (map[t.rd] == t.tag) map[t.rd] = -1;
        }
        for (int i = 0; i < DISPATCH; ++i) {
            auto w = in.dispatch[i];
            if (w.writer()) map[w.rd] = w.tag;
        }
    }
};

struct Sim {
    VRAT dut;
    Model model{};

    void drive(const Inputs &in) {
        dut.reset = in.reset;
        dut.io_flush = in.flush;
#define DRIVE(port, update) \
        dut.port##_valid = update.valid; \
        dut.port##_writes = update.writes; \
        dut.port##_rd = update.rd; \
        dut.port##_tag_index = update.tag % ROB; \
        dut.port##_tag_generation = update.tag / ROB
        DRIVE(io_dispatch_0, in.dispatch[0]);
        DRIVE(io_retire_0, in.retire[0]);
#if DISPATCH == 2
        DRIVE(io_dispatch_1, in.dispatch[1]);
#endif
#if COMMIT == 2
        DRIVE(io_retire_1, in.retire[1]);
#endif
#undef DRIVE
    }

    void checkSources(const std::array<int, 4> &rs, const Inputs &in) {
        dut.io_rs_0_0 = rs[0];
        dut.io_rs_0_1 = rs[1];
#if DISPATCH == 2
        dut.io_rs_1_0 = rs[2];
        dut.io_rs_1_1 = rs[3];
#endif
        dut.eval();
        auto check = [&](int port, bool mapped, int index, int generation, bool intra) {
            auto first = in.dispatch[0];
            bool bypass = port >= 2 && first.writer() && first.rd == rs[port];
            int tag = bypass ? first.tag : model.map[rs[port]];
            if (in.flush || in.reset) {
                tag = -1;
                bypass = false;
            }
            CHECK(intra == bypass);
            CHECK(mapped == (tag >= 0));
            CHECK(index == std::max(tag, 0) % ROB);
            CHECK(generation == std::max(tag, 0) / ROB);
        };
#define SOURCE(n, port) check(n, dut.port##_mapped, dut.port##_tag_index, \
                              dut.port##_tag_generation, dut.port##_intraGroup)
        SOURCE(0, io_sources_0_0);
        SOURCE(1, io_sources_0_1);
#if DISPATCH == 2
        SOURCE(2, io_sources_1_0);
        SOURCE(3, io_sources_1_1);
#endif
#undef SOURCE
    }

    void step(const Inputs &in) {
        ++cycle;
        dut.clock = 0;
        drive(in);
        checkSources(in.rs, in); // 时钟沿前验证旧映射和同组旁路
        dut.clock = 1;
        dut.eval();
        model.advance(in);

        // 关闭写入并组合遍历 32 个寄存器，不推进硬件时钟。
        drive({});
        for (int r = 0; r < 32; r += 2 * DISPATCH)
            checkSources({r, r + 1, r + 2, r + 3}, {});
    }
};

static void directed(Sim &s) {
    Inputs in;
    in.reset = true;
    s.step(in);
    in = {};
    in.dispatch[0] = {0, 1, true, true};
    in.dispatch[1] = {5, 2, true, false};
    s.step(in);

    // lane 0 写 x5，lane 1 同时读取两次 x5 并覆盖它（组内 RAW + WAW）。
    in = {};
    in.dispatch[0] = {5, 0, true, true};
    in.dispatch[1] = {5, 1, true, true};
    in.rs = {5, 0, 5, 5};
    s.step(in);
    CHECK(s.model.map[5] == (DISPATCH == 2 ? 1 : 0));

    // 同 index 不同 generation 的退休不能清掉更新的映射。
    in = {};
    in.retire[0] = {5, ROB, true, true};
    s.step(in);
    CHECK(s.model.map[5] == (DISPATCH == 2 ? 1 : 0));

    // 同拍退休和重新分配，旧值依然从 ROB 读取，时钟沿后保留新 tag。
    in = {};
    in.rs = {5, 5, 5, 0};
    in.retire[0] = {5, DISPATCH == 2 ? 1 : 0, true, true};
    in.dispatch[0] = {5, ROB, true, true};
    in.dispatch[1] = {6, 2, true, true};
    s.step(in);
    CHECK(s.model.map[5] == ROB);

    // 全局 flush 清空所有映射并忽略同拍分派。
    in = {};
    in.flush = true;
    in.dispatch[0] = {7, 3, true, true};
    s.step(in);
    CHECK(s.model.map[5] == -1 && s.model.map[7] == -1);
}

static void randomized(Sim &s) {
    std::mt19937 rng(0x524154);
    auto pick = [&](unsigned n) { return int(rng() % n); };
    for (unsigned i = 0; i < 10000; ++i) {
        Inputs in;
        in.reset = pick(401) == 0;
        in.flush = pick(113) == 0;
        for (int &r : in.rs) r = pick(32);
        for (auto &w : in.dispatch)
            w = {pick(32), pick(ROB << GEN_BITS), pick(5) != 0, pick(4) != 0};
        if (pick(2)) in.rs[2] = in.dispatch[0].rd;
        if (pick(3) == 0) in.dispatch[1].rd = in.dispatch[0].rd;
        for (auto &t : in.retire) {
            int rd = pick(32);
            int tag = s.model.map[rd];
            if (tag < 0 || pick(3) == 0) tag = pick(ROB << GEN_BITS);
            t = {rd, tag, pick(4) != 0, pick(4) != 0};
        }
        s.step(in);
    }
}

int main() {
    Sim sim;
    directed(sim);
    randomized(sim);
    std::printf("PASS dispatch=%d commit=%d rob=%d generation=%d cycles=%u\n",
                DISPATCH, COMMIT, ROB, GEN_BITS, cycle);
}
