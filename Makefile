SHELL := /bin/bash
.SHELLFLAGS := -eu -o pipefail -c

PY := .venv/bin/python
PACKAGES := robot/common:robot/behavior:robot/api:simulator
MOTIOND := robot/motiond
MOTIOND_BUILD := $(MOTIOND)/build-dev
GCOV := $(if $(filter Darwin,$(shell uname)),xcrun llvm-cov gcov,gcov)
GCOVR := .venv/bin/gcovr --root . --object-directory $(MOTIOND)/build-cov --txt-metric branch \
	--exclude-throw-branches --gcov-executable "$(GCOV)" $(MOTIOND)/build-cov
PLAYBACK_TESTS := robot/behavior/tests/test_playback.py
PATROL_TESTS := robot/behavior/tests/test_patrol.py robot/behavior/tests/test_patrol_job.py
# 35章「品質ゲート」。どれも網羅率は85%以上
COVERED := action patrol vision video
BEHAVIOR_COV := $(foreach name,$(COVERED),--cov=robot_base_behavior.$(name)) --cov-report=
COMPOSE := docker compose -f simulator/compose.yaml
GRADLE := cd app && ./gradlew --console=plain
CXX_SOURCES = $(shell find $(MOTIOND)/include $(MOTIOND)/src $(MOTIOND)/tests -name '*.?pp')

# 秘密の値のファイルを、コンテナの中でも本人だけが読めるようにする
export ROBOT_BASE_UID := $(shell id -u)
export ROBOT_BASE_GID := $(shell id -g)
export ANDROID_HOME ?= $(HOME)/Library/Android/sdk
ifeq ($(shell uname),Darwin)
# Intel 版の JDK では、Kotlin/Native が iOS のビルドを警告だけで飛ばす
export JAVA_HOME ?= $(shell /usr/libexec/java_home -v 17+ -a arm64 2>/dev/null)
endif
IOS_FRAMEWORK := app/iosShared/build/bin/iosSimulatorArm64/debugFramework/RobotBaseShared.framework

.PHONY: setup gen gen-check test test-python test-cpp test-rpi test-setup cov-cpp test-kotlin lint lint-python lint-cpp \
	lint-kotlin deps-check check sim-build sim-up sim-down sim-smoke sim-faults sim-actions sim-patrol sim-video sim-qr vision-accuracy app-e2e android-app ios-framework ios-app ios-test ios-e2e \
	secrets-check vuln-check licenses FORCE

setup: .venv/.stamp

.venv/.stamp: requirements-dev.lock
	python3.13 -m venv .venv
	$(PY) -m pip install --quiet --disable-pip-version-check --require-hashes -r requirements-dev.lock
	touch $@

gen: setup
	$(PY) tools/gen.py

gen-check: setup
	$(PY) tools/gen.py --check

test: test-python test-cpp test-kotlin

# 互いに関係のない組を並べて動かす。どれかが失敗したら全体も失敗にする
test-python: setup
	@pids=(); \
	COVERAGE_FILE=.coverage.units $(PY) -m pytest -q $(BEHAVIOR_COV) robot/common robot/behavior simulator $(addprefix --ignore=,$(PLAYBACK_TESTS) $(PATROL_TESTS)) & pids+=($$!); \
	COVERAGE_FILE=.coverage.playback $(PY) -m pytest -q $(BEHAVIOR_COV) $(PLAYBACK_TESTS) & pids+=($$!); \
	$(PY) -m pytest -q robot/api/tests/test_api.py & pids+=($$!); \
	$(PY) -m pytest -q robot/api --ignore robot/api/tests/test_api.py & pids+=($$!); \
	{ $(PY) -m pytest -q tests && COVERAGE_FILE=.coverage.patrol $(PY) -m pytest -q $(BEHAVIOR_COV) $(PATROL_TESTS); } & pids+=($$!); \
	status=0; for pid in "$${pids[@]}"; do wait $$pid || status=1; done; exit $$status
	@$(PY) -m coverage combine --quiet .coverage.units .coverage.playback .coverage.patrol
	for name in $(COVERED); do $(PY) -m coverage report --include="*/robot_base_behavior/$$name/*,*/robot_base_behavior/$$name.py" --fail-under=85 || exit 1; done

$(MOTIOND_BUILD)/build.ninja: $(MOTIOND)/CMakeLists.txt
	cmake -S $(MOTIOND) -B $(MOTIOND_BUILD) -G Ninja -DCMAKE_BUILD_TYPE=Debug -DROBOT_BASE_SANITIZE=ON

test-cpp: $(MOTIOND_BUILD)/build.ninja
	cmake --build $(MOTIOND_BUILD)
	ctest --test-dir $(MOTIOND_BUILD) --output-on-failure -j4

# 実機用の下位層（libgpiod、/dev/i2c-1）のビルドと単体試験。Docker を使う
test-rpi:
	docker run --rm --platform linux/arm64 $(if $(ROBOT_BASE_GPIO_SIM),--privileged -e ROBOT_BASE_GPIO_SIM) -v "$(CURDIR)":/src:ro -v robot-base-rpi-build:/tmp/build-rpi -w /src debian:13-slim tools/test_rpi.sh

# 本体への設置を、systemd を動かしたコンテナで確かめる
test-setup:
	tools/test_setup.sh

# core の分岐の網羅率。安全判定は、すべての分岐を通す
cov-cpp: setup
	cmake -S $(MOTIOND) -B $(MOTIOND)/build-cov -G Ninja -DCMAKE_BUILD_TYPE=Debug -DROBOT_BASE_COVERAGE=ON
	cmake --build $(MOTIOND)/build-cov
	find $(MOTIOND)/build-cov -name '*.gcda' -delete
	ctest --test-dir $(MOTIOND)/build-cov --output-on-failure -j4 >/dev/null
	$(GCOVR) --filter '$(MOTIOND)/(src|include/robot_base)/core/' --fail-under-branch 90
	$(GCOVR) --filter '$(MOTIOND)/src/core/safety_supervisor.cpp' --fail-under-branch 100

test-kotlin:
	$(GRADLE) :domain:testAndroidHostTest :data:testAndroidHostTest :domain:jvmTest :data:jvmTest \
		:presentation:jvmTest :domain:koverVerify

lint: lint-python lint-cpp lint-kotlin deps-check

lint-python: setup
	.venv/bin/ruff format --check .
	.venv/bin/ruff check .
	.venv/bin/mypy robot/common robot/behavior robot/api simulator tests tools conftest.py

lint-cpp: setup $(MOTIOND_BUILD)/build.ninja
	.venv/bin/clang-format --dry-run --Werror $(CXX_SOURCES)
	tools/clang_tidy.sh $(MOTIOND_BUILD)

lint-kotlin:
	$(GRADLE) ktlintCheck

# 依存の向き、4つの版、文書のリンク、配線表の番号
deps-check: setup
	$(PY) tools/check_deps.py
	$(PY) tools/check_versions.py
	$(PY) tools/check_links.py
	$(PY) tools/check_wiring.py

# これまでの全部のコミットに、秘密の値がないかを調べる。中身を外へ送れないように、通信を切って動かす
GITLEAKS := ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:c00b6bd0aeb3071cbcb79009cb16a60dd9e0a7c60e2be9ab65d25e6bc8abbb7f
secrets-check:
	docker run --rm --network none -v "$(CURDIR):/repo" -w /repo $(GITLEAKS) git --redact --verbose /repo

# 依存部品の既知の脆弱性。外へ送るのは、部品の名前と版だけ（OQ-37）。
# Debian のパッケージは、キャッシュを使わずに入れ直してから調べる
DEPENDENCIES := app/build/dependencies.txt
$(DEPENDENCIES): FORCE
	$(GRADLE) listDependencies

vuln-check: setup $(DEPENDENCIES)
	mkdir -p simulator/build
	for target in robot sim; do \
		docker build --quiet --pull --no-cache-filter base --file simulator/Dockerfile --target $$target --tag robot-base-check-$$target . ; \
		docker run --rm --network none --entrypoint dpkg-query robot-base-check-$$target \
			-W -f='$${source:Package} $${source:Version}\n' | sort -u > simulator/build/packages-$$target.txt; \
	done
	$(PY) tools/check_vulnerabilities.py --kotlin $(DEPENDENCIES) \
		--image simulator/build/packages-robot.txt --image simulator/build/packages-sim.txt

# 使っている部品のライセンスの一覧を作り直す
licenses: setup $(DEPENDENCIES)
	$(PY) tools/list_licenses.py $(DEPENDENCIES)

check: gen-check lint test

simulator/.env:
	umask 077; echo "ROBOT_BASE_DEV_TOKEN=$$(openssl rand -hex 32)" > $@

simulator/.pairing.secret:
	umask 077; openssl rand -hex 32 > $@

sim-build: simulator/.env simulator/.pairing.secret
	$(COMPOSE) build

sim-up: simulator/.env simulator/.pairing.secret
	$(COMPOSE) up --build --detach

sim-down: simulator/.env
	$(COMPOSE) down --volumes

sim-smoke: setup sim-build
	PYTHONPATH=$(PACKAGES) $(PY) simulator/smoke.py

sim-faults: setup sim-build
	PYTHONPATH=$(PACKAGES) $(PY) simulator/fault_tests.py $(FAULTS)

# アクションの結合試験。ACTIONS="P3a-05" のように選べる。ROUNDS=20 で、選んだ試験を繰り返す
sim-actions: setup sim-build
	PYTHONPATH=$(PACKAGES) ROUNDS=$(or $(ROUNDS),1) $(PY) simulator/action_tests.py $(ACTIONS)

# 巡回の結合試験。PATROL="E-05 E-06" のように選べる
sim-patrol: setup sim-build
	PYTHONPATH=$(PACKAGES) $(PY) simulator/patrol_tests.py $(PATROL)

# 映像の結合試験。VIDEO="E-10 P4c-04" のように選べる
sim-video: setup sim-build
	PYTHONPATH=$(PACKAGES) $(PY) simulator/video_tests.py $(VIDEO)

# 仮想のカメラでの、マーカーの方位と距離の誤差
vision-accuracy: setup
	PYTHONPATH=$(PACKAGES) $(PY) simulator/vision_accuracy.py

# アプリの通信の部品で、シミュレーターのロボットを操縦する。端末もエミュレーターも使わない
app-e2e: sim-build
	$(COMPOSE) down --volumes
	$(COMPOSE) up --detach
	status=0; (export ROBOT_BASE_PAIRING_SECRET_FILE=$(CURDIR)/simulator/.pairing.secret; \
		$(GRADLE) :data:jvmTest -Pe2e) || status=$$?; \
		if [ $$status -ne 0 ]; then mkdir -p $(CURDIR)/simulator/build; $(COMPOSE) logs --no-color > $(CURDIR)/simulator/build/app-e2e.log; fi; \
		$(COMPOSE) down --volumes; exit $$status

# スマホで読み取る QR コードを端末に出す。HOST は、スマホから見た開発機の名前か IP アドレス
sim-qr: setup simulator/.pairing.secret
	@PYTHONPATH=$(PACKAGES) $(PY) tools/pairing_qr.py --secret-file simulator/.pairing.secret $(if $(HOST),--host $(HOST))

ANDROID_APPS := app/androidApp/build/outputs/apk

# デバッグ版と、署名なしの公開用を作り、公開用に開発用の機能がないことを調べる
android-app: setup
	$(GRADLE) :androidApp:assembleDebug :androidApp:assembleRelease
	$(PY) tools/check_android_app.py $(ANDROID_APPS)/debug/androidApp-debug.apk \
		$(ANDROID_APPS)/release/androidApp-release-unsigned.apk

ios-framework:
	$(GRADLE) :data:compileKotlinIosSimulatorArm64 :iosShared:linkDebugFrameworkIosSimulatorArm64
	test -d $(IOS_FRAMEWORK)

# シミュレーターでは、端末内の署名（-）を使う。理由は docs/decisions/0002-ios-signing.md
IOS_BUILD := xcodebuild -project app/iosApp/iosApp.xcodeproj CODE_SIGN_IDENTITY=-
IOS_APPS := app/iosApp/build

ios-app: setup
	$(IOS_BUILD) -target iosApp -configuration Debug -sdk iphonesimulator SYMROOT=$(CURDIR)/$(IOS_APPS) build
	$(IOS_BUILD) -target iosApp -configuration Release -sdk iphonesimulator SYMROOT=$(CURDIR)/$(IOS_APPS) build
	$(PY) tools/check_ios_app.py $(IOS_APPS)/Debug-iphonesimulator/RobotBase.app \
		$(IOS_APPS)/Release-iphonesimulator/RobotBase.app

# 共通の試験を、iOS シミュレーターで動かす
ios-test:
	$(GRADLE) :domain:iosSimulatorArm64Test :data:iosSimulatorArm64Test :presentation:iosSimulatorArm64Test

# 画面からの通しの試験。登録の受付は起動から10分で閉じるので、ビルドを終えてから起動する。
# 不合格のときは、部屋と本体の記録を $(IOS_APPS)/ios-e2e*-simulator.log に残す。CASES="testReconnects" のように選べる
ios-e2e: setup sim-build
	mkdir -p $(IOS_APPS)
	device=$$(tools/ios_simulator.sh); umask 077; \
		run="$(IOS_BUILD) -scheme iosApp -destination id=$$device -derivedDataPath $(IOS_APPS)/e2e"; \
		$$run build-for-testing > $(IOS_APPS)/ios-e2e-build.log 2>&1 || { tail -30 $(IOS_APPS)/ios-e2e-build.log; exit 1; }; \
		$(MAKE) sim-up || exit 1; \
		status=0; PYTHONPATH=$(PACKAGES) $(CURDIR)/$(PY) simulator/ios_e2e.py $$run || status=$$?; \
		xcrun simctl shutdown $$device; exit $$status
