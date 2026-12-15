#include "VBus.h"
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <random>

static unsigned cycle = 0;
#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "depth %d cycle %u line %d: %s\n", BUS_DEPTH, cycle, __LINE__, #cond); \
    std::exit(1); \
} } while (0)

constexpr uint32_t Exit = 0x80000000;
enum Owner { Fetch, Data };

struct Request {
    uint32_t addr, data = 0, mask = 0;
    bool write = false;

    uint32_t word() const { return addr & ~3u; }
    uint32_t strobes() const { return word() == Exit && addr != Exit ? 0 : mask; }
    unsigned status() const {
        if (write && word() == Exit) return strobes() == 15 ? 0 : 2;
        return word() >= 0x10000000 ? 3 : 0;
    }
    // 用地址编码读响应，能发现返回给错误客户端或跳过队首的情况。
    uint32_t result() const { return write ? 0 : word() ^ 0x9e3779b9u; }
};

struct Transaction {
    Request req;
    Owner owner;
    unsigned accepted;
};

struct Controls {
    bool ar = true, aw = true, w = true;
    bool returnRead = true, returnWrite = true;
    bool fetchReady = true, dataReady = true;
};

struct Sim {
    VBus dut;
    std::deque<Request> inputs[2];
    std::deque<Transaction> waiting, issued;
    // 从机分别按序产生 R、B，跨通道的先后次序由每拍的 Controls 决定。
    std::deque<Request> responses[2];
    bool rValid = false, bValid = false;
    bool awDone = false, wDone = false;
    Owner preferred = Fetch;
    unsigned completed = 0, errors = 0, blocked = 0, splitAW = 0, splitW = 0, simultaneous = 0;

    size_t outstanding() const { return waiting.size() + issued.size(); }

    void tick() {
        dut.clock = 1;
        dut.eval();
        dut.clock = 0;
        dut.eval();
        ++cycle;
    }

    void reset() {
        // 与课程从机同时复位，包括仅接收了 AW 或 W 的情况。
        dut.reset = 1;
        dut.eval();
        CHECK(!dut.io_axi_arvalid && !dut.io_axi_awvalid && !dut.io_axi_wvalid);
        CHECK(!dut.io_axi_rready && !dut.io_axi_bready);
        CHECK(!dut.io_instruction_req_ready && !dut.io_data_req_ready);
        CHECK(!dut.io_instruction_rsp_valid && !dut.io_data_rsp_valid);
        tick();
        for (auto &q : inputs) q.clear();
        for (auto &q : responses) q.clear();
        waiting.clear();
        issued.clear();
        awDone = wDone = rValid = bValid = false;
        preferred = Fetch;
        dut.reset = 0;
    }

    void drive(const Controls &c) {
        const auto inst = inputs[Fetch].empty() ? Request{} : inputs[Fetch].front();
        const auto data = inputs[Data].empty() ? Request{} : inputs[Data].front();
        dut.io_instruction_req_valid = !inputs[Fetch].empty();
        dut.io_instruction_req_bits_addr = inst.addr;
        dut.io_instruction_req_bits_write = 0;
        dut.io_instruction_req_bits_data = dut.io_instruction_req_bits_mask = 0;
        dut.io_data_req_valid = !inputs[Data].empty();
        dut.io_data_req_bits_addr = data.addr;
        dut.io_data_req_bits_data = data.data;
        dut.io_data_req_bits_mask = data.mask;
        dut.io_data_req_bits_write = data.write;
        dut.io_instruction_rsp_ready = c.fetchReady;
        dut.io_data_rsp_ready = c.dataReady;
        dut.io_axi_arready = c.ar;
        dut.io_axi_awready = c.aw;
        dut.io_axi_wready = c.w;
        // 一旦置位，VALID 和响应内容保持到握手，随机延迟只影响首次出现。
        rValid |= c.returnRead && !responses[0].empty();
        bValid |= c.returnWrite && !responses[1].empty();
        dut.io_axi_rvalid = rValid;
        dut.io_axi_bvalid = bValid;
        dut.io_axi_rdata = rValid ? responses[0].front().result() : 0xdeadbeef;
        dut.io_axi_rresp = rValid ? responses[0].front().status() : 0;
        dut.io_axi_bresp = bValid ? responses[1].front().status() : 0;
        dut.eval();
    }

    void step(const Controls &c = {}) {
        drive(c);
        const bool haveFetch = !inputs[Fetch].empty(), haveData = !inputs[Data].empty();
        CHECK(dut.io_idle == (!haveFetch && !haveData && outstanding() == 0));

        // 已发出的请求按客户端接受顺序退休。即使另一通道的响应先到，也不能提前握手。
        bool pop = false;
        if (issued.empty()) {
            CHECK(!dut.io_axi_rready && !dut.io_axi_bready);
            CHECK(!dut.io_instruction_rsp_valid && !dut.io_data_rsp_valid);
        } else {
            const auto &head = issued.front();
            const bool data = head.owner == Data;
            const bool ready = data ? c.dataReady : c.fetchReady;
            const bool write = head.req.write;
            const bool valid = write ? bValid : rValid;
            CHECK(dut.io_axi_rready == (!write && ready));
            CHECK(dut.io_axi_bready == (write && ready));
            CHECK(dut.io_instruction_rsp_valid == (!data && valid));
            CHECK(dut.io_data_rsp_valid == (data && valid));
            if (valid) {
                CHECK((data ? dut.io_data_rsp_bits_data : dut.io_instruction_rsp_bits_data) == head.req.result());
                CHECK((data ? dut.io_data_rsp_bits_error : dut.io_instruction_rsp_bits_error) == (head.req.status() != 0));
            }
            if (!valid && (write ? rValid : bValid)) ++blocked;
            pop = ready && valid;
        }

        // 控制器、适配器各锁存一拍。逐拍核对 VALID 和载荷，独立跟踪写地址、写数据。
        const bool active = !waiting.empty() && cycle >= waiting.front().accepted + 2;
        const bool write = active && waiting.front().req.write;
        CHECK(dut.io_axi_arvalid == (active && !write));
        CHECK(dut.io_axi_awvalid == (write && !awDone));
        CHECK(dut.io_axi_wvalid == (write && !wDone));
        if (active) {
            const auto &req = waiting.front().req;
            if (dut.io_axi_arvalid) CHECK(dut.io_axi_araddr == req.word());
            if (dut.io_axi_awvalid) CHECK(dut.io_axi_awaddr == req.word());
            if (dut.io_axi_wvalid) {
                CHECK(dut.io_axi_wdata == req.data);
                CHECK(dut.io_axi_wstrb == req.strobes());
            }
        }
        if (write && !awDone && !wDone) {
            splitAW += c.aw && !c.w;
            splitW += !c.aw && c.w;
            simultaneous += c.aw && c.w;
        }
        awDone |= dut.io_axi_awvalid && c.aw;
        wDone |= dut.io_axi_wvalid && c.w;
        const bool launch = (dut.io_axi_arvalid && c.ar) || (awDone && wDone);

        const bool space = (outstanding() < BUS_DEPTH || pop) && (waiting.size() < 2 || launch);
        const Owner chosen = haveFetch && haveData ? preferred : (haveData ? Data : Fetch);
        const bool accept = (haveFetch || haveData) && space;
        CHECK((haveFetch && dut.io_instruction_req_ready) == (accept && chosen == Fetch));
        CHECK((haveData && dut.io_data_req_ready) == (accept && chosen == Data));

        tick();
        if (pop) {
            const auto &req = issued.front().req;
            errors += req.status() != 0;
            ++completed;
            responses[req.write].pop_front();
            (req.write ? bValid : rValid) = false;
            issued.pop_front();
        }
        if (launch) {
            issued.push_back(waiting.front());
            responses[waiting.front().req.write].push_back(waiting.front().req);
            waiting.pop_front();
            awDone = wDone = false;
        }
        if (accept) {
            waiting.push_back({inputs[chosen].front(), chosen, cycle - 1});
            inputs[chosen].pop_front();
            preferred = chosen == Fetch ? Data : Fetch;
        }
        CHECK(outstanding() <= BUS_DEPTH);
    }

    void drain() {
        for (unsigned n = 0; n < 1024; ++n) {
            step();
            if (dut.io_idle) {
                CHECK(!outstanding() && inputs[Fetch].empty() && inputs[Data].empty());
                return;
            }
        }
        CHECK(false);
    }
};

static void directed(Sim &s) {
    s.reset();
    s.step();
    for (bool firstAW : {true, false}) {
        Controls stall;
        stall.aw = firstAW;
        stall.w = !firstAW;
        s.inputs[Data].push_back({0x103, 0xaa000000, 8, true});
        for (int n = 0; n < 24; ++n) s.step(stall);
        CHECK(s.awDone == firstAW && s.wDone != firstAW);
        s.drain();
        s.inputs[Data].push_back({0x108, 0xabcd, 3, true});
        for (int n = 0; n < 3; ++n) s.step(stall);
        s.reset();
        s.step();
    }

    // 各自先到的 R 和 B 均应等待旧请求，并且不能绕过响应端的背压。
    if (BUS_DEPTH > 1) {
        for (bool firstWrite : {false, true}) {
            Controls late;
            late.returnRead = firstWrite;
            late.returnWrite = !firstWrite;
            s.inputs[Data].push_back({0x40, 7, 15, firstWrite});
            s.inputs[Data].push_back({0x44, 8, 15, !firstWrite});
            for (int n = 0; n < 10; ++n) s.step(late);
            CHECK(s.outstanding() == 2 && s.rValid != s.bValid);
            Controls stalled;
            stalled.dataReady = false;
            for (int n = 0; n < 12; ++n) s.step(stalled);
            CHECK(s.rValid && s.bValid);
            s.drain();
        }
    }

    // 两端持续竞争到满，释放后覆盖队满同拍出入和多次回绕。
    for (unsigned i = 0; i < 3 * BUS_DEPTH; ++i) {
        s.inputs[Fetch].push_back({4 * i});
        s.inputs[Data].push_back({0x400 + 4 * i, i, 15, true});
    }
    Controls full;
    full.fetchReady = full.dataReady = false;
    for (int n = 0; n < BUS_DEPTH + 10; ++n) s.step(full);
    CHECK(s.outstanding() == BUS_DEPTH);
    s.drain();

    s.inputs[Fetch].push_back({0x10000000});
    s.inputs[Data].push_back({Exit, 33, 3, true});
    s.inputs[Data].push_back({Exit + 1, 44, 15, true});
    s.drain();
    CHECK(s.errors == 3);
    s.inputs[Data].push_back({Exit, 186, 15, true});
    Controls delayB;
    delayB.returnWrite = false;
    for (int n = 0; n < 15; ++n) s.step(delayB);
    CHECK(!s.dut.io_idle && s.issued.size() == 1);
    s.drain();
}

int main() {
    Sim s;
    directed(s);
    std::mt19937 rng(0x425553);
    auto allow = [&]() { return rng() % 3 != 0; };
    for (unsigned n = 0; n < 30000; ++n) {
        if (n % 4093 == 0) s.reset();
        if (s.inputs[Fetch].empty() && allow()) s.inputs[Fetch].push_back({4 * n});
        if (s.inputs[Data].empty() && allow()) {
            const uint32_t addr = (rng() % 17 ? 0x100000u : 0x10000000u) + 4 * n;
            const unsigned lane = rng() % 4;
            s.inputs[Data].push_back({addr + lane, uint32_t(rng()), 1u << lane, bool(rng() & 1)});
        }
        s.step({allow(), allow(), allow(), allow(), allow(), allow(), allow()});
    }
    s.drain();
    CHECK(s.splitAW && s.splitW && s.simultaneous);
    if (BUS_DEPTH > 1) CHECK(s.blocked > 0);
    s.dut.final();
    std::printf("PASS depth=%d cycles=%u completed=%u errors=%u AW-first=%u W-first=%u together=%u blocked=%u\n",
                BUS_DEPTH, cycle, s.completed, s.errors, s.splitAW, s.splitW, s.simultaneous, s.blocked);
}
