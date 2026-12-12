#include "check.h"
#include "VReorderBuffer.h"
#include <array>
#include <deque>

// 软件队列只按程序顺序保存活指令。用 generation * ROB + index 表示完整 tag。
struct Row {
    unsigned tag, pc, rd;
    bool writes, branch, store;
    bool authorized = false, done = false;
    unsigned data = 0, next = 0;
};

void testRob() {
    VReorderBuffer dut;
    std::mt19937 rng(0x524f42);
    std::deque<Row> queue;
    std::array<unsigned, ROB> generations{};
    unsigned tail = 0, redirects[2]{}, stores = 0, broadcasts = 0, stale = 0;
    cycle = 0;
    dut.reset = 1;
    tick(dut);
    dut.reset = 0;
    for (unsigned n = 1; n <= 10000; ++n) {
        Row in[2]{};
        unsigned allocated = 0, retired = 0, target = 0;
        bool redirect = false;
        // 预测本拍能退休的最大前缀。前一条被阻塞或重定向时后面的端口无效。
        bool retireValid[2]{};
        const bool ready[] = {rng() % 4 != 0, rng() % 3 != 0};
        dut.io_retire_0_ready = ready[0];
#if COMMIT == 2
        dut.io_retire_1_ready = ready[1];
#endif
        for (unsigned i = 0; i < COMMIT && i < queue.size(); ++i) {
            const auto &r = queue[i];
            retireValid[i] = r.done;
            if (!r.done || !ready[i]) break;
            ++retired;
            if (r.branch && r.pc + 4 != r.next) {
                redirect = true;
                target = r.next;
                ++redirects[i];
                break;
            }
        }

        bool canAllocate[2]{}, requesting[2]{};
        for (unsigned i = 0; i < DISPATCH; ++i) {
            unsigned slot = (tail + i) % ROB;
            unsigned gen = (generations[slot] + 1) % (1u << GEN_BITS);
            unsigned kind = rng() % 10;
            in[i] = {gen * ROB + slot, 8 * n + i * 4, unsigned(rng() % 32),
                     rng() % 6 != 0, kind == 1 || kind == 2, kind == 0};
            requesting[i] = rng() % 5 != 0;
            canAllocate[i] = !redirect && allocated == i && queue.size() + i < ROB;
            if (canAllocate[i] && requesting[i]) ++allocated;
        }
#define ALLOC(i) \
        dut.io_allocate_##i##_valid = requesting[i]; \
        dut.io_allocate_##i##_bits_pc = in[i].pc; \
        dut.io_allocate_##i##_bits_predictedNext = in[i].pc + 4; \
        dut.io_allocate_##i##_bits_rd = in[i].rd; \
        dut.io_allocate_##i##_bits_writesRd = in[i].writes; \
        dut.io_allocate_##i##_bits_isControl = in[i].branch; \
        dut.io_allocate_##i##_bits_isStore = in[i].store
        ALLOC(0);
#if DISPATCH == 2
        ALLOC(1);
#endif

        // 随机向一个读口提供有效或过期的 tag，沿前不能提前看到本拍才完成的数据。
        unsigned query = queue.empty() ? 0 : queue[rng() % queue.size()].tag;
        if (rng() % 4 == 0) query = (query + ROB) % (ROB << GEN_BITS);
        dut.io_lookup_0_0_index = query % ROB;
        dut.io_lookup_0_0_generation = query / ROB;
        bool readable = false;
        unsigned value = 0;
        for (const auto &r : queue) {
            if (r.tag == query && r.done && r.writes) { readable = true; value = r.data; }
        }

        // Store 只能在队首授权一次，忽略过早到达或代际错误的确认。
        bool headStore = !queue.empty() && queue.front().store;
        bool authorize = headStore && !queue.front().authorized;
        unsigned headTag = headStore ? queue.front().tag : 0;
        unsigned ack = rng() % 2 ? headTag : (headTag + ROB) % (ROB << GEN_BITS);
        dut.io_storeAuthorize_ready = rng() % 3 != 0;
        dut.io_storeComplete_valid = rng() % 3 != 0;
        dut.io_storeComplete_bits_index = ack % ROB;
        dut.io_storeComplete_bits_generation = ack / ROB;
        if (headStore && !authorize && dut.io_storeComplete_valid && ack == headTag)
            queue.front().done = true;
        if (authorize && dut.io_storeAuthorize_ready) {
            queue.front().authorized = true;
            ++stores;
        }

        // 随机选择在途项，混入同一拍重复写回、已完成、错误代际和 Store 的伪结果。
        unsigned tags[3]{}, data[3]{}, next[3]{};
        bool send[3]{}, write[3]{};
        unsigned writes = 0;
        for (unsigned i = 0; i < ISSUE; ++i) {
            if (queue.empty()) continue;
            auto &r = queue[rng() % queue.size()];
            tags[i] = r.tag;
            if (rng() % 6 == 0) {
                tags[i] = (r.tag + ROB) % (ROB << GEN_BITS);
                ++stale;
            }
            send[i] = rng() % 5 != 0;
            data[i] = rng();
            next[i] = r.pc + (rng() % 2 ? 4 : 64);
            if (send[i] && !redirect && tags[i] == r.tag && !r.done && !r.store) {
                r.done = true;
                r.data = data[i];
                r.next = next[i];
                write[i] = r.writes;
                writes += r.writes;
            }
        }
        if (writes == ISSUE) ++broadcasts;
#define COMPLETE(i) \
        dut.io_complete_##i##_valid = send[i]; \
        dut.io_complete_##i##_bits_tag_index = tags[i] % ROB; \
        dut.io_complete_##i##_bits_tag_generation = tags[i] / ROB; \
        dut.io_complete_##i##_bits_data = data[i]; \
        dut.io_complete_##i##_bits_actualNext = next[i]; \
        dut.io_complete_##i##_bits_taken = 1
        COMPLETE(0);
#if ISSUE >= 2
        COMPLETE(1);
#endif
#if ISSUE == 3
        COMPLETE(2);
#endif
        dut.eval();
        CHECK(dut.io_redirect_valid == redirect);
        if (redirect) CHECK(dut.io_redirect_bits == target);
        CHECK(dut.io_results_0_0_valid == readable);
        if (readable) CHECK(dut.io_results_0_0_bits == value);
        CHECK(dut.io_storeAuthorize_valid == authorize);
        if (authorize)
            CHECK(dut.io_storeAuthorize_bits_generation * ROB + dut.io_storeAuthorize_bits_index == headTag);
#define CHECK_ALLOC(i) \
        CHECK(dut.io_allocate_##i##_ready == canAllocate[i]); \
        CHECK(dut.io_allocationTag_##i##_generation * ROB + dut.io_allocationTag_##i##_index == in[i].tag)
#define CHECK_RETIRE(i) \
        CHECK(dut.io_retire_##i##_valid == retireValid[i]); \
        if (retireValid[i]) { \
            CHECK(dut.io_retire_##i##_bits_tag_generation * ROB + dut.io_retire_##i##_bits_tag_index == queue[i].tag); \
            CHECK(dut.io_retire_##i##_bits_allocation_pc == queue[i].pc); \
            CHECK(dut.io_retire_##i##_bits_allocation_writesRd == queue[i].writes); \
            CHECK(dut.io_retire_##i##_bits_data == queue[i].data); \
        }
#define CHECK_WB(i) \
        CHECK(dut.io_writebacks_##i##_valid == write[i]); \
        if (write[i]) { \
            CHECK(dut.io_writebacks_##i##_bits_data == data[i]); \
            CHECK(dut.io_writebacks_##i##_bits_tag_generation * ROB + dut.io_writebacks_##i##_bits_tag_index == tags[i]); \
        }
        CHECK_ALLOC(0);
        CHECK_RETIRE(0);
        CHECK_WB(0);
#if DISPATCH == 2
        CHECK_ALLOC(1);
#endif
#if COMMIT == 2
        CHECK_RETIRE(1);
#endif
#if ISSUE >= 2
        CHECK_WB(1);
#endif
#if ISSUE == 3
        CHECK_WB(2);
#endif
        tick(dut);
        if (redirect) {
            tail = (queue[retired - 1].tag + 1) % ROB;
            queue.clear();
        } else {
            for (unsigned i = 0; i < retired; ++i) queue.pop_front();
            for (unsigned i = 0; i < allocated; ++i) {
                generations[tail] = in[i].tag / ROB;
                tail = (tail + 1) % ROB;
                in[i].writes &= in[i].rd != 0 && !in[i].store;
                queue.push_back(in[i]);
            }
        }
    }
    CHECK(redirects[0] && stores && stale);
    if (COMMIT == 2) CHECK(redirects[1]);
    if (ROB >= ISSUE) CHECK(broadcasts);
    std::printf("ROB cycles=10000 redirects=%u/%u stores=%u stale=%u full-broadcast=%u\n",
                redirects[0], redirects[1], stores, stale, broadcasts);
    dut.final();
}
