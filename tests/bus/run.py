"""通过 make bus 生成当前源码的 RTL，启用 Chisel 断言和 Verilator 严格检查。"""

import json
import subprocess
import tempfile
from pathlib import Path


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def run_case(directory, depth):
    # 默认命令、单笔、非二次幂和小型二次幂分别覆盖不同的队列边界。
    args = "" if depth == 16 else f"--max-outstanding {depth}"
    subprocess.run(["make", "bus", f"BUILD={directory}", f"BUS_ARGS={args}"],
                   cwd=ROOT, check=True)
    rtl = directory / "bus" / "rtl"
    config = json.loads((rtl / "elaboration.json").read_text())
    if config != {"maxOutstanding": depth}:
        raise ValueError(f"Expected depth {depth}, got {config}")

    obj = directory / "obj"
    subprocess.run([
        "verilator", "--cc", "--exe", "--build", "-j", "2", "--assert", "-Wall",
        "--top-module", "Bus", "--Mdir", obj, "-Iverification", "-Iverification/assert",
        "-f", "filelist.f", "verification/assert/layers-Bus-Verification-Assert.sv",
        "-CFLAGS", f"-std=c++17 -DBUS_DEPTH={depth}", HERE / "bus.cpp",
    ], cwd=rtl, check=True)
    subprocess.run([obj / "VBus"], cwd=directory, check=True)


if __name__ == "__main__":
    output = Path(tempfile.mkdtemp(prefix="pararisc-bus-test-"))
    print("RTL and simulator output:", output, flush=True)
    for size in (16, 1, 3, 4):
        run_case(output / f"depth-{size}", size)
