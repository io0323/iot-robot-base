#!/bin/bash
# 試験用の iOS シミュレーターを用意し、その番号を出す。人が使っているものには触れない。
set -euo pipefail

NAME="robot-base-test"

found=$(xcrun simctl list devices available | sed -nE "s/^ *$NAME \(([0-9A-F-]+)\).*/\1/p" | head -1)
if [ -z "$found" ]; then
	# iOS 26 のシミュレーターは、試験が作った指の動きを捨てることがある。iOS 18 があれば、そちらを使う
	# 名前の後ろに機種が付くものは、その機種でしか使えない
	runtimes=$(xcrun simctl list runtimes available | sed -nE 's/^iOS .* - (com\.apple\..*\.iOS-[0-9]+-[0-9]+)$/\1/p')
	runtime=$(grep "iOS-18-" <<<"$runtimes" | tail -1 || true)
	runtime=${runtime:-$(tail -1 <<<"$runtimes")}
	kind=$(xcrun simctl list devicetypes | sed -nE 's/^iPhone 16 \((com\.apple\.[^)]+)\)$/\1/p' | tail -1)
	found=$(xcrun simctl create "$NAME" "$kind" "$runtime")
fi
xcrun simctl bootstatus "$found" -b >/dev/null
# 本体を作り直すと、前の登録は使えない。アプリも入れ直した状態から始める
xcrun simctl uninstall "$found" com.io.iot.robot.base
echo "$found"
