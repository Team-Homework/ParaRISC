"""在独立目录从工作树生成整机，检查多发射/回退配置，并可运行完整课程验收。"""

import argparse
import hashlib
import json
import math
from pathlib import Path
import re
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
PROFILES = {
    "default": "",
    "dual": "--dispatch-width 2 --issue-width 2 --commit-width 1 --rob 13 --iq-entries 6 "
            "--dcache-ways 4 --line-bytes 32 --mshrs 3 --load-slots 5 --store-slots 4 --max-outstanding 3",
    "single": "--dispatch-width 1 --issue-width 1 --commit-width 1 --rob 8 --iq-entries 4 "
              "--generation-bits 1 --dcache-ways 1 --line-bytes 16 --mshrs 1 --load-slots 1 "
              "--store-slots 2 --max-outstanding 1 --posted 0",
}


def run(log, *command):
    print(*command, flush=True)
    with log.open("w") as output:
        subprocess.run(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, check=True)
    return log.read_text()


def directed(directory, sim):
    # 多条 Store 覆盖同一字节，Load 要合并不同年龄的写。首次 BEQ 即跳过错误路径的退出写。
    # 紧随 DIV/REM 的 LW 与除法器竞争完成口，故意在退出前留下普通写请求。
    code = [
        0x800000b7,  # lui  x1,0x80000
        0x00001137,  # lui  x2,1
        0x12300193,  # addi x3,x0,0x123
        0x00312023,  # sw   x3,0(x2)
        0x08000213,  # addi x4,x0,128
        0x004100a3,  # sb   x4,1(x2)
        0x0ab00213,  # addi x4,x0,171
        0x004100a3,  # sb   x4,1(x2)
        0x00012283,  # lw   x5,0(x2)
        0x00318463,  # beq  x3,x3,+8
        0x0000a023,  # sw   x0,0(x1)
        0x0232d333,  # divu x6,x5,x3
        0x0232f3b3,  # remu x7,x5,x3
        0x00012403,  # lw   x8,0(x2)
        0x00730333,  # add  x6,x6,x7
        0x00830333,  # add  x6,x6,x8
        0x00612223,  # sw   x6,4(x2)
        0x0060a023,  # sw   x6,0(x1)
    ]
    image = directory / "hazards.bin"
    image.write_bytes(struct.pack(f"<{len(code)}I", *code))
    value = 0xab23
    expected = value + sum(divmod(value, 0x123))
    for latency in (1, 10, 20, 65):
        run(directory / f"latency-{latency}.log", str(sim), str(image), str(expected), "20000", str(latency))


def check(directory, args, profile):
    directory.mkdir()
    rtl = directory / "rtl"
    run(directory / "generate.log", "make", "rtl", f"RTL_DIR={rtl}", f"TOP_ARGS={PROFILES[profile]}")
    top = rtl / "student_top.sv"
    if (rtl / "filelist.f").read_text().strip() != top.name or "module student_top(" not in top.read_text():
        raise RuntimeError("unexpected student_top filelist")
    print(profile, (rtl / "elaboration.json").read_text().strip(), flush=True)
    inputs = sorted((ROOT / "src").rglob("*.scala")) + [ROOT / "Makefile", ROOT / "build.mill", top]
    hashes = [hashlib.sha256(f.read_bytes()).hexdigest() + "  " + str(f) for f in inputs]
    (directory / "sha256.txt").write_text("\n".join(hashes) + "\n")
    build = directory / "simulation"
    filelist = f"FILELIST={rtl / 'filelist.f'}"
    run(directory / "build.log", "make", "build", filelist, f"BUILD={build}", f"JOBS={args.jobs}")
    sim = build / "sim"
    directed(directory, sim)
    print(f"{profile}: PASS directed", flush=True)
    if not args.full:
        return
    common = [f"SIM={sim}", f"TESTCASES={args.testcases.resolve()}", "MAX_CYCLES=20000000", "LATENCY=10"]
    tests = run(directory / "correctness.log", "make", "test", *common)
    perf = run(directory / "perf.log", "make", "perf", *common)
    print(tests.splitlines()[-1], perf, flush=True)
    cases = re.findall(r"^(perf_\S+)\s+(\d+)\s+(\d+)\s+", perf, re.M)
    if "Results: 19 passed, 0 failed" not in tests or len(cases) != 6:
        raise RuntimeError("incomplete course tests")
    if args.synth:
        synth = directory / "synth"
        run(directory / "synth.log", "make", "synth", filelist, f"SYNTH_OUT={synth}", "MODE=opt")
        report = json.loads((synth / "opt/report.json").read_text())
        ipc = math.exp(sum(math.log(int(n) / int(c)) for _, n, c in cases) / len(cases))
        area = report["area"]["area_um2"]
        freq = report["timing"]["estimated_fmax_mhz"]
        print(f"IPC={ipc:.8f} area={area:.3f} Fmax={freq:.4f} MHz")
        if not (ipc >= 1.0985 and area <= 36000 and freq >= 500):
            raise RuntimeError("104-point thresholds not met")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=[*PROFILES, "all"], default="default")
    parser.add_argument("--testcases", type=Path, default=ROOT / "testcases")
    parser.add_argument("--jobs", type=int, default=2)
    parser.add_argument("--full", action="store_true", help="run all official correctness and performance cases")
    parser.add_argument("--synth", action="store_true", help="also require the 104-point synthesis thresholds")
    args = parser.parse_args()
    if args.synth and not args.full:
        parser.error("--synth requires --full")
    output = Path(tempfile.mkdtemp(prefix="pararisc-core-"))
    print("Output:", output, flush=True)
    for profile in (PROFILES if args.profile == "all" else [args.profile]):
        check(output / profile, args, profile)
