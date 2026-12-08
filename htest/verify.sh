#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
O=$(realpath -m "${1:-build/verify}")
rm -rf "$O"; mkdir -p "$O"
verilator --binary --assert -Wall -Wno-DECLFILENAME -Wno-UNUSEDSIGNAL -Mdir "$O/obj" --top-module xxcore_tb rtl/xxcore_top.sv htest/xxcore_tb.sv
"$O/obj/Vxxcore_tb" | tee "$O/verify.log"
grep -q '^PASS xxcore:' "$O/verify.log"
