#!/bin/bash
# 試験用の iOS シミュレーターを用意し、その番号を出す。人が使っているものには触れない。
set -euo pipefail

NAME="robot-base-test"

found=$(xcrun simctl list devices available | sed -nE "s/^ *$NAME \(([0-9A-F-]+)\).*/\1/p" | head -1)
if [ -z "$found" ]; then
	# 入っている中で、いちばん新しい OS を使う
	runtime=$(xcrun simctl list runtimes available | sed -nE 's/^iOS .* - (com\.apple\.[^ ]+)$/\1/p' | tail -1)
	kind=$(xcrun simctl list devicetypes | sed -nE 's/^iPhone 1[67] \((com\.apple\.[^)]+)\)$/\1/p' | tail -1)
	found=$(xcrun simctl create "$NAME" "$kind" "$runtime")
fi
xcrun simctl bootstatus "$found" -b >/dev/null
# 本体を作り直すと、前の登録は使えない。アプリも入れ直した状態から始める
xcrun simctl uninstall "$found" com.io.iot.robot.base
echo "$found"
