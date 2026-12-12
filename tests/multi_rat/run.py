"""通过工程的 make rat 入口生成四种端口组合，再用 Verilator 逐拍检查。"""

import json
import subprocess
import tempfile
from pathlib import Path


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CASES = [
    # 分派宽度、退休宽度、ROB 深度、generation 位数、检查点数
    (2, 2, 32, 8, 3),
    (1, 1, 7, 2, 1),
    (2, 1, 16, 4, 4),
    (1, 2, 8, 3, 2),
]


def run_case(directory, params):
    dispatch, commit, rob, generation, slots = params
    options = (f"--dispatch-width {dispatch} --commit-width {commit} --rob {rob} "
               f"--generation-bits {generation} --checkpoints {slots}")
    # 第一组覆盖无参数的默认命令，防止源码和文档的默认值漂移。
    subprocess.run(["make", "rat", f"BUILD={directory}",
                    "RAT_ARGS=" + ("" if params == CASES[0] else options)], cwd=ROOT, check=True)
    rtl = directory / "rat/rtl"
    actual = json.loads((rtl / "elaboration.json").read_text())
    expected = dict(dispatchWidth=dispatch, commitWidth=commit, robEntries=rob,
                    generationBits=generation, checkpoints=slots)
    if actual != expected:
        raise ValueError(f"Expected {expected}, got {actual}")
    flags = (f"-std=c++17 -DDISPATCH={dispatch} -DCOMMIT={commit} -DROB={rob} "
             f"-DGEN_BITS={generation} -DSLOTS={slots}")
    subprocess.run([
        "verilator", "--cc", "--exe", "--build", "-j", "2", "--assert", "-Wall",
        "--top-module", "RAT", "--Mdir", directory / "obj",
        "-Iverification", "-Iverification/assert", "-f", "filelist.f",
        "verification/assert/layers-RAT-Verification-Assert.sv",
        "-CFLAGS", flags, HERE / "rat.cpp",
    ], cwd=rtl, check=True)
    subprocess.run([directory / "obj/VRAT"], cwd=directory, check=True)


if __name__ == "__main__":
    output = Path(tempfile.mkdtemp(prefix="pararisc-rat-"))
    print("RTL and simulator output:", output, flush=True)
    for config in CASES:
        run_case(output / f"d{config[0]}c{config[1]}", config)
