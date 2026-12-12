#pragma once
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <random>

#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "%s:%d cycle %u: %s\n", __FILE__, __LINE__, cycle, #cond); \
    std::exit(1); \
} } while (0)

inline unsigned cycle = 0;
template<class Device>
void tick(Device &dut) {
    dut.clock = 0;
    dut.eval();
    dut.clock = 1;
    dut.eval();
    dut.clock = 0;
    dut.eval();
    ++cycle;
}

void testRob();
