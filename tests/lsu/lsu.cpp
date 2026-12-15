#include "VLoadStoreUnit.h"
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <map>
#include <random>

static unsigned cycle;
#define CHECK(test) do { if (!(test)) { \
    std::fprintf(stderr, "cycle %u line %u: %s\n", cycle, __LINE__, #test); std::exit(1); \
} } while (0)

using Word = uint32_t;
static constexpr Word Exit = 0x80000000;
static Word merge(Word old, Word data, Word mask) {
    for (int i = 0; i < 4; ++i) {
        Word b = 255u << (8*i);
        if ((mask >> i) & 1) old = (old & ~b) | (data & b);
    }
    return old;
}
struct Write { Word addr, data, mask; };
struct Reply { unsigned due; Word data; bool error; };
struct Sim {
    VLoadStoreUnit d;
    std::mt19937 rng{0x1042026};
    std::deque<Reply> bus;
    std::deque<Write> writes;
    std::deque<unsigned> acks;
    std::map<Word, Word> ram, architectural;
    std::map<unsigned, Word> pending;
    unsigned storeId = 0, misses = 0, merges = 0, reads = 0, stores = 0, results = 0, errors = 0;
    bool delay = false, block = false, random = false, held = false;
    Word heldData = 0, heldTag = 0, bad = ~0u;
    unsigned last = 0;

    Sim() {
        for (Word a = 0; a < 0x4000; a += 4) ram[a] = architectural[a] = rng();
        d.io_cpu_loadReq_valid = d.io_cpu_storeReq_valid = d.io_cpu_flush = 0;
        d.io_cpu_loadRsp_ready = d.io_drained = 1;
        d.reset = 1; edge(); d.reset = 0;
    }
    void edge() {
        d.clock = 0; d.eval(); d.clock = 1; d.eval(); d.clock = 0; d.eval();
        ++cycle;
    }
    void step() {
        d.io_mem_req_ready = !block && (!random || rng()%3);
        if (random) d.io_cpu_loadRsp_ready = rng()%3 != 0;
        d.io_mem_rsp_valid = !delay && !bus.empty() && bus.front().due <= cycle;
        d.io_mem_rsp_bits_data = bus.empty() ? 0 : bus.front().data;
        d.io_mem_rsp_bits_error = !bus.empty() && bus.front().error;
        d.eval();
        if (d.io_cpu_flush) {
            CHECK(!d.io_cpu_loadRsp_valid && !d.io_cpu_loadReq_ready);
            pending.clear();
            held = false;
        }
        if (d.io_fault_valid) {
            CHECK(!d.io_cpu_loadRsp_valid || d.io_fault_bits_write);
            ++errors;
        }
        const unsigned tag = d.io_cpu_loadRsp_bits_tag_generation * 32 + d.io_cpu_loadRsp_bits_tag_index;
        if (held) CHECK(d.io_cpu_loadRsp_valid && tag == heldTag && d.io_cpu_loadRsp_bits_word == heldData);
        held = d.io_cpu_loadRsp_valid && !d.io_cpu_loadRsp_ready;
        heldTag = tag;
        heldData = d.io_cpu_loadRsp_bits_word;
        if (d.io_cpu_loadRsp_valid) {
            CHECK(pending.count(tag) && pending.at(tag) == heldData);
            if (!held) { pending.erase(tag); last = tag; ++results; }
        }
        if (d.io_cpu_storeRsp_valid) {
            CHECK(!acks.empty());
            CHECK(acks.front() == unsigned(d.io_cpu_storeRsp_bits_generation * 32 + d.io_cpu_storeRsp_bits_index));
            acks.pop_front();
        }
        bool st = d.io_cpu_storeReq_valid && d.io_cpu_storeReq_ready;
        bool ld = d.io_cpu_loadReq_valid && d.io_cpu_loadReq_ready;
        if (st) {
            Word addr = d.io_cpu_storeReq_bits_addr & ~3u;
            const auto data = d.io_cpu_storeReq_bits_data;
            const auto mask = d.io_cpu_storeReq_bits_mask;
            writes.push_back({addr, data, mask});
            acks.push_back(d.io_cpu_storeReq_bits_tag_generation * 32 + d.io_cpu_storeReq_bits_tag_index);
            architectural[addr] = merge(architectural[addr], data, mask);
        }
        if (ld) {
            unsigned id = d.io_cpu_loadReq_bits_tag_generation * 32 + d.io_cpu_loadReq_bits_tag_index;
            CHECK(!pending.count(id));
            pending[id] = merge(architectural[d.io_cpu_loadReq_bits_addr], d.io_cpu_loadReq_bits_forwarded_data,
                                d.io_cpu_loadReq_bits_forwarded_mask);
        }
        misses += d.io_miss;
        merges += d.io_merge;
        if (d.io_mem_rsp_valid && d.io_mem_rsp_ready) bus.pop_front();
        if (d.io_mem_req_valid && d.io_mem_req_ready) {
            const auto a = d.io_mem_req_bits_addr & ~3u;
            if (d.io_mem_req_bits_write) {
                CHECK(!writes.empty());
                auto w = writes.front();
                writes.pop_front();
                CHECK(a == w.addr && w.mask == d.io_mem_req_bits_mask && w.data == d.io_mem_req_bits_data);
                if (a == Exit) CHECK(w.mask == 15 && bus.empty() && d.io_stop && d.io_drained);
                if (a != bad) ram[a] = merge(ram[a], w.data, w.mask);
                ++stores;
            } else ++reads;
            bus.push_back({cycle + 2 + unsigned(rng()%15), ram[a], a == bad});
        }
        // 保持本拍请求直到上升沿，随后撤销已握手的输入。
        edge();
        if (st) d.io_cpu_storeReq_valid = 0;
        if (ld) d.io_cpu_loadReq_valid = 0;
        d.eval();
    }
    template<class F> void until(F done) {
        for (int i = 0; !done(); ++i) { CHECK(i < 2000); step(); }
    }
    void load(Word addr, unsigned id, Word data = 0, Word mask = 0) {
        d.io_cpu_loadReq_valid = 1;
        d.io_cpu_loadReq_bits_addr = addr;
        d.io_cpu_loadReq_bits_fn = 2;
        d.io_cpu_loadReq_bits_tag_index = id & 31;
        d.io_cpu_loadReq_bits_tag_generation = (id >> 5) & 3;
        d.io_cpu_loadReq_bits_forwarded_data = data;
        d.io_cpu_loadReq_bits_forwarded_mask = mask;
        until([&]{ return !d.io_cpu_loadReq_valid; });
    }
    void store(Word addr, Word data, Word mask = 15) {
        d.io_cpu_storeReq_valid = 1;
        d.io_cpu_storeReq_bits_addr = addr;
        d.io_cpu_storeReq_bits_data = data;
        d.io_cpu_storeReq_bits_mask = mask;
        d.io_cpu_storeReq_bits_tag_index = storeId & 31;
        d.io_cpu_storeReq_bits_tag_generation = (storeId++ >> 5) & 3;
        until([&]{ return !d.io_cpu_storeReq_valid; });
    }
    void drain() {
        until([&]{ return d.io_idle && bus.empty() && !d.io_cpu_storeRsp_valid; });
        CHECK(pending.empty() && writes.empty() && acks.empty());
    }
};

int main() {
    Sim s;
    auto &d = s.d;
    s.load(0x100, 1); s.drain();
    if (MSHRS > 1) {
        s.delay = true;
        s.load(0x200, 2); s.load(0x204, 3); s.load(0x220, 4);
        CHECK(s.misses == 3 && s.merges == 1);
        s.load(0x100, 5); s.step();
        CHECK(s.last == 5 && s.pending.size() == 3); // 独立命中绕过两个缺失
        s.delay = false; s.drain();
        CHECK(s.reads == 24);
    }
    // 两条已提交字节写与未退休写同时覆盖一个字，逐字节选择最新值。
    s.block = true;
    s.store(0x100, 0xaabbccdd);
    s.store(0x101, 0x1100, 2);
    s.load(0x100, 6, 0x550000, 4);
    d.io_cpu_loadRsp_ready = 0;
    for (int i=0; i<12; ++i) s.step();
    CHECK(d.io_cpu_loadRsp_valid && d.io_cpu_loadRsp_bits_word == 0xaa5511dd);
    d.io_cpu_flush = 1; s.step(); d.io_cpu_flush = 0;
    s.block = false; d.io_cpu_loadRsp_ready = 1; s.drain();
    CHECK(s.ram[0x100] == 0xaabb11dd);
    // 冲刷后完整 tag 也可复用。旧路径总线错误不能伪装为新指令的错误。
    s.delay = true; s.bad = 0x300;
    s.load(s.bad, 7); s.until([&]{ return !s.bus.empty(); });
    d.io_cpu_flush = 1; s.step(); d.io_cpu_flush = 0;
    s.bad = ~0u; s.delay = false;
    s.load(0x120, 7); s.drain();
    CHECK(s.last == 7 && !s.errors);
    s.random = true;
    for (unsigned i=0; i<2500; ++i) {
        if (s.pending.empty() && s.rng()%3 == 0) {
            unsigned lane = s.rng()%4;
            s.store(4*(s.rng()%1024) + lane, s.rng() << (lane*8), 1u << lane);
        } else s.load(4*(s.rng()%1024), i);
        if (i%31 == 0) s.until([&]{ return s.pending.empty(); });
    }
    s.random = false; d.io_cpu_loadRsp_ready = 1; s.drain();
    CHECK(s.ram == s.architectural && !s.errors);
    s.bad = 0x300; s.store(s.bad, 42); s.drain();
    CHECK(s.errors == 1);
    s.bad = ~0u;
    d.io_drained = 0;
    d.io_cpu_storeReq_valid = 1;
    d.io_cpu_storeReq_bits_addr = Exit;
    d.io_cpu_storeReq_bits_mask = 15;
    d.io_cpu_storeReq_bits_data = 0x123;
    for (int i=0; i<4; ++i) { s.step(); CHECK(d.io_stop && !d.io_cpu_storeReq_ready); }
    d.io_drained = 1;
    s.until([&]{return !d.io_cpu_storeReq_valid;}); s.drain();
    CHECK(s.ram[Exit] == 0x123 && s.errors == 1);
    std::printf("PASS MSHR=%d cycles=%u results=%u stores=%u misses=%u merges=%u\n",
                MSHRS, cycle, s.results, s.stores, s.misses, s.merges);
}
