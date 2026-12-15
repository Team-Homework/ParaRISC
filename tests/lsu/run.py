"""用真实 SRAM 和有序 MemPort 从机检查并行缺失、合并、转发和恢复。"""

import json
from pathlib import Path
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def run(out, mshrs, loads, stores, credits):
    args = (f"--dcache-bytes 1024 --dcache-ways 2 --line-bytes 32 "
            f"--mshrs {mshrs} --load-slots {loads} --store-slots {stores} --max-outstanding {credits}")
    subprocess.run(["make", "lsu", f"BUILD={out}", f"MEMORY_ARGS={args}"], cwd=ROOT, check=True)
    rtl = out / "lsu/rtl"
    params = json.loads((rtl / "elaboration.json").read_text())
    if params != dict(bytes=1024, ways=2, lineBytes=32, mshrs=mshrs, loadSlots=loads,
                      storeSlots=stores, maxOutstanding=credits, robEntries=32, generationBits=2):
        raise ValueError(params)
    obj = out / "obj"
    subprocess.run([
        "verilator", "--cc", "--exe", "--build", "-j", "2", "--assert",
        "--top-module", "LoadStoreUnit", "--Mdir", obj, "-Iverification",
        "-Iverification/assert", "-f", "filelist.f",
        "verification/assert/layers-LoadStoreUnit-Verification-Assert.sv",
        ROOT / "scripts/ram/sram_fakeram.sv", "-CFLAGS", f"-std=c++17 -DMSHRS={mshrs}",
        HERE / "lsu.cpp",
    ], cwd=rtl, check=True)
    subprocess.run([obj / "VLoadStoreUnit"], cwd=out, check=True, timeout=90)


if __name__ == "__main__":
    output = Path(tempfile.mkdtemp(prefix="pararisc-lsu-"))
    print("RTL and simulator output:", output, flush=True)
    for config in [(4, 8, 16, 16), (3, 5, 4, 3), (1, 1, 2, 1)]:
        run(output / f"mshrs-{config[0]}", *config)
