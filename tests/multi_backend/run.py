"""一次生成各个后端模块，联编成一个 Verilator 测试程序。"""

import json
import subprocess
import tempfile
from pathlib import Path


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
# 分派、退休、发射、ROB 深度、代际位数、检查点、IQ 深度。
CASES = [(2, 2, 3, 32, 8, 3, 8), (1, 1, 1, 3, 2, 1, 4),
         (2, 1, 2, 7, 3, 2, 4), (1, 2, 3, 2, 2, 2, 4)]
MODULES = {
    "decoder": "Decoder", "execute": "Execute", "muldiv": "MulDiv",
    "issue-choice": "IssueChoice", "source-operand": "SourceOperand",
    "operand-entry": "OperandEntry", "rob": "ReorderBuffer",
}


def run_case(directory, params):
    dispatch, commit, issue, rob, gen, slots, iq = params
    options = (f"--dispatch-width {dispatch} --commit-width {commit} --issue-width {issue} "
               f"--rob {rob} --generation-bits {gen} --checkpoints {slots} --iq-entries {iq}")
    subprocess.run(["make", "backend", f"BUILD={directory}",
                    "BACKEND_ARGS=" + ("" if params == CASES[0] else options)], cwd=ROOT, check=True)
    expected = dict(dispatchWidth=dispatch, commitWidth=commit, issueWidth=issue,
                    robEntries=rob, generationBits=gen, checkpoints=slots, iqEntries=iq)
    flags = [f"-D{k}={v}" for k, v in zip(
        ["DISPATCH", "COMMIT", "ISSUE", "ROB", "GEN_BITS", "SLOTS", "IQ"], params)]
    libraries = []
    for name, top in MODULES.items():
        rtl = directory / "backend" / "rtl" / name
        actual = json.loads((rtl / "elaboration.json").read_text())
        if actual != expected:
            raise ValueError(f"Expected {expected}, got {actual}")
        obj = directory / "obj" / name
        obj.mkdir(parents=True, exist_ok=True)
        command = [
            "verilator", "--cc", "--assert", "-Wall", "--top-module", top, "--Mdir", obj,
            "-Iverification", "-Iverification/assert", "-f", "filelist.f",
            f"verification/assert/layers-{top}-Verification-Assert.sv",
        ]
        # 纯组合模块不使用 clock/reset，执行口只消费译码结果中的运算字段。
        if name in ("decoder", "execute", "source-operand"):
            command.append("-Wno-UNUSEDSIGNAL")
        if name == "rob":
            # 最后一次构建链接其他模块，避免为每个模块重复编译仿真运行库。
            subprocess.run([*command, "--exe", "--build", "-j", "2",
                            "-CFLAGS", " ".join(["-std=c++17", *flags]),
                            HERE / "backend.cpp", HERE / "rob.cpp", *libraries], cwd=rtl, check=True)
            subprocess.run([obj / f"V{top}"], cwd=directory, check=True)
        else:
            subprocess.run(command, cwd=rtl, check=True)
            archive = f"V{top}__ALL.a"
            subprocess.run(["make", "-j2", "-f", f"V{top}.mk", archive], cwd=obj, check=True)
            libraries.append(obj / archive)
            flags.append(f"-I{obj}")


if __name__ == "__main__":
    output = Path(tempfile.mkdtemp(prefix="pararisc-backend-"))
    print("RTL and simulator output:", output, flush=True)
    for case in CASES:
        run_case(output / f"d{case[0]}c{case[1]}i{case[2]}", case)
