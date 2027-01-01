#!/usr/bin/env bash
# tools/test_setup.sh のコンテナの中だけで動かす。OS の設定を変えるので、ほかの所では動かさない。
set -euo pipefail

[[ -f /.dockerenv && $(ps -p 1 -o comm= 2>/dev/null || cat /proc/1/comm) == systemd ]] || {
  echo "試験用のコンテナの中ではない" >&2
  exit 2
}
passed() { echo "合格：$*"; }
failed() { echo "不合格：$*" >&2; exit 1; }
expect() { local what=$1; shift; "$@" || failed "$what"; passed "$what"; }

# 本物の OS では、systemd が起動時に行う。ないと、サービスに秘密の値が渡らない
mount --make-rshared /
services=(robot-base-motiond robot-base-behavior robot-base-api)
etc=/etc/robot-base
# 起動の途中で /tmp が作り直される。終わるのを待ち、控えも /tmp には置かない
timeout 60 systemctl is-system-running --wait >/dev/null || true
install -d /work/out /boot/firmware
# 開発機の作りかけのものは持ち込まない
tar -C /src --exclude='build*' --exclude=__pycache__ --exclude='.pytest_cache' -c robot tools requirements.lock |
  tar -C /work -x
printf '# 前からある行\ndtparam=audio=on\n[cm4]\notg_mode=1\n' >/boot/firmware/config.txt
cp /boot/firmware/config.txt /work/out/config.before
apt-get update -qq
setup=/work/robot/deploy/setup.sh

# 中身、権限、持ち主、リンクの先。更新の時刻も比べ、書き直していないことを確かめる
snapshot() {
  { find /etc /opt /boot /var/lib/robot-base /usr/local -xdev \
    -printf '%p %y %m %u:%g %l %T@\n' 2>/dev/null || true
    dpkg-query -W -f '${Package} ${Version} ${Status}\n'; } | LC_ALL=C sort
}

echo "== 変える内容だけを見る"
snapshot >/work/out/0
"$setup" --dry-run >/work/out/dry.txt
snapshot >/work/out/1
expect "--dry-run は何も変えない" cmp /work/out/0 /work/out/1
grep -q '変更：/boot/firmware/config.txt' /work/out/dry.txt || failed "--dry-run が config.txt の変更を見せない"

echo "== 入れる"
"$setup" >/work/out/first.txt
cat /work/out/first.txt
for service in "${services[@]}"; do
  ! systemctl is-active --quiet "$service" || failed "確かめる前に $service が動いた"
done
passed "初めて入れたときは、何も動かさない"
head -4 /boot/firmware/config.txt | cmp - /work/out/config.before || failed "config.txt の、前からある行が変わった"
cmp /boot/firmware/config.txt.robot-base-* /work/out/config.before || failed "config.txt の控えが違う"
passed "config.txt は控えを取り、自分の区画だけを足す"

echo "== もう一度入れる"
snapshot >/work/out/1
"$setup" >/work/out/second.txt
snapshot >/work/out/2
diff /work/out/1 /work/out/2 || failed "2回目で結果が変わった"
grep -qx "変えるものはない" /work/out/second.txt || failed "2回目に何かを変えようとした"
passed "2回実行しても結果が変わらない"

echo "== サービス"
systemctl daemon-reload
systemd-tmpfiles --create /etc/tmpfiles.d/robot-base.conf
if ! timeout 60 systemctl start "${services[@]}"; then
  journalctl --no-pager -n 60
  failed "サービスが起動しない"
fi
for service in "${services[@]}"; do
  systemctl is-active --quiet "$service" || failed "$service が動いていない"
done
passed "部品が1つもなくても、3つとも起動する"
python3 - <<'PYTHON' || failed "robot-api が答えない"
import json, urllib.request
info = json.load(urllib.request.urlopen("http://127.0.0.1:8080/v1/info", timeout=5))
assert info["pairing_open"] is True, info
PYTHON
passed "robot-api が答え、秘密の値を受け取れている"

# サービスと同じ制限の中で、開けるものを調べる。部品はないので、権限があれば ENXIO か ENODEV になる
mknod -m 660 /dev/i2c-1 c 89 1; chgrp i2c /dev/i2c-1
rm -f /dev/gpiochip0; mknod -m 660 /dev/gpiochip0 c 254 250; chgrp gpio /dev/gpiochip0
mknod -m 660 /dev/spidev0.0 c 153 0; chgrp spi /dev/spidev0.0
cat >/opt/probe.py <<'PYTHON'
import errno, grp, os, sys
def allowed(path, flags=os.O_RDWR):
    try:
        os.close(os.open(path, flags))
    except OSError as error:
        return error.errno in (errno.ENXIO, errno.ENODEV)
    return True
secret = "/etc/robot-base/pairing.secret"
passed = "/run/credentials/robot-base-api.service/pairing.secret"
groups = {grp.getgrgid(number).gr_name for number in os.getgroups()}
found = {
    "gpio": allowed("/dev/gpiochip0"), "i2c": allowed("/dev/i2c-1"), "spi": allowed("/dev/spidev0.0"),
    "pwm": "gpio" in groups, "camera": "video" in groups, "sound": "audio" in groups,
    "power": os.access("/run/robot-base-power", os.W_OK | os.X_OK),
    "secret": allowed(secret, os.O_RDONLY) or allowed(passed, os.O_RDONLY),
    "program": os.access("/opt/robot-base/current/bin", os.W_OK),
    "settings": os.access("/etc/robot-base", os.W_OK),
}
print("probe", " ".join(name for name, value in found.items() if value) or "none")
PYTHON
probe() {
  local service=$1 expected=$2 unit=/run/systemd/system/probe-$1.service found
  sed -e '/^ExecStart=/d' -e '/^LoadCredential=/d' -e '/PAIRING_SECRET_FILE/d' -e '/^Restart/d' \
    -e '/^WatchdogSec/d' -e 's/^Type=.*/Type=oneshot\nStandardOutput=journal\nExecStart=\/usr\/bin\/python3 \/opt\/probe.py/' \
    "/etc/systemd/system/$service.service" >"$unit"
  systemctl daemon-reload
  systemctl start "probe-$service"
  for _ in {1..20}; do
    found=$(journalctl -u "probe-$service" -o cat --no-pager | sed -n 's/^probe //p' | tail -1)
    [[ -n $found ]] && break
    sleep 0.2
  done
  echo "$service が使えるもの：$found"
  [[ $found == "$expected" ]] || failed "$service の権限が違う（期待：$expected）"
}
probe robot-base-motiond "gpio i2c pwm"
probe robot-base-behavior "spi camera sound power"
# 秘密の値は、渡したサービスのほかからは、置き場所が分かっても読めない。受け取れることは、上で確かめた
probe robot-base-api "none"
passed "権限が、決めたとおりに分かれている"

echo "== 監視と再起動"
restarts() { systemctl show -p NRestarts --value robot-base-motiond; }
before=$(restarts)
kill -STOP "$(systemctl show -p MainPID --value robot-base-motiond)"
for _ in {1..50}; do [[ $(restarts) -gt $before ]] && break; sleep 0.1; done
[[ $(restarts) -gt $before ]] || failed "固まった motiond が再起動されない"
passed "固まった motiond を、systemd が再起動する"
for service in "${services[@]}"; do
  kill -KILL "$(systemctl show -p MainPID --value "$service")"
done
sleep 5
for service in "${services[@]}"; do
  systemctl is-active --quiet "$service" || failed "$service が再起動されない"
done
passed "異常終了した3つを、systemd が再起動する"

echo "== motiond が動いている間の、確認用の道具"
status=0
/opt/robot-base/current/bin/robot-base-hwcheck </dev/null || status=$?
[[ $status == 2 ]] || failed "motiond が動いているのに始めた（$status）"
passed "motiond が動いている間は断る"

echo "== 電源を切る依頼"
# 本当には切らず、呼ばれたことだけを見る
install -d /etc/systemd/system/robot-base-poweroff.service.d
printf '[Service]\nExecStart=\nExecStart=/usr/bin/rm -f /run/robot-base-power/poweroff\nExecStart=/usr/bin/touch /run/poweroff-called\n' \
  >/etc/systemd/system/robot-base-poweroff.service.d/test.conf
systemctl daemon-reload
runuser -u robot-base -G robot-base-power -- touch /run/robot-base-power/poweroff
for _ in {1..30}; do [[ -e /run/poweroff-called ]] && break; sleep 0.1; done
[[ -e /run/poweroff-called && ! -e /run/robot-base-power/poweroff ]] || failed "依頼が届かない"
passed "behavior の印で、root のサービスが電源を切る（試験では切らない）"
rm -r /etc/systemd/system/robot-base-poweroff.service.d
systemctl daemon-reload

echo "== 更新と、前の版へ戻す"
echo '# 機体に合わせた値' >>$etc/robot.toml
echo '{"実機": true}' >$etc/camera.json
sha256sum $etc/* >/work/out/settings
old=$(readlink /opt/robot-base/current)
echo '# 新しい版' >>/work/robot/deploy/robot-base.modules.conf
"$setup" >/work/out/update.txt
new=$(readlink /opt/robot-base/current)
[[ $new != "$old" && $(readlink /opt/robot-base/previous) == "$old" ]] || failed "版が入れ替わらない"
sha256sum --check --quiet /work/out/settings || failed "更新で、設定か秘密の値が変わった"
grep -q '新しい版' /etc/modules-load.d/robot-base.conf || failed "設定のファイルが更新されない"
passed "更新しても、robot.toml、camera.json、pairing.secret は変わらない"
"$setup" rollback >/work/out/rollback.txt
[[ $(readlink /opt/robot-base/current) == "$old" ]] || failed "前の版に戻らない"
! grep -q '新しい版' /etc/modules-load.d/robot-base.conf || failed "設定のファイルが戻らない"
sha256sum --check --quiet /work/out/settings || failed "戻すときに、設定か秘密の値が変わった"
sleep 3
for service in "${services[@]}"; do
  systemctl is-active --quiet "$service" || failed "戻した後に $service が動いていない"
done
passed "1つ前の版へ戻せる"
python3 -c 'import sqlite3; sqlite3.connect("/var/lib/robot-base/robot.db").execute("PRAGMA user_version=99")'
"$setup" rollback >/work/out/refused.txt 2>&1 && failed "新しい DB のまま、前の版へ戻した"
[[ $(readlink /opt/robot-base/current) == "$old" ]] || failed "断ったのに、版が変わった"
passed "DB が新しすぎるときは、戻さずに断る"

secret=$(cat $etc/pairing.secret)
[[ ${#secret} -ge 32 && $(stat -c '%a %U:%G' $etc/pairing.secret) == "600 root:root" ]] || failed "秘密の値の形か権限が違う"
! grep -qF "$secret" /work/out/*.txt || failed "秘密の値を表示した"
! journalctl --no-pager | grep -qF "$secret" || failed "秘密の値がログに出た"
passed "秘密の値は、表示にもログにも出ない"
"$setup" qr >/work/out/qr.txt
grep -q '^id: robot-base-01' /work/out/qr.txt || failed "QR コードを表示できない"
passed "ペアリング用の QR コードを表示できる"
echo "すべて合格"
