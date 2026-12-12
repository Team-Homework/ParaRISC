#if JOINT
#include "VRename.h"
using Device = VRename;
#else
#include "VARF.h"
using Device = VARF;
#endif
#include <array>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <random>

static unsigned cycle = 0;
#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "cycle %u, line %d: %s\n", cycle, __LINE__, #cond); \
    std::exit(1); \
} } while (0)

struct Write {
    unsigned rd = 0;
    uint32_t data = 0;
    int tag = 0;  // generation * ROB + index
    bool valid = false, writes = false;
    bool enabled() const { return valid && writes && rd != 0; }
};

struct Inputs {
    Write dispatch[2], retire[2];
    std::array<unsigned, 4> rs{5, 6, 5, 0};
    bool reset = false, flush = false, save = false, restore = false;
};

struct Sim {
    Device dut;
    std::array<uint32_t, 32> arf{};
    std::array<int, 32> producer{}, saved{};
    bool live = false;

    void drive(const Inputs &in) {
        dut.reset = in.reset;
        const auto &a = in.retire[0];
        dut.io_retire_0_valid = a.valid;
        dut.io_retire_0_writes = a.writes;
        dut.io_retire_0_rd = a.rd;
        dut.io_retire_0_data = a.data;
#if COMMIT == 2
        const auto &b = in.retire[1];
        dut.io_retire_1_valid = b.valid;
        dut.io_retire_1_writes = b.writes;
        dut.io_retire_1_rd = b.rd;
        dut.io_retire_1_data = b.data;
#endif
#if JOINT
        dut.io_retire_0_tag_index = a.tag % ROB;
        dut.io_retire_0_tag_generation = a.tag / ROB;
#if COMMIT == 2
        dut.io_retire_1_tag_index = b.tag % ROB;
        dut.io_retire_1_tag_generation = b.tag / ROB;
#endif
        const auto &first = in.dispatch[0];
        dut.io_dispatch_0_valid = first.valid;
        dut.io_dispatch_0_writes = first.writes;
        dut.io_dispatch_0_rd = first.rd;
        dut.io_dispatch_0_tag_index = first.tag % ROB;
        dut.io_dispatch_0_tag_generation = first.tag / ROB;
#if DISPATCH == 2
        const auto &second = in.dispatch[1];
        dut.io_dispatch_1_valid = second.valid;
        dut.io_dispatch_1_writes = second.writes;
        dut.io_dispatch_1_rd = second.rd;
        dut.io_dispatch_1_tag_index = second.tag % ROB;
        dut.io_dispatch_1_tag_generation = second.tag / ROB;
#endif
        dut.io_flush = in.flush;
        dut.io_save_valid = in.save;
        dut.io_save_bits_slot = dut.io_save_bits_lane = 0;
        dut.io_restore_valid = in.restore;
        dut.io_restore_bits = dut.io_release = 0;
#endif
    }

    void check(const Inputs &in) {
        const auto &rs = in.rs;
        dut.io_rs_0_0 = rs[0];
        dut.io_rs_0_1 = rs[1];
#if DISPATCH == 2
        dut.io_rs_1_0 = rs[2];
        dut.io_rs_1_1 = rs[3];
#endif
        dut.eval();
        CHECK(dut.io_architectural_0_0 == arf[rs[0]]);
        CHECK(dut.io_architectural_0_1 == arf[rs[1]]);
#if DISPATCH == 2
        CHECK(dut.io_architectural_1_0 == arf[rs[2]]);
        CHECK(dut.io_architectural_1_1 == arf[rs[3]]);
#endif
#if JOINT
        CHECK(dut.io_checkpointValid == unsigned(live));
        auto source = [&](int port, bool mapped, int index, int generation, bool intra) {
            const auto &first = in.dispatch[0];
            bool blocked = in.reset || in.flush || in.restore;
            bool bypass = !blocked && port >= 2 && first.enabled() && first.rd == rs[port];
            int tag = blocked ? -1 : (bypass ? first.tag : producer[rs[port]]);
            CHECK(mapped == (tag >= 0));
            CHECK(intra == bypass);
            CHECK(generation * ROB + index == (mapped ? tag : 0));
        };
#define SOURCE(i, p) source(i, dut.p##_mapped, dut.p##_tag_index, dut.p##_tag_generation, dut.p##_intraGroup)
        SOURCE(0, io_sources_0_0);
        SOURCE(1, io_sources_0_1);
#if DISPATCH == 2
        SOURCE(2, io_sources_1_0);
        SOURCE(3, io_sources_1_1);
#endif
#undef SOURCE
#endif
    }

    void advance(const Inputs &in) {
        // 顺序执行退休写操作。ARF 始终保留最后一次提交，RAT 只清理对应的生产者。
        for (int i = 0; i < COMMIT; ++i) {
            const auto &w = in.retire[i];
            if (!w.enabled()) continue;
            arf[w.rd] = w.data;
            if (producer[w.rd] == w.tag) producer[w.rd] = -1;
            if (live && saved[w.rd] == w.tag) saved[w.rd] = -1;
        }
        if (in.reset) arf.fill(0);
        if (in.reset || in.flush) {
            producer.fill(-1);
            live = false;
        } else if (in.restore) {
            CHECK(live);
            producer = saved;
            live = false;
        } else {
            for (int i = 0; i < DISPATCH; ++i) {
                const auto &w = in.dispatch[i];
                if (w.enabled()) producer[w.rd] = w.tag;
                // 联合测试只用 lane 0 的槽 0，多层快照由 multi_rat 单独覆盖。
                if (i == 0 && in.save) {
                    saved = producer;
                    live = true;
                }
            }
        }
    }

    void step(const Inputs &in) {
        dut.clock = 0;
        drive(in);
        if (cycle) check(in);  // 首次复位前不假定寄存器上电值
        else dut.eval();
        dut.clock = 1;
        dut.eval();
        advance(in);
        dut.clock = 0;
        Inputs idle;
        drive(idle);
        idle.rs = in.rs;
        check(idle);
        // 组合读遍历所有行，也能发现写译码误伤其他寄存器的情况。
        for (unsigned r = 0; r < 32; r += 2 * DISPATCH) {
            idle.rs = {r, r + 1, r + 2, r + 3};
            check(idle);
        }
        ++cycle;
    }
};

static void directed(Sim &sim) {
    Inputs in;
    in.reset = true;
    in.retire[0] = {5, 0xffffffff, 0, true, true};
    sim.step(in);
    in = {};
    in.retire[0] = {0, 123, 0, true, true};
    sim.step(in);
    in.retire[0] = {5, 456, 0, false, true};
    in.retire[1] = {6, 789, 1, true, false};
    sim.step(in);

    // 同组 RAW 和连续 WAW。老写者退休时，ARF 更新，年轻的映射仍在。
    const Write a{5, 0x80000001, 0, true, true}, b{5, 0x12345678, 1, true, true};
    in = {};
    in.dispatch[0] = a;
    in.dispatch[1] = b;
    sim.step(in);
    in = {};
    if (DISPATCH == 1) {
        in.dispatch[0] = b;
        sim.step(in);
        in = {};
    }
    in.retire[0] = a;
    sim.step(in);
    in.retire[0] = b;
    sim.step(in);
    if (COMMIT == 2) {
        in.retire[0] = {5, 10, 2, true, true};
        in.retire[1] = {6, 20, 3, true, true};
        sim.step(in);
        in.retire[1] = {5, 30, 4, true, true};
        sim.step(in);
        in.retire[0].data = 40;
        in.retire[1].writes = false;
        sim.step(in);
    }

    // 分支保存后，错误路径覆盖 x5。恢复与较老写者退休同拍，不能复活旧 tag。
    in = {};
    in.dispatch[0] = a;
    sim.step(in);
    in.dispatch[0] = {6, 44, 1, true, true};
    in.save = true;
    sim.step(in);
    in = {};
    in.dispatch[0] = {5, 99, 2, true, true};
    sim.step(in);
    in = {};
    in.restore = true;
    in.retire[0] = a;
    sim.step(in);
    in = {};
    in.flush = true;
    in.retire[0] = {6, 44, 1, true, true};
    sim.step(in);
    in.reset = true;
    sim.step(in);
}

int main() {
    Sim sim;
    directed(sim);
    std::mt19937 rng(0x415246);
    std::deque<Write> rob;
    int next = 0;
    for (unsigned n = 0; n < 10000; ++n) {
        Inputs in;
        for (auto &r : in.rs) r = rng() % 32;
        in.reset = rng() % 503 == 0;
        in.flush = rng() % 83 == 0;
        // 保持退休顺序，频繁复用低编号寄存器和 ROB 槽位。
        for (int i = 0; i < COMMIT && !rob.empty() && rng() % 4; ++i) {
            in.retire[i] = rob.front();
            rob.pop_front();
        }
        if (in.reset || in.flush) {
            rob.clear();
        } else {
            for (int i = 0; i < DISPATCH && rob.size() < ROB && rng() % 5; ++i) {
                unsigned rd = rng() % (rng() % 2 ? 32 : 4);
                Write w{rd, uint32_t(rng()), next, true, rng() % 5 != 0};
                in.dispatch[i] = w;
                rob.push_back(w);
                next = (next + 1) % (ROB << GEN_BITS);
            }
        }
        sim.step(in);
    }
    sim.dut.final();
    std::printf("PASS %s dispatch=%d commit=%d cycles=%u\n",
                JOINT ? "Rename" : "ARF", DISPATCH, COMMIT, cycle);
}
