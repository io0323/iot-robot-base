#!/usr/bin/env bash
# clang-tidy を、ファイルごとに並べて動かす。
set -euo pipefail

build_dir=$1
extra=()
if [[ $(uname) == Darwin ]]; then
  # pip で入れた clang-tidy は、Xcode の SDK の場所を知らない
  extra+=("--extra-arg=-isysroot$(xcrun --show-sdk-path)")
fi
# libgpiod が要るファイルは、tools/test_rpi.sh で調べる
find robot/motiond/src -name '*.cpp' ! -name linux_os.cpp ! -path '*/hwcheck/main.cpp' -print0 |
  xargs -0 -n1 -P4 .venv/bin/clang-tidy -p "$build_dir" --quiet ${extra[@]+"${extra[@]}"}
