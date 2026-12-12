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
FILELIST ?= verilog/filelist.f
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

.PHONY: code help rtl decoder adder execute multiplier muldiv rat arf rename source-operand operand-entry issue-choice local-logic env-check build run test perf synth clean

rtl:
	$(MILL) --no-server chisel.run --out "$(RTL_DIR)"

decoder:
	$(MILL) --no-server chisel.run --module decoder --out "$(BUILD)/decoder/rtl"

adder:
	$(MILL) --no-server chisel.run --module adder --out "$(BUILD)/adder/rtl"

execute:
	$(MILL) --no-server chisel.run --module execute --out "$(BUILD)/execute/rtl"

multiplier:
	$(MILL) --no-server chisel.run --module multiplier --out "$(BUILD)/multiplier/rtl"

muldiv:
	$(MILL) --no-server chisel.run --module muldiv --out "$(BUILD)/muldiv/rtl"

rat:
	$(MILL) --no-server chisel.run --module rat --out "$(BUILD)/rat/rtl" $(RAT_ARGS)

arf:
	$(MILL) --no-server chisel.run --module arf --out "$(BUILD)/arf/rtl" $(ARF_ARGS)

rename:
	$(MILL) --no-server chisel.run --module rename --out "$(BUILD)/rename/rtl" $(RENAME_ARGS)

source-operand:
	$(MILL) --no-server chisel.run --module source-operand --out "$(BUILD)/source-operand/rtl"

operand-entry:
	$(MILL) --no-server chisel.run --module operand-entry --out "$(BUILD)/operand-entry/rtl"

issue-choice:
	$(MILL) --no-server chisel.run --module issue-choice --out "$(BUILD)/issue-choice/rtl"

local-logic:
	$(MILL) --no-server chisel.run --module local-logic --out "$(BUILD)/local-logic/rtl"

# Custom filelists (including the isolated environment check) supply their RTL.
ifeq ($(abspath $(FILELIST)),$(FRAMEWORK_DIR)/verilog/filelist.f)
build synth: rtl
endif

env-check:
	"$(PYTHON)" "$(FRAMEWORK_DIR)/tools/check_env.py" --mill "$(MILL)"

# OJ always builds RTL and collects ./code. SIM affects local run/test/perf only.
code:
	rm -f -- code
	$(MAKE) --no-print-directory -f "$(FRAMEWORK_DIR)/Makefile" build CONFIG="$(CONFIG)"
	cp -- "$(BUILD)/sim" code

help:
	@echo 'Chisel: make rtl (generate Verilog); make env-check (isolated full toolchain check)'
	@echo 'Decoder: make decoder (generate RTL)'
	@echo 'Adder32: make adder (generate RTL)'
	@echo 'Execute: make execute (generate RTL)'
	@echo 'Multiplier: make multiplier (generate RTL)'
	@echo 'MulDiv: make muldiv (generate RTL)'
	@echo 'RAT: make rat [RAT_ARGS="--dispatch-width 2 --commit-width 2 --rob 32 --generation-bits 8 --checkpoints 3"]'
	@echo 'ARF: make arf [ARF_ARGS="--dispatch-width 2 --commit-width 2"]'
	@echo 'Rename: make rename [RENAME_ARGS="--dispatch-width 2 --commit-width 2 --rob 32 --generation-bits 8 --checkpoints 3"]'
	@echo 'SourceOperand: make source-operand (generate RTL)'
	@echo 'OperandEntry: make operand-entry (generate RTL)'
	@echo 'IssueChoice: make issue-choice (generate RTL)'
	@echo 'LocalLogic: make local-logic (generate RTL)'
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
	@echo 'make / make code: compile RTL and produce ./code for OJ'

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
