"""从当前 Chisel 源码生成 ARF 和 Rename，逐拍验证四种分派/退休宽度组合。"""

import json
import subprocess
import tempfile
from pathlib import Path


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
# 分派宽度、退休宽度、ROB 深度、generation 位数、检查点数，与 RAT 回归对齐。
CASES = [(2, 2, 32, 8, 3), (1, 1, 7, 2, 1), (2, 1, 16, 4, 4), (1, 2, 8, 3, 2)]


def run_case(directory, top, params):
    dispatch, commit, rob, generation, slots = params
    target = top.lower()
    args = (f"--dispatch-width {dispatch} --commit-width {commit} --rob {rob} "
            f"--generation-bits {generation} --checkpoints {slots}")
    # 第一组直接验证 make 的默认配置。
    subprocess.run(["make", target, f"BUILD={directory}",
                    f"{target.upper()}_ARGS=" + ("" if params == CASES[0] else args)],
                   cwd=ROOT, check=True)
    rtl = directory / target / "rtl"
    actual = json.loads((rtl / "elaboration.json").read_text())
    expected = dict(dispatchWidth=dispatch, commitWidth=commit, robEntries=rob,
                    generationBits=generation, checkpoints=slots)
    if actual != expected:
        raise ValueError(f"Expected {expected}, got {actual}")

    obj = directory / target / "obj"
    joint = top == "Rename"
    layers = ["-Iverification", "-Iverification/assert",
              "verification/assert/layers-Rename-Verification-Assert.sv"] if joint else []
    flags = (f"-std=c++17 -DJOINT={int(joint)} -DDISPATCH={dispatch} -DCOMMIT={commit} "
             f"-DROB={rob} -DGEN_BITS={generation}")
    subprocess.run([
        "verilator", "--cc", "--exe", "--build", "-j", "2", "--assert", "-Wall",
        "--top-module", top, "--Mdir", obj, "-f", "filelist.f", *layers,
        "-CFLAGS", flags, HERE / "arf.cpp",
    ], cwd=rtl, check=True)
    subprocess.run([obj / f"V{top}"], cwd=directory, check=True)


if __name__ == "__main__":
    output = Path(tempfile.mkdtemp(prefix="pararisc-arf-"))
    print("RTL and simulator output:", output, flush=True)
    for config in CASES:
        for module in ("ARF", "Rename"):
            run_case(output / f"d{config[0]}c{config[1]}", module, config)
