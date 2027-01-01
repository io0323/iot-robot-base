#!/usr/bin/env bash
# 実機と同じ Debian 13 の arm64 で、実機用の motiond をビルドして単体試験をする。コンテナの中で動かす。
set -euo pipefail

build_dir=${1:-/tmp/build-rpi}
. /etc/os-release
[[ $VERSION_ID == 13 && $(uname -m) == aarch64 ]] || {
  echo "Debian 13 の arm64 ではない: $PRETTY_NAME $(uname -m)" >&2
  exit 1
}
apt-get update -qq
apt-get install -y -qq --no-install-recommends \
  ca-certificates cmake g++ libgpiod-dev ninja-build pkg-config python3-venv >/dev/null
echo "libgpiod $(pkg-config --modversion libgpiod)"
cmake -S robot/motiond -B "$build_dir" -G Ninja -DCMAKE_BUILD_TYPE=Debug \
  -DROBOT_BASE_SANITIZE=ON -DROBOT_BASE_RPI=ON
cmake --build "$build_dir"
if [[ -n ${ROBOT_BASE_GPIO_SIM:-} ]]; then
  # 本物の割り込みを通すので、ほかの試験と重ねず、繰り返して確かめる
  "$build_dir/motiond_tests" --gtest_filter='GpioSimTest.*' --gtest_repeat=100 --gtest_brief=1
fi
ctest --test-dir "$build_dir" --output-on-failure -j4

# 部品を確かめる道具は、人のいない所では何も動かさない。断るときの終了の値は 2
refused() {
  local status=0
  echo move | ROBOT_BASE_RUNTIME_DIR=$runtime "$build_dir/robot-base-hwcheck" "$@" || status=$?
  [[ $status == 2 ]] || { echo "断らなかった（$status）: $*" >&2; exit 1; }
}
runtime=$(mktemp -d)
refused wheel left
refused wheel left --move
refused wheel left --move --output 0.5
# motiond が動いている間は、読むだけの確認も断る
exec 9>"$runtime/motiond.lock"
flock -n 9
refused
exec 9>&-

# libgpiod がある所でしか調べられないファイル
python3 -m venv /tmp/tidy
/tmp/tidy/bin/pip install -q "$(grep '^clang-tidy==' requirements-dev.in)"
/tmp/tidy/bin/clang-tidy -p "$build_dir" --quiet \
  robot/motiond/src/hal/rpi/linux_os.cpp robot/motiond/src/hwcheck/main.cpp
