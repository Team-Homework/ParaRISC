FRAMEWORK_DIR := $(patsubst %/,%,$(dir $(abspath $(lastword $(MAKEFILE_LIST)))))
.DEFAULT_GOAL := code
CONFIG ?= config.mk
-include $(CONFIG)

# Defaults also work when a student omits the optional config.mk.
PYTHON ?= python3
APPIMAGE ?= $(FRAMEWORK_DIR)/cpu2026-tools-x86_64.AppImage
VERILATOR ?=
YOSYS ?=
ABC ?=
STA ?=
ASAP7_LIB ?=
BUILD_MAKE ?= make
CXX ?= g++
AR ?= ar
SIM ?=
TESTCASES ?= $(FRAMEWORK_DIR)/testcases
BUILD ?= build
SYNTH_OUT ?= $(BUILD)/synth
MODE ?= opt
CLOCK_PERIOD_NS ?= 2.0
ABC_DRIVING_CELL ?= INVx1_ASAP7_75t_R
ABC_LOAD_FF ?= 5.0
PROGRAM ?= program.bin
EXPECTED ?=
Case ?=
JOBS ?= 4
MAX_CYCLES ?= 1000000
LATENCY ?= 10
MILL ?= mill
RTL_DIR ?= $(FRAMEWORK_DIR)/verilog/generated
WAVE ?=
LOG ?=
ifneq ($(strip $(BLACKBOXES)),)
$(error BLACKBOXES has been removed; instantiate sram_fakeram instead)
endif

CHISEL_MODULES := decoder adder execute muldiv rob rat arf rename source-operand operand-entry issue-choice local-logic backend bus core
.PHONY: code help rtl check-rtl frontend $(CHISEL_MODULES) env-check build run test perf synth clean

rtl:
	$(MILL) --no-server chisel.run --out "$(RTL_DIR)" $(TOP_ARGS)

# Compare both files without overwriting the reviewed OJ submission.
check-rtl: rtl
	cmp verilog/filelist.f "$(RTL_DIR)/filelist.f"
	cmp verilog/student_top.sv "$(RTL_DIR)/student_top.sv"

.PHONY: memory lsu dcache
memory lsu dcache:
	$(MILL) --no-server chisel.runMain pararisc.GenerateDCache --module $@ --out "$(BUILD)/$@/rtl" $(MEMORY_ARGS)

frontend:
	$(MILL) --no-server chisel.runMain pararisc.fetch.GenerateMultiFrontend --out "$(BUILD)/multi-frontend/rtl" $(FRONTEND_ARGS)

rat: MODULE_ARGS = $(RAT_ARGS)
arf: MODULE_ARGS = $(ARF_ARGS)
rename: MODULE_ARGS = $(RENAME_ARGS)
bus: MODULE_ARGS = $(BUS_ARGS)
$(filter-out rat arf rename adder bus,$(CHISEL_MODULES)): MODULE_ARGS = $(BACKEND_ARGS)
$(CHISEL_MODULES):
	$(MILL) --no-server chisel.run --module $@ --out "$(BUILD)/$@/rtl" $(MODULE_ARGS)

# An explicit FILELIST always supplies its own RTL. Local development builds
# regenerate when Mill is available. TOP_ARGS must never silently use a snapshot.
ifeq ($(origin FILELIST),undefined)
ifneq ($(strip $(TOP_ARGS) $(shell command -v "$(MILL)" 2>/dev/null)),)
build synth: rtl
build synth: FILELIST = $(RTL_DIR)/filelist.f
endif
endif
FILELIST ?= verilog/filelist.f

env-check:
	"$(PYTHON)" "$(FRAMEWORK_DIR)/tools/check_env.py" --mill "$(MILL)"

# Plain make / make code pins the submitted RTL even on a developer machine.
# Explicit TOP_ARGS instead request a fresh parameterized build.
# Prefer the judge's Verilator over extracting the bundled AppImage in its sandbox.
ifeq ($(APPIMAGE),$(FRAMEWORK_DIR)/cpu2026-tools-x86_64.AppImage)
code: APPIMAGE := $(if $(shell command -v verilator 2>/dev/null),,$(APPIMAGE))
endif
code:
	rm -f -- code
	$(MAKE) --no-print-directory -f "$(FRAMEWORK_DIR)/Makefile" build CONFIG="$(CONFIG)" APPIMAGE="$(APPIMAGE)" \
		$(if $(strip $(TOP_ARGS)),,FILELIST="$(FILELIST)")
	cp -- "$(BUILD)/sim" code

help:
	@echo 'Chisel: make rtl (generate Verilog); make env-check (isolated full toolchain check)'
	@echo 'Release: make check-rtl (compare current Chisel output with verilog/student_top.sv)'
	@echo 'Chisel modules: $(CHISEL_MODULES)'
	@echo 'CPU: make rtl [TOP_ARGS="--dispatch-width 2 --issue-width 3 --commit-width 2"]'
	@echo 'Memory: make memory|lsu|dcache [MEMORY_ARGS="--dcache-ways 2 --mshrs 4"]'
	@echo 'Frontend: make frontend [FRONTEND_ARGS="--fetch-width 2 --icache-ways 1"]'
	@echo 'Bus: make bus [BUS_ARGS="--max-outstanding 16"]'
	@echo 'Backend: make backend [BACKEND_ARGS="--dispatch-width 2 --commit-width 2 --issue-width 3 --rob 32 --iq-entries 8"]'
	@echo 'Rename: make rename [RENAME_ARGS="--dispatch-width 2 --commit-width 2 --rob 32 --generation-bits 8 --checkpoints 3"]'
	@echo 'RAT and ARF use RAT_ARGS and ARF_ARGS with the same options as Rename.'
	@echo 'Host prerequisites: Python 3.10+, GNU Make, G++ (C++17), and binutils. No Docker required.'
	@echo 'Configure APPIMAGE or native VERILATOR/YOSYS/ABC/STA/ASAP7_LIB in config.mk.'
	@echo 'make build [FILELIST=verilog/filelist.f BUILD=build JOBS=4]'
	@echo 'make run PROGRAM=program.bin EXPECTED=186 [WAVE=trace.vcd] [LOG=run.log]'
	@echo 'make test [Case=correctness_add_to_100] [SIM=/path/to/prebuilt/sim]'
	@echo 'make perf [Case=perf_median] [SIM=/path/to/prebuilt/sim]'
	@echo 'make synth [MODE=opt|diagnose CLOCK_PERIOD_NS=2.0 FILELIST=verilog/filelist.f]'
	@echo '  ABC constraints: ABC_DRIVING_CELL=INVx1_ASAP7_75t_R ABC_LOAD_FF=5.0'
	@echo '  Outputs: SYNTH_OUT/MODE/ (SYNTH_OUT defaults to build/synth)'
	@echo 'make clean  (removes BUILD, SYNTH_OUT and code)'
	@echo 'make / make code: compile checked-in RTL with Verilator and produce ./code for OJ'

build:
	"$(PYTHON)" "$(FRAMEWORK_DIR)/scripts/build.py" --filelist "$(FILELIST)" --out "$(BUILD)" --jobs $(JOBS) \
		--appimage "$(APPIMAGE)" --cxx "$(CXX)" --ar "$(AR)" --make "$(BUILD_MAKE)" \
		$(if $(VERILATOR),--verilator "$(VERILATOR)",)

ifeq ($(strip $(SIM)),)
run test perf: build
endif

run:
	@test -n "$(EXPECTED)" || (echo 'EXPECTED=... is required for make run' >&2; exit 2)
	"$(PYTHON)" "$(FRAMEWORK_DIR)/scripts/run.py" "$(PROGRAM)" --build "$(BUILD)" \
		--expected $(EXPECTED) --max-cycles $(MAX_CYCLES) --latency $(LATENCY) \
		$(if $(SIM),--sim "$(SIM)",) $(if $(WAVE),--wave "$(WAVE)",) \
		$(if $(LOG),--log "$(LOG)",)

test:
	"$(PYTHON)" "$(FRAMEWORK_DIR)/scripts/testcase.py" --kind correctness --build "$(BUILD)" \
		--testcases "$(TESTCASES)" --max-cycles $(MAX_CYCLES) --latency $(LATENCY) \
		$(if $(SIM),--sim "$(SIM)",) $(if $(Case),--case "$(Case)",)

perf:
	"$(PYTHON)" "$(FRAMEWORK_DIR)/scripts/testcase.py" --kind perf --build "$(BUILD)" \
		--testcases "$(TESTCASES)" --max-cycles $(MAX_CYCLES) --latency $(LATENCY) \
		$(if $(SIM),--sim "$(SIM)",) $(if $(Case),--case "$(Case)",)

synth:
	"$(PYTHON)" "$(FRAMEWORK_DIR)/scripts/synth.py" --filelist "$(FILELIST)" --out "$(SYNTH_OUT)" \
		--mode "$(MODE)" --clock-period "$(CLOCK_PERIOD_NS)" \
		--abc-driving-cell "$(ABC_DRIVING_CELL)" --abc-load-ff "$(ABC_LOAD_FF)" \
		--appimage "$(APPIMAGE)" $(if $(YOSYS),--yosys "$(YOSYS)",) \
		$(if $(ABC),--abc "$(ABC)",) $(if $(STA),--sta "$(STA)",) \
		$(if $(ASAP7_LIB),--asap7-lib "$(ASAP7_LIB)",)

clean:
	rm -rf -- "$(BUILD)" "$(SYNTH_OUT)"
	rm -f -- code
