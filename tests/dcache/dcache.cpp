#include "VDCacheHarness.h"
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <random>
#include <unordered_map>
#include <vector>

static unsigned cycle = 0;
#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "%d-way cycle %u line %d: %s\n", WAYS, cycle, __LINE__, #cond); \
    std::exit(1); \
} } while (0)

using Word = uint32_t;
constexpr Word Base = 0x10000, Exit = 0x80000000, PC = 0x40;
constexpr unsigned LineWords = LINE_BYTES / 4;
struct Tag { unsigned index, generation; };
struct Read { Word data; unsigned due; bool error; };
struct Write { Word addr, data, mask; };

// ISA 侧独立计算期望结果，避免使用被测电路给出的字节选择信号。
Word loadValue(Word word, Word addr, unsigned fn) {
    Word v = word >> ((addr & 3) * 8);
    switch (fn) {
        case 0: return int8_t(v);
        case 1: return int16_t(v);
        case 2: return v;
        case 4: return v & 255;
        case 5: return v & 65535;
        default: std::abort();
    }
}

struct Sim {
    VDCacheHarness d;
    std::mt19937 rng{0xdca2026};
    std::unordered_map<Word, Word> ram;
    std::vector<Word> reads;
    std::vector<Write> writes;
    std::deque<Read> responses;
    Write wr{};
    bool haveAW = false, haveW = false, pendingB = false;
    bool ar = true, aw = true, w = true, randomStalls = false;
    unsigned latency = 3, bDue = 0;
    Word badRead = ~0u;
    bool badWrite = false;
    unsigned ifetches = 0, misses = 0, broadcasts = 0, confirms = 0, faults = 0;
    bool heldAr = false, heldAw = false, heldW = false;
    Word oldAr = 0, oldAw = 0, oldData = 0, oldMask = 0;

    Word word(Word addr) const {
        addr &= ~3u;
        if (addr < Base) return 0x13; // 前端始终读取 ADDI x0,x0,0。
        auto it = ram.find(addr);
        return it == ram.end() ? (addr ^ 0x80a17ffeu) : it->second;
    }

    void settle() {
        d.io_axi_arready = ar;
        d.io_axi_awready = aw;
        d.io_axi_wready = w;
        d.io_axi_rvalid = !responses.empty() && responses.front().due <= cycle;
        d.io_axi_rdata = d.io_axi_rvalid ? responses.front().data : 0xdeadbeef;
        d.io_axi_rresp = d.io_axi_rvalid && responses.front().error ? 2 : 0;
        d.io_axi_bvalid = pendingB && bDue <= cycle;
        d.io_axi_bresp = badWrite ? 2 : 0;
        d.eval();
    }

    void edge() {
        d.clock = 1;
        d.eval();
        d.clock = 0;
        ++cycle;
        if (randomStalls) {
            ar = (rng() % 3) != 0;
            aw = (rng() % 3) != 0;
            w = (rng() % 3) != 0;
            d.io_allowLoad = rng() & 1;
            d.io_retire_ready = rng() & 1;
        }
        settle();
    }

    void reset() {
        d.reset = 1;
        d.io_issue_valid = d.io_allocate_valid = d.io_branch_valid = d.io_pop = 0;
        d.io_stop = d.io_allowLoad = d.io_retire_ready = 1;
        randomStalls = badWrite = false;
        badRead = ~0u;
        latency = 3;
        ar = aw = w = true;
        heldAr = heldAw = heldW = haveAW = haveW = pendingB = false;
        responses.clear();
        settle();
        CHECK(!d.io_axi_arvalid && !d.io_axi_awvalid && !d.io_axi_wvalid);
        CHECK(!d.io_axi_rready && !d.io_axi_bready && !d.io_issue_ready);
        CHECK(!d.io_load_valid && !d.io_storeComplete_valid && !d.io_fault_valid);
        edge();
        d.reset = 0;
        settle();
        CHECK(d.io_idle);
    }

    // 独立接收 AW 和 W。外存只有在两半都到达时才执行一次写，B 再延迟返回。
    void step() {
        settle();
        if (heldAr) CHECK(d.io_axi_arvalid && d.io_axi_araddr == oldAr);
        if (heldAw) CHECK(d.io_axi_awvalid && d.io_axi_awaddr == oldAw);
        if (heldW) CHECK(d.io_axi_wvalid && d.io_axi_wdata == oldData && d.io_axi_wstrb == oldMask);
        heldAr = d.io_axi_arvalid && !ar;
        heldAw = d.io_axi_awvalid && !aw;
        heldW = d.io_axi_wvalid && !w;
        oldAr = d.io_axi_araddr;
        oldAw = d.io_axi_awaddr;
        oldData = d.io_axi_wdata;
        oldMask = d.io_axi_wstrb;
        if (d.io_axi_rvalid && d.io_axi_rready) responses.pop_front();
        if (d.io_axi_bvalid && d.io_axi_bready) pendingB = false;
        if (d.io_axi_arvalid && ar) {
            CHECK((oldAr & 3) == 0 && oldAr < 0x10000000);
            if (oldAr < Base) ++ifetches;
            else reads.push_back(oldAr);
            responses.push_back({word(oldAr), cycle + latency, oldAr == badRead});
        }
        if (d.io_axi_awvalid && aw) {
            CHECK(!haveAW && !pendingB && (oldAw & 3) == 0);
            haveAW = true;
            wr.addr = oldAw;
        }
        if (d.io_axi_wvalid && w) {
            CHECK(!haveW && !pendingB);
            haveW = true;
            wr.data = oldData;
            wr.mask = oldMask;
        }
        if (haveAW && haveW) {
            writes.push_back(wr);
            if (wr.addr == Exit) {
                CHECK(wr.mask == 15 && responses.empty() && !d.io_axi_arvalid);
            } else if (!badWrite) {
                CHECK(wr.addr < 0x10000000);
                Word mask = 0;
                for (unsigned i = 0; i < 4; ++i)
                    if (wr.mask & (1u << i)) mask |= 255u << (8 * i);
                ram[wr.addr] = (word(wr.addr) & ~mask) | (wr.data & mask);
            }
            haveAW = haveW = false;
            pendingB = true;
            bDue = cycle + latency;
        }
        if (d.io_fetch_valid) CHECK(!d.io_fetch_bits_fault && d.io_fetch_bits_inst == 0x13);
        if (d.io_authorize) CHECK(d.io_issue_valid && d.io_issue_ready);
        if (d.io_storeComplete_valid) CHECK(!haveAW && !haveW && !pendingB);
        misses += d.io_miss;
        broadcasts += d.io_writeback_valid;
        confirms += d.io_storeComplete_valid;
        faults += d.io_fault_valid;
        edge();
    }

    template<class Predicate> void waitFor(Predicate ready) {
        settle();
        for (int i = 0; !ready(); ++i) { CHECK(i < 500); step(); }
    }

    Tag allocate(bool store, bool branch = false) {
        d.io_allocate_valid = 1;
        d.io_allocate_bits_pc = PC;
        d.io_allocate_bits_predictedNext = PC + 4;
        d.io_allocate_bits_rd = 5;
        d.io_allocate_bits_writesRd = !store && !branch;
        d.io_allocate_bits_isStore = store;
        d.io_allocate_bits_isControl = branch;
        settle();
        CHECK(d.io_allocate_ready);
        Tag t{d.io_allocationTag_index, d.io_allocationTag_generation};
        step();
        d.io_allocate_valid = 0;
        return t;
    }

    // 用负立即数 -12 覆盖 I/S 两种译码，Execute 必须从基址算回目标地址。
    void present(Tag t, Word addr, unsigned fn, bool store, Word data = 0) {
        constexpr Word imm = 0xff4;
        d.io_issue_valid = 1;
        d.io_issue_bits_tag_index = t.index;
        d.io_issue_bits_tag_generation = t.generation;
        d.io_issue_bits_inst = (fn << 12) | (store ?
            ((imm >> 5) << 25) | ((imm & 31) << 7) | 0x23u : (imm << 20) | 0x03u);
        d.io_issue_bits_a = addr + 12;
        d.io_issue_bits_b = data;
        d.io_issue_bits_pc = PC;
        settle();
    }

    void issue(Tag t, Word addr, unsigned fn, bool store = false, Word data = 0) {
        present(t, addr, fn, store, data);
        waitFor([&] { return d.io_issue_ready; });
        CHECK(bool(d.io_authorize) == store);
        step();
        d.io_issue_valid = 0;
        settle();
    }

    void branch(Tag t) {
        d.io_branch_valid = 1;
        d.io_branch_bits_tag_index = t.index;
        d.io_branch_bits_tag_generation = t.generation;
        d.io_branch_bits_actualNext = 0x200;
        d.io_branch_bits_taken = 1;
        step();
        d.io_branch_valid = 0;
        settle();
        CHECK(d.io_redirect_valid && d.io_redirect_bits == 0x200);
        CHECK(!d.io_issue_ready && !d.io_load_valid && !d.io_writeback_valid);
        step();
        d.io_issue_valid = 0;
        settle();
    }

    // 检查一次正常访存的分配、发射、完成、退休以及整行回填的地址顺序。
    bool access(Word addr, unsigned fn = 2, bool store = false, Word data = 0) {
        const Word expected = store ? 0 : loadValue(word(addr), addr, fn);
        const auto r = reads.size(), w0 = writes.size();
        const auto m = misses, wb = broadcasts, ack = confirms, err = faults;
        Tag t = allocate(store);
        issue(t, addr, fn, store, data);
        bool miss = misses != m;
        if (!store && !miss) CHECK(d.io_load_valid); // N+1 命中
        for (unsigned n = 0; ; ++n) {
            CHECK(n < 500 && !d.io_fault_valid);
            if (d.io_load_valid) {
                CHECK(!store && d.io_load_bits_data == expected);
                CHECK(d.io_load_bits_tag_index == t.index && d.io_load_bits_tag_generation == t.generation);
                CHECK(d.io_load_bits_actualNext == PC + 4 && !d.io_load_bits_taken);
            }
            if (d.io_storeComplete_valid) {
                CHECK(store && d.io_storeComplete_bits_index == t.index);
                CHECK(d.io_storeComplete_bits_generation == t.generation);
            }
            if (d.io_retire_valid && d.io_retire_ready) {
                CHECK(d.io_retire_bits_tag_index == t.index && d.io_retire_bits_tag_generation == t.generation);
                CHECK(d.io_retire_bits_data == expected);
                step();
                break;
            }
            step();
        }
        waitFor([&] { return d.io_dataIdle; });
        CHECK(broadcasts == wb + !store && confirms == ack + store && faults == err);
        CHECK(misses == m + miss && reads.size() == r + (miss ? LineWords : 0));
        CHECK(writes.size() == w0 + store);
        if (store) {
            CHECK(!miss && writes.back().addr == (addr & ~3u));
            CHECK(writes.back().mask == (((1u << (1u << fn)) - 1) << (addr & 3)));
            CHECK(writes.back().data == (data << (8 * (addr & 3))));
        }
        if (miss) {
            Word base = addr & ~(LINE_BYTES - 1u);
            for (unsigned i = 0; i < LineWords; ++i)
                CHECK(reads[r + i] == base + (((addr & ~3u) + i * 4) % LINE_BYTES));
        }
        return miss;
    }
};

static void linesAndLanes(Sim &s) {
    s.reset();
    Word last = Base + LINE_BYTES - 4;
    CHECK(s.access(last));
    for (unsigned i = 0; i < LineWords; ++i) CHECK(!s.access(Base + 4 * i));
    for (unsigned i = 0; i < 4; ++i) {
        CHECK(!s.access(Base + i, 0, true, 0x80 + i));
        CHECK(!s.access(Base + i, 0));
        CHECK(!s.access(Base + i, 4));
        CHECK(!s.access(Base));
    }
    for (unsigned i : {0u, 2u}) {
        CHECK(!s.access(Base + i, 1, true, 0x80ff + i));
        CHECK(!s.access(Base + i, 1));
        CHECK(!s.access(Base + i, 5));
        CHECK(!s.access(Base));
    }
    CHECK(!s.access(Base, 2, true, 0x12345678));
    CHECK(!s.access(Base));
    CHECK(!s.access(Base + LINE_BYTES, 2, true, 0xaabbccdd));
    CHECK(s.access(Base + LINE_BYTES)); // Store miss 未分配
    CHECK(s.access(0x0ffffffc)); // RAM 最后一字，回绕不能越界

    s.reset();
    constexpr Word stride = CACHE_BYTES / WAYS;
    for (unsigned i = 0; i < WAYS; ++i) CHECK(s.access(Base + i * stride));
    for (unsigned i = 0; i < WAYS; ++i) CHECK(!s.access(Base + i * stride));
    CHECK(s.access(Base + WAYS * stride));
    for (unsigned i = 1; i <= WAYS; ++i) CHECK(!s.access(Base + i * stride));
    CHECK(s.access(Base));
}

// 首个缺失先取目标字。同一行的其他 Load 可以合并，不能重复发整行请求。
static void criticalWord(Sim &s) {
    s.reset();
    auto &d = s.d;
    const auto n = s.misses;
    const auto reads = s.reads.size();
    s.latency = 14;
    Tag first = s.allocate(false);
    s.issue(first, Base + 4, 2);
    s.waitFor([&] { return !s.responses.empty(); });
    s.ar = false;
    Tag second = s.allocate(false);
    s.issue(second, Base, 2);
    s.waitFor([&] { return d.io_load_valid; });
    CHECK(d.io_load_bits_tag_index == first.index && d.io_load_bits_data == s.word(Base + 4));
    s.step();
    CHECK(d.io_retire_valid && d.io_retire_bits_tag_index == first.index);
    s.ar = true;
    s.waitFor([&] { return d.io_load_valid; });
    CHECK(d.io_load_bits_tag_index == second.index && d.io_load_bits_data == s.word(Base));
    s.step();
    CHECK(d.io_retire_valid && d.io_retire_bits_tag_index == second.index);
    s.step();
    s.waitFor([&] { return d.io_dataIdle; });
    CHECK(s.misses == n + 1 && s.reads.size() == reads + LineWords);
}

static void recovery(Sim &s) {
    auto &d = s.d;
    s.reset();
    auto wb = s.broadcasts;
    auto writes = s.writes.size();
    Tag branch = s.allocate(false, true);
    Tag store = s.allocate(true);
    s.present(store, Exit, 2, true, 123);
    for (int i = 0; i < 5; ++i) { CHECK(!d.io_issue_ready && !d.io_authorize); s.step(); }
    s.branch(branch);
    CHECK(s.writes.size() == writes && !d.io_axi_awvalid && !d.io_axi_wvalid);

    // 回包晚于 redirect，新分配立即复用被撤销的槽。只允许新一代写回。
    s.latency = 24;
    branch = s.allocate(false, true);
    Tag stale = s.allocate(false);
    s.issue(stale, Base, 2);
    s.waitFor([&] { return !s.responses.empty(); });
    s.branch(branch);
    Tag fresh = s.allocate(false);
    CHECK(fresh.index == stale.index && fresh.generation != stale.generation);
    s.issue(fresh, Base + 4, 2);
    s.waitFor([&] { return d.io_writeback_valid; });
    CHECK(d.io_writeback_bits_tag_generation == fresh.generation);
    CHECK(d.io_writeback_bits_data == s.word(Base + 4) && s.broadcasts == wb);
    s.step();
    CHECK(d.io_retire_valid);
    s.step();

    // 命中结果背压多拍，下一拍分支退休。重定向必须组合屏蔽已锁存的结果。
    branch = s.allocate(false, true);
    d.io_allowLoad = 0;
    s.issue(s.allocate(false), Base, 2);
    for (int i = 0; i < 5; ++i) {
        CHECK(d.io_load_valid && d.io_load_bits_data == s.word(Base) && !d.io_writeback_valid);
        s.step();
    }
    s.branch(branch);
    d.io_allowLoad = 1;
    s.step();
    s.waitFor([&] { return d.io_idle; });
    CHECK(s.broadcasts == wb + 1);

    // 让第一笔 R 握手与重定向同拍，错误响应也不应作为新路径的 fault 上报。
    auto faults = s.faults;
    s.badRead = Base + LINE_BYTES;
    branch = s.allocate(false, true);
    s.issue(s.allocate(false), s.badRead, 2);
    s.waitFor([&] { return !s.responses.empty() && s.responses.front().due == cycle + 1; });
    s.branch(branch);
    s.waitFor([&] { return d.io_dataIdle; });
    CHECK(s.faults == faults && s.broadcasts == wb + 1);
    s.badRead = ~0u;
    CHECK(s.access(Base + LINE_BYTES));
}

static void writesAndReset(Sim &s) {
    auto &d = s.d;
    for (bool awFirst : {true, false}) {
        s.reset();
        Tag t = s.allocate(true);
        s.present({t.index, t.generation ^ 1}, Base, 2, true);
        CHECK(!d.io_issue_ready && !d.io_authorize);
        s.step();
        s.aw = awFirst;
        s.w = !awFirst;
        auto n = s.writes.size();
        s.issue(t, Base, 2, true, 0x807f3a01);
        s.waitFor([&] { return s.haveAW || s.haveW; });
        for (int i = 0; i < 8; ++i) {
            CHECK(!d.io_retire_valid && !d.io_storeComplete_valid && !d.io_authorize);
            CHECK(bool(d.io_axi_awvalid) == !awFirst && bool(d.io_axi_wvalid) == awFirst);
            s.step();
        }
        s.aw = s.w = true;
        s.waitFor([&] { return d.io_storeComplete_valid; });
        CHECK(!d.io_retire_valid && s.writes.size() == n + 1);
        s.step();
        CHECK(d.io_retire_valid);
        s.step();
        CHECK(s.access(Base));
    }
    s.w = false;
    s.issue(s.allocate(true), Base, 2, true);
    s.waitFor([&] { return s.haveAW; });
    s.reset();
    s.ar = false;
    s.issue(s.allocate(false), Base, 2);
    s.waitFor([&] { return d.io_axi_arvalid; });
    for (int i = 0; i < 8; ++i) s.step();
    s.ar = true;
    s.step();
    CHECK(!s.responses.empty());
    s.reset();
    CHECK(s.access(Base));
}

static void errors(Sim &s) {
    auto &d = s.d;
    auto fault = [&](Word addr, unsigned fn, bool store) {
        auto wb = s.broadcasts, ack = s.confirms;
        Tag t = s.allocate(store);
        s.issue(t, addr, fn, store, 0xfeedface);
        s.waitFor([&] { return d.io_fault_valid; });
        CHECK(bool(d.io_fault_bits_write) == store);
        CHECK(d.io_fault_bits_tag_index == t.index && d.io_fault_bits_tag_generation == t.generation);
        s.step();
        s.waitFor([&] { return d.io_dataIdle; });
        CHECK(s.broadcasts == wb && s.confirms == ack && !d.io_retire_valid);
    };
    s.reset();
    s.badRead = Base + LINE_BYTES - 4;
    CHECK(s.access(Base)); // 非目标字失败，不能发布整行
    s.badRead = ~0u;
    CHECK(s.access(Base));
    s.badWrite = true;
    fault(Base, 2, true);
    // ROB 的错误项保持未完成。检查年轻 Load 读出的仍是 Store 失败前的值。
    s.issue(s.allocate(false), Base, 2);
    CHECK(d.io_load_valid && d.io_load_bits_data == s.word(Base));
    s.reset();
    s.badRead = Base;
    fault(Base, 2, false);
    auto r = s.reads.size(), w = s.writes.size();
    for (auto addr : {Exit, Exit + 1, 0x10000000u, Base + 1}) {
        s.reset();
        fault(addr, addr == Exit ? 0 : 2, true);
    }
    s.reset();
    fault(Exit, 2, false);
    CHECK(s.reads.size() == r && s.writes.size() == w);
}

static void sharedBus(Sim &s) {
    s.reset();
    auto &d = s.d;
    d.io_stop = 0;
    s.latency = 12;
    auto f = s.ifetches;
    CHECK(s.access(Base + 4));
    s.waitFor([&] { return d.io_fetch_valid; });
    CHECK(d.io_fetch_bits_pc == 0 && s.ifetches > f);
    // 消费前端队列，触发下一行取指，在回填期间申请退出。
    for (unsigned pc = 0; pc < 32; pc += 4) {
        s.waitFor([&] { return d.io_fetch_valid; });
        CHECK(d.io_fetch_bits_pc == pc);
        d.io_pop = 1;
        s.step();
        d.io_pop = 0;
    }
    s.waitFor([&] { return s.ifetches > f + 8 && !s.responses.empty(); });
    Tag t = s.allocate(true);
    s.present(t, Exit, 2, true, 186);
    CHECK(!d.io_issue_ready && !d.io_authorize);
    s.issue(t, Exit, 2, true, 186);
    CHECK(s.responses.empty() && s.ifetches == f + 16);
    s.waitFor([&] { return d.io_storeComplete_valid; });
    CHECK(s.writes.back().addr == Exit && s.writes.back().data == 186 && s.writes.back().mask == 15);
    s.step();
    CHECK(d.io_retire_valid);
}

int main() {
    Sim s;
    linesAndLanes(s);
    criticalWord(s);
    recovery(s);
    writesAndReset(s);
    errors(s);
    sharedBus(s);
    s.reset();
    s.randomStalls = true;
    for (int i = 0; i < 3000; ++i) {
        bool store = s.rng() % 3 == 0;
        unsigned fn = s.rng() % (store ? 3 : 5);
        if (fn >= 3) ++fn;
        Word addr = Base + s.rng() % (2 * CACHE_BYTES);
        s.latency = 1 + s.rng() % 17;
        s.access(addr & ~((1u << (fn & 3)) - 1), fn, store, s.rng());
    }
    std::printf("PASS %d-way: directed + 3000 random operations, %u cycles, %u misses, %u writebacks, %u stores\n",
                WAYS, cycle, s.misses, s.broadcasts, s.confirms);
}
