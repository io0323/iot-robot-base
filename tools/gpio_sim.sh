#!/usr/bin/env bash
# カーネルの gpio-sim で、Raspberry Pi 4 と同じ名前の GPIO を作り、その場所を表示する。root で動かす。
# 使えないカーネルでは、何も表示せずに終わる。
set -euo pipefail

modprobe gpio-sim 2>/dev/null || exit 0
mountpoint -q /sys/kernel/config || mount -t configfs none /sys/kernel/config
chip=/sys/kernel/config/gpio-sim/robot-base
mkdir -p "$chip/bank0"
echo pinctrl-bcm2711 >"$chip/bank0/label"
echo 58 >"$chip/bank0/num_lines"
echo 1 >"$chip/live"
echo "/sys/devices/platform/$(cat "$chip/dev_name")/$(cat "$chip/bank0/chip_name")"
