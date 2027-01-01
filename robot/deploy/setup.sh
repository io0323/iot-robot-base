#!/usr/bin/env bash
# Raspberry Pi OS（64ビット、Debian 13 系）に、本体のプログラムを入れる。
# 何度実行しても同じ結果になる。すでにある設定と秘密の値は上書きしない。
set -euo pipefail

usage() {
  cat <<'TEXT'
使い方：sudo robot/deploy/setup.sh [--dry-run] [install | rollback | qr]
  install    入れる。更新するときも同じ（初期値）
  rollback   1つ前に入れた版へ戻す
  qr         ペアリング用の QR コードを、端末に表示する
  --dry-run  変える内容だけを表示し、何も変えない
TEXT
}

dry_run=false
action=install
for argument in "$@"; do
  case $argument in
    --dry-run) dry_run=true ;;
    install | rollback | qr) action=$argument ;;
    -h | --help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
  esac
done

source_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
root=/opt/robot-base
etc=/etc/robot-base
boot_config=/boot/firmware/config.txt
services=(robot-base-motiond robot-base-behavior robot-base-api)
begin='# --- robot-base ここから（setup.sh が書き換える） ---'
end='# --- robot-base ここまで ---'
# 本体の部品の試験ではなく、プログラムが使うものだけを入れる
packages=(alsa-utils avahi-daemon ca-certificates cmake g++ i2c-tools libgpiod-dev ninja-build
  pkg-config python3-opencv python3-segno python3-spidev python3-venv)
changed=false
need_reboot=false

fail() { echo "中止：$*" >&2; exit 1; }
# 変えるときは、必ず内容を先に見せる
will() { echo "変更：$*"; changed=true; $dry_run && return 1 || return 0; }

check_machine() {
  . /etc/os-release
  [[ ${VERSION_ID:-} == 13 && $(uname -m) == aarch64 && $(getconf LONG_BIT) == 64 ]] ||
    fail "64ビットの Debian 13 系ではない（${PRETTY_NAME:-不明}、$(uname -m)）"
  $dry_run || [[ $(id -u) == 0 ]] || fail "sudo で実行する"
}

# 同じ中身と権限なら、触らない
put() {
  local from=$1 to=$2 mode=$3
  if [[ -f $to ]] && cmp -s "$from" "$to" && [[ $(stat -c '%a %U:%G' "$to") == "$mode root:root" ]]; then
    return
  fi
  if will "$to"; then
    install -D -m "$mode" -o root -g root "$from" "$to"
  fi
}

put_folder() {
  local path=$1 mode=$2 owner=$3
  if [[ -d $path && $(stat -c '%a %U:%G' "$path") == "$mode $owner" ]]; then
    return
  fi
  if will "フォルダ $path（$mode、$owner）"; then
    install -d -m "$mode" -o "${owner%:*}" -g "${owner#*:}" "$path"
  fi
}

install_packages() {
  local missing=() package
  if apt-cache show python3-picamera2 >/dev/null 2>&1; then
    packages+=(python3-picamera2)
  elif ! dpkg-query -W -f '${Status}' python3-picamera2 2>/dev/null | grep -q 'ok installed'; then
    echo "注意：python3-picamera2 が見つからない。カメラは使えない（sudo apt update の後に、もう一度実行する）"
  fi
  for package in "${packages[@]}"; do
    dpkg-query -W -f '${Status}' "$package" 2>/dev/null | grep -q 'ok installed' || missing+=("$package")
  done
  if ((${#missing[@]})) && will "パッケージを入れる：${missing[*]}"; then
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends "${missing[@]}" >/dev/null
  fi
}

create_user() {
  local group
  # Raspberry Pi OS には初めからある。なければ、サービスの起動に失敗する
  for group in gpio i2c spi video audio robot-base-power; do
    if ! getent group "$group" >/dev/null && will "グループ $group"; then
      groupadd --system "$group"
    fi
  done
  if ! getent passwd robot-base >/dev/null && will "利用者 robot-base"; then
    useradd --system --user-group --no-create-home --home-dir /nonexistent \
      --shell /usr/sbin/nologin robot-base
  fi
  put_folder /var/lib/robot-base 700 robot-base:robot-base
  put_folder "$etc" 755 root:root
}

# 中身から名前を決める。同じ中身なら、作り直さない
release_name() {
  local version digest
  version=$(sed -n 's/^VERSION = "\(.*\)"$/\1/p' "$source_dir/robot/api/robot_base_api/settings.py")
  digest=$(cd "$source_dir" && find robot requirements.lock tools/pairing_qr.py -type f \
    ! -path '*/build*' ! -path '*/__pycache__/*' ! -path '*/tests/*' -print0 |
    LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum | cut -c1-12)
  [[ -n $version ]] || fail "版が分からない"
  echo "$version-$digest"
}

build_release() {
  local release=$1 new=$root/releases/.new build
  [[ -d $release ]] && return
  will "$release を作る（数分かかる）" || return 0
  # 途中で止まった前回の残り。この台本しか書かない場所
  rm -rf /opt/robot-base/releases/.new
  install -d -m 755 "$root" "$root/releases" "$new/bin" "$new/python"
  build=$(mktemp -d /var/tmp/robot-base-build.XXXXXX)
  cmake -S "$source_dir/robot/motiond" -B "$build" -G Ninja -DCMAKE_BUILD_TYPE=RelWithDebInfo \
    -DROBOT_BASE_RPI=ON -DROBOT_BASE_TESTS=OFF >/dev/null
  cmake --build "$build" >/dev/null
  install -m 755 "$build/robot-base-motiond" "$build/robot-base-hwcheck" "$new/bin/"
  rm -rf "${build:?}"
  cp -r "$source_dir/robot/common/robot_base_common" "$source_dir/robot/behavior/robot_base_behavior" \
    "$source_dir/robot/api/robot_base_api" "$source_dir/tools/pairing_qr.py" "$new/python/"
  cp -r "$source_dir/robot/deploy" "$new/deploy"
  # OpenCV、NumPy、Picamera2 は、OS のパッケージを使う
  python3 -m venv --system-site-packages "$new/venv"
  "$new/venv/bin/pip" install --quiet --no-cache-dir --disable-pip-version-check --require-hashes \
    -r "$source_dir/requirements.lock"
  # サービスは、ここに書けない。起動を速くするため、先に変換しておく
  python3 -m compileall -q -s "$new" -p "$release" "$new/python"
  # 利用者の権限（umask）で、サービスから読めなくならないようにする
  chmod -R u=rwX,go=rX "$new"
  # 最後に名前を変える。途中で電源が切れても、作りかけの版を使わない
  sync
  mv "$new" "$release"
}

point() {
  ln -sfn "$2" "$root/$1.new"
  mv -T "$root/$1.new" "$root/$1"
}

use_release() {
  local release=$1 current
  current=$(readlink "$root/current" 2>/dev/null || true)
  [[ $current == "$release" ]] && return
  will "使う版：${current:-なし} → $release" || return 0
  [[ -z $current ]] || point previous "$current"
  point current "$release"
}

# 版ごとに違いうるので、その版のフォルダから入れる
install_files() {
  local deploy=$1 unit
  for unit in "${services[@]}"; do
    put "$deploy/$unit.service" "/etc/systemd/system/$unit.service" 644
  done
  put "$deploy/robot-base-poweroff.path" /etc/systemd/system/robot-base-poweroff.path 644
  put "$deploy/robot-base-poweroff.service" /etc/systemd/system/robot-base-poweroff.service 644
  put "$deploy/robot-base.system.conf" /etc/systemd/system.conf.d/robot-base.conf 644
  put "$deploy/robot-base.tmpfiles.conf" /etc/tmpfiles.d/robot-base.conf 644
  put "$deploy/robot-base.modules.conf" /etc/modules-load.d/robot-base.conf 644
  put "$deploy/robot-base.avahi.service" /etc/avahi/services/robot-base.service 644
}

create_settings() {
  if [[ ! -e $etc/robot.toml ]]; then
    put "$source_dir/robot/deploy/robot.toml" "$etc/robot.toml" 644
  fi
  if [[ ! -e $etc/pairing.secret ]] && will "$etc/pairing.secret（乱数で作る。値は表示しない）"; then
    (
      umask 077
      head -c 32 /dev/urandom | base64 | tr '+/' '-_' | tr -d '=\n' >"$etc/pairing.secret.new"
      mv "$etc/pairing.secret.new" "$etc/pairing.secret"
    )
  fi
  [[ -e $etc/camera.json ]] || echo "注意：$etc/camera.json がない。カメラを校正するまで、巡回は始められない"
}

# 自分の区画だけを書き換える。ほかの行は残す
edit_boot_config() {
  local deploy=$1 wanted
  [[ -f $boot_config ]] || fail "$boot_config がない。Raspberry Pi OS で実行する"
  if grep -qxF "$begin" "$boot_config" && ! grep -qxF "$end" "$boot_config"; then
    fail "$boot_config の区画の終わりの行がない。手で直してから、もう一度実行する"
  fi
  wanted=$(mktemp)
  awk -v begin="$begin" -v end="$end" '
    $0 == begin { inside = 1 }
    !inside { print }
    $0 == end { inside = 0 }' "$boot_config" >"$wanted"
  { echo "$begin"; cat "$deploy/config.txt"; echo "$end"; } >>"$wanted"
  if ! cmp -s "$wanted" "$boot_config"; then
    diff -u "$boot_config" "$wanted" || true
    if will "$boot_config（控えを取ってから）"; then
      cp "$boot_config" "$boot_config.robot-base-$(date -u +%Y%m%dT%H%M%SZ)"
      cp "$wanted" "$boot_config"
      sync
      need_reboot=true
    fi
  fi
  rm -f "$wanted"
}

reload() {
  $changed && ! $dry_run || return 0
  [[ -d /run/systemd/system ]] || return 0
  systemd-tmpfiles --create /etc/tmpfiles.d/robot-base.conf
  systemctl daemon-reload
  # 動いているものだけを入れ替える。初めて入れたときは、確かめる前に動かさない
  systemctl try-restart "${services[@]}"
}

install_all() {
  local release
  release=$root/releases/$(release_name)
  install_packages
  create_user
  build_release "$release"
  use_release "$release"
  create_settings
  install_files "$source_dir/robot/deploy"
  edit_boot_config "$source_dir/robot/deploy"
  reload
}

# DB の版が新しいと、前のプログラムは起動を断る。先に調べて、半分だけ動く状態にしない
check_database() {
  local file=$1 migrations=$2
  [[ -f $file ]] || return 0
  python3 - "$file" "$migrations" <<'PYTHON' || fail "$file は新しい版の形になっている。戻し方は docs/hardware-bringup.md の「前の版へ戻す」を見る"
import pathlib, sqlite3, sys
newest = max(int(path.name.split("_")[0]) for path in pathlib.Path(sys.argv[2]).glob("*.sql"))
with sqlite3.connect(f"file:{sys.argv[1]}?mode=ro", uri=True) as database:
    sys.exit(database.execute("PRAGMA user_version").fetchone()[0] > newest)
PYTHON
}

rollback() {
  local release
  release=$(readlink "$root/previous" 2>/dev/null) || fail "1つ前の版がない"
  [[ -d $release ]] || fail "$release がない"
  check_database /var/lib/robot-base/robot.db "$release/python/robot_base_behavior/migrations"
  check_database /var/lib/robot-base/clients.db "$release/python/robot_base_api/migrations"
  use_release "$release"
  install_files "$release/deploy"
  edit_boot_config "$release/deploy"
  reload
}

check_machine
case $action in
  install) install_all ;;
  rollback) rollback ;;
  qr)
    [[ $(id -u) == 0 ]] || fail "sudo で実行する"
    PYTHONPATH=$root/current/python PYTHONDONTWRITEBYTECODE=1 \
      exec "$root/current/venv/bin/python" "$root/current/python/pairing_qr.py" \
      --secret-file "$etc/pairing.secret" --config "$etc/robot.toml"
    ;;
esac

if $dry_run; then
  $changed && echo "--dry-run なので、何も変えていない" || echo "変えるものはない"
elif $changed; then
  echo "終わり。入れた版：$(basename "$(readlink "$root/current")")"
  $need_reboot && echo "config.txt を変えたので、再起動する：sudo reboot"
  if ! systemctl is-enabled --quiet robot-base-motiond 2>/dev/null; then
    echo "まだ自動では起動しない。docs/hardware-bringup.md の段階どおりに確かめてから、次を実行する："
    echo "  sudo systemctl enable --now ${services[*]}"
  fi
else
  echo "変えるものはない"
fi
