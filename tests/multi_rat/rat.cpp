#include "VRAT.h"
#include <algorithm>
#include <array>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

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
    int save = -1, lane = 0, restore = -1;
    unsigned release = 0;
    bool flush = false, reset = false;
};
struct Snapshot {
    int slot;
    Table map;
};

// 软件模型用有序列表表示分支年龄，独立于 RTL 的位掩码实现。
struct Model {
    Table map;
    std::vector<Snapshot> branches;

    unsigned live() const {
        unsigned mask = 0;
        for (const auto &b : branches) mask |= 1u << b.slot;
        return mask;
    }

    void advance(const Inputs &in) {
        if (in.reset || in.flush) {
            map.fill(-1);
            branches.clear();
            return;
        }
        for (int i = 0; i < COMMIT; ++i) {
            auto t = in.retire[i];
            if (!t.writer()) continue;
            if (map[t.rd] == t.tag) map[t.rd] = -1;
            for (auto &b : branches)
                if (b.map[t.rd] == t.tag) b.map[t.rd] = -1;
        }
        if (in.restore >= 0) {
            auto restored = std::find_if(branches.begin(), branches.end(),
                [&](const Snapshot &b) { return b.slot == in.restore; });
            CHECK(restored != branches.end());
            map = restored->map;
            branches.erase(restored, branches.end());
        }
        branches.erase(std::remove_if(branches.begin(), branches.end(),
            [&](const Snapshot &b) { return in.release & (1u << b.slot); }), branches.end());
        if (in.restore >= 0) return;
        for (int i = 0; i < DISPATCH; ++i) {
            auto w = in.dispatch[i];
            if (w.writer()) map[w.rd] = w.tag;
            if (in.save >= 0 && i == in.lane) branches.push_back({in.save, map});
        }
    }
};

struct Sim {
    VRAT dut;
    Model model{};

    void drive(const Inputs &in) {
        dut.reset = in.reset;
        dut.io_flush = in.flush;
        dut.io_save_valid = in.save >= 0;
        dut.io_save_bits_slot = std::max(in.save, 0);
        dut.io_save_bits_lane = in.lane;
        dut.io_restore_valid = in.restore >= 0;
        dut.io_restore_bits = std::max(in.restore, 0);
        dut.io_release = in.release;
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
            if (in.flush || in.reset || in.restore >= 0) {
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
        CHECK(dut.io_checkpointValid == model.live());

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

    // lane 0 写 x5 并保存，lane 1 同时读取两次 x5 并覆盖它。快照只保留第一条。
    in = {};
    in.dispatch[0] = {5, 0, true, true};
    in.dispatch[1] = {5, 1, true, true};
    in.rs = {5, 0, 5, 5};
    in.save = 0;
    s.step(in);
    in = {};
    in.restore = 0;
    in.dispatch[0] = {5, 3, true, true};
    in.retire[0] = {5, ROB, true, true}; // 同一 index 的不同 generation
    s.step(in);
    CHECK(s.model.map[5] == 0);

    // 同拍退休和重新分配，旧值依然从 ROB 读取，时钟沿后保留新 tag。
    in = {};
    in.rs = {5, 5, 5, 0};
    in.retire[0] = {5, 0, true, true};
    in.dispatch[0] = {5, ROB, true, true};
    in.dispatch[1] = {6, 2, true, true};
    in.save = 0;
    in.lane = DISPATCH - 1;
    s.step(in);
    in = {};
    in.dispatch[0] = {5, 3, true, true};
    in.retire[0] = {5, 0, true, true};
    s.step(in);
    in = {};
    in.restore = 0;
    in.retire[0] = {5, ROB, true, true};
    in.retire[1] = {6, 2, true, true};
    s.step(in);
    CHECK(s.model.map[5] == -1);

    // 无目的寄存器的分支也要保存快照。冻结期间退休的写者不能在恢复时复活。
    in = {};
    in.dispatch[0] = {7, 3, true, true};
    s.step(in);
    in.dispatch[0] = {8, 4, true, DISPATCH == 2};
    in.dispatch[1] = {8, 5, true, false};
    in.save = 0;
    in.lane = DISPATCH - 1;
    s.step(in);
    in = {};
    in.retire[0] = {7, 3, true, true};
    in.dispatch[0] = {8, 6, true, true};
    s.step(in);
    in = {};
    in.restore = 0;
    s.step(in);
    CHECK(s.model.map[7] == -1 && s.model.map[8] == (DISPATCH == 2 ? 4 : -1));

    // 释放后重用槽 0，此时它比槽 1 更年轻。恢复槽 1 必须一并撤销槽 0。
    if (SLOTS >= 2) {
        in = {};
        in.dispatch[0] = {1, 1, true, true};
        in.save = 0;
        s.step(in);
        in.dispatch[0] = {1, 2, true, true};
        in.save = 1;
        s.step(in);
        in.release = 1;
        in.save = 0;
        in.dispatch[0] = {1, 3, true, true};
        s.step(in);
        in = {};
        in.restore = 1;
        s.step(in);
        CHECK(s.model.live() == 0 && s.model.map[1] == 2);
    }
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
        auto &branches = s.model.branches;
        if (!branches.empty() && pick(5) == 0)
            in.restore = branches[pick(branches.size())].slot;
        if (!branches.empty() && pick(4) == 0)
            in.release = 1u << branches[pick(branches.size())].slot;
        int slot = pick(SLOTS);
        if (pick(2) && !(s.model.live() & ~in.release & (1u << slot))) {
            in.save = slot;
            in.lane = pick(DISPATCH);
            in.dispatch[in.lane].valid = true;
        }
        s.step(in);
    }
}

int main() {
    Sim sim;
    directed(sim);
    randomized(sim);
    std::printf("PASS dispatch=%d commit=%d rob=%d generation=%d snapshots=%d cycles=%u\n",
                DISPATCH, COMMIT, ROB, GEN_BITS, SLOTS, cycle);
}
