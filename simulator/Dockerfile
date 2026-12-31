# 本体の OS（Raspberry Pi OS、Debian 13 系）にそろえる
FROM debian:13-slim AS build
RUN apt-get update \
    && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends ca-certificates cmake g++ ninja-build python3-venv xz-utils \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY requirements.lock ./
# OpenCV と NumPy は、本体の OS と同じ Debian のパッケージを使う
RUN python3 -m venv --system-site-packages /opt/venv && /opt/venv/bin/pip install --no-cache-dir --require-hashes -r requirements.lock
COPY robot/motiond robot/motiond
RUN cmake -S robot/motiond -B build -G Ninja -DROBOT_BASE_TESTS=OFF -DCMAKE_BUILD_TYPE=RelWithDebInfo \
    && cmake --build build --target robot-base-motiond \
    && install -Dm755 build/robot-base-motiond /out/robot-base-motiond

FROM debian:13-slim AS base
RUN apt-get update \
    && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends python3 python3-opencv \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --user-group robot-base \
    # 秘密の値のファイルを本人だけが読めるように、開発機の利用者の番号で動かす。どの番号でも書けるようにする
    && install -d -m 1777 /run/robot-base /run/robot-base-sim /var/lib/robot-base
COPY --from=build /opt/venv /opt/venv
COPY robot/common/robot_base_common /opt/robot-base/robot_base_common
COPY simulator/robot_base_sim /opt/robot-base/robot_base_sim
ENV PATH=/opt/venv/bin:/usr/local/bin:/usr/bin:/bin \
    PYTHONPATH=/opt/robot-base \
    PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1
USER robot-base

FROM base AS robot
COPY --from=build /out/robot-base-motiond /usr/local/bin/robot-base-motiond
COPY robot/behavior/robot_base_behavior /opt/robot-base/robot_base_behavior
COPY robot/api/robot_base_api /opt/robot-base/robot_base_api
COPY robot/deploy/robot.toml /etc/robot-base/robot.toml
COPY simulator/robot_base_sim/camera.json /etc/robot-base/camera.json
CMD ["python", "-m", "robot_base_sim.supervisor"]

FROM base AS sim
CMD ["python", "-m", "robot_base_sim"]
