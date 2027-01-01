#!/usr/bin/env bash
# 本体と同じ Debian 13 の arm64 で、systemd を動かしたコンテナに setup.sh で入れ、確かめる。
set -euo pipefail

name=robot-base-setup-test-$$
docker build --quiet --platform linux/arm64 -t robot-base-setup-test - >/dev/null <<'DOCKERFILE'
FROM debian:13-slim
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends systemd systemd-sysv dbus
CMD ["/sbin/init"]
DOCKERFILE
trap 'docker rm --force --volumes "$name" >/dev/null' EXIT
# systemd を動かすには、cgroup への書き込みが要る
docker run --detach --name "$name" --platform linux/arm64 --privileged --cgroupns=private \
  --tmpfs /run --tmpfs /run/lock -v "$PWD:/src:ro" robot-base-setup-test >/dev/null
docker exec "$name" bash /src/tools/setup_checks.sh
