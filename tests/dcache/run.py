"""从工作树生成串行访存协议联测顶层，使用课程 SRAM 模型和 Chisel 断言。"""

import json
from pathlib import Path
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def run_case(directory, size, ways, line, depth):
    rtl = directory / "rtl"
    options = [
        "--dcache-bytes", str(size), "--dcache-ways", str(ways),
        "--line-bytes", str(line), "--max-outstanding", str(depth),
    ]
    subprocess.run([
        "mill", "--no-server", "chisel.runMain", "pararisc.GenerateDCache",
        "--module", "harness", "--out", rtl, *options,
    ], cwd=ROOT, check=True)
    config = json.loads((rtl / "elaboration.json").read_text())
    if config != dict(bytes=size, ways=ways, lineBytes=line, mshrs=4, loadSlots=8, storeSlots=8, maxOutstanding=depth):
        raise ValueError(f"Unexpected elaboration: {config}")
    modules = set((rtl / "filelist.f").read_text().splitlines())
    required = {"DCache", "MemorySubsystem", "Decoder", "Execute", "ReorderBuffer",
                "MultiFrontend", "Bus", "LoadStoreUnit", "StoreBuffer", "LoadQueue", "DCacheHarness", "LocalLoadValue"}
    if missing := {f"{name}.sv" for name in required} - modules:
        raise ValueError(f"Missing modules: {missing}")

    print(directory.name, config, flush=True)
    obj = directory / "obj"
    flags = f"-std=c++17 -DCACHE_BYTES={size} -DWAYS={ways} -DLINE_BYTES={line}"
    subprocess.run([
        "verilator", "--cc", "--exe", "--build", "-j", "2", "--assert",
        "--top-module", "DCacheHarness", "--Mdir", obj, "-Iverification",
        "-Iverification/assert", "-f", "filelist.f",
        "verification/assert/layers-DCacheHarness-Verification-Assert.sv",
        ROOT / "scripts/ram/sram_fakeram.sv", "-CFLAGS", flags, HERE / "dcache.cpp",
    ], cwd=rtl, check=True)
    subprocess.run([obj / "VDCacheHarness"], cwd=directory, check=True, timeout=90)


if __name__ == "__main__":
    output = Path(tempfile.mkdtemp(prefix="pararisc-dcache-"))
    print("RTL and simulator output:", output, flush=True)
    run_case(output / "default", 1024, 1, 16, 16)
    run_case(output / "two-way", 128, 2, 8, 1)
    run_case(output / "four-way", 256, 4, 32, 3)
