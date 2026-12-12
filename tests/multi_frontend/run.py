"""在独立目录生成当前工作树的前端，带 Chisel 断言和课程 SRAM 模型仿真。"""

import json
import subprocess
import tempfile
from pathlib import Path


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CASES = {
    "dual": {},
    "single": {"fetch-width": 1, "icache-ways": 2, "icache-bytes": 512,
               "history-bits": 0, "queue-entries": 4, "line-bytes": 16},
    "four": {"icache-ways": 4, "icache-bytes": 512, "history-bits": 2,
             "queue-entries": 2, "line-bytes": 64},
    "tiny": {"icache-bytes": 16, "line-bytes": 8, "queue-entries": 2,
             "history-bits": 0, "bht-entries": 2, "btb-entries": 2, "history-entries": 2},
}


def run_case(directory, options):
    rtl = directory / "rtl"
    args = [arg for key, value in options.items() for arg in ("--" + key, str(value))]
    subprocess.run(["mill", "--no-server", "chisel.runMain",
                    "pararisc.fetch.GenerateMultiFrontend", "--out", rtl, *args],
                   cwd=ROOT, check=True)
    config = json.loads((rtl / "elaboration.json").read_text())
    print(directory.name, config, flush=True)
    defines = " ".join(f"-D{k}={config[v]}" for k, v in [
        ("FETCH_WIDTH", "fetchWidth"), ("LINE_BYTES", "lineBytes"),
        ("HISTORY_BITS", "historyBits"), ("ICACHE_WAYS", "icacheWays"),
        ("ICACHE_BYTES", "icacheBytes")])
    # filelist.f 列出断言模块，layers 文件负责将它们 bind 到实际 DUT。
    subprocess.run([
        "verilator", "--cc", "--exe", "--build", "-j", "2", "--assert",
        "--top-module", "MultiFrontend", "--Mdir", directory / "obj",
        "-Iverification", "-Iverification/assert", "-f", "filelist.f",
        "verification/assert/layers-MultiFrontend-Verification-Assert.sv",
        ROOT / "scripts/ram/sram_fakeram.sv", "-CFLAGS", defines, HERE / "frontend.cpp",
    ], cwd=rtl, check=True)
    subprocess.run([directory / "obj/VMultiFrontend"], cwd=directory, check=True)


if __name__ == "__main__":
    output = Path(tempfile.mkdtemp(prefix="pararisc-multi-fetch-"))
    print("RTL and simulator output:", output, flush=True)
    for name, options in CASES.items():
        run_case(output / name, options)
