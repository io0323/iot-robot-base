cmake_minimum_required(VERSION 3.25)
project(robot_base_motiond VERSION 0.9.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE RelWithDebInfo)
endif()

option(ROBOT_BASE_SANITIZE "AddressSanitizer と UBSan を有効にする" OFF)
option(ROBOT_BASE_COVERAGE "網羅率を測る" OFF)
option(ROBOT_BASE_TESTS "テストを作る" ON)
option(ROBOT_BASE_RPI "実機の GPIO、PWM、I2C を使う。Linux と libgpiod 2 が要る" OFF)

include(FetchContent)
FetchContent_Declare(nlohmann_json
  URL https://github.com/nlohmann/json/releases/download/v3.12.0/json.tar.xz
  URL_HASH SHA256=42f6e95cad6ec532fd372391373363b62a14af6d771056dbfc86160e6dfff7aa
  SYSTEM)
FetchContent_Declare(tomlplusplus
  URL https://github.com/marzer/tomlplusplus/archive/refs/tags/v3.5.2.tar.gz
  URL_HASH SHA256=d1fda591467cdf06f61ccf977cafca726c23a383445cbf3c41c1ba2457d6af17
  SYSTEM)
FetchContent_MakeAvailable(nlohmann_json tomlplusplus)
find_package(Threads REQUIRED)

add_library(robot_base_options INTERFACE)
target_compile_options(robot_base_options INTERFACE
  -Wall -Wextra -Wpedantic -Wshadow -Wconversion -Wsign-conversion -Wnon-virtual-dtor
  -Wold-style-cast -Woverloaded-virtual -Werror)
if(ROBOT_BASE_SANITIZE)
  target_compile_options(robot_base_options INTERFACE
    -fsanitize=address,undefined -fno-sanitize-recover=all -fno-omit-frame-pointer)
  target_link_options(robot_base_options INTERFACE -fsanitize=address,undefined)
endif()

if(ROBOT_BASE_COVERAGE)
  target_compile_options(robot_base_options INTERFACE --coverage -fprofile-update=atomic)
  target_link_options(robot_base_options INTERFACE --coverage)
endif()

# core は、ほかのどのライブラリにもつながない。hal はヘッダーのインターフェースだけを使う
add_library(robot_base_core STATIC 
  src/core/control_loop.cpp src/core/head_mover.cpp src/core/motion.cpp
  src/core/robot_config.cpp src/core/safety_supervisor.cpp src/core/self_test.cpp)
target_include_directories(robot_base_core PUBLIC include)
target_link_libraries(robot_base_core PRIVATE robot_base_options)

# 部品ごとの処理は OS に頼らないので、どこでもビルドして試験する
add_library(robot_base_hal_rpi STATIC
  src/hal/rpi/encoder.cpp src/hal/rpi/icm42688.cpp src/hal/rpi/ina219.cpp src/hal/rpi/part.cpp
  src/hal/rpi/pca9685.cpp src/hal/rpi/rpi_config.cpp src/hal/rpi/rpi_hal.cpp src/hal/rpi/sht31.cpp
  src/hal/rpi/sysfs_pwm.cpp src/hal/rpi/tb6612.cpp src/hal/rpi/vl53l1x.cpp)
target_link_libraries(robot_base_hal_rpi
  PUBLIC robot_base_core Threads::Threads PRIVATE robot_base_options)
if(ROBOT_BASE_RPI)
  find_package(PkgConfig REQUIRED)
  pkg_check_modules(GPIOD REQUIRED IMPORTED_TARGET libgpiod>=2.2)
  target_sources(robot_base_hal_rpi PRIVATE src/hal/rpi/linux_os.cpp)
  target_link_libraries(robot_base_hal_rpi PRIVATE PkgConfig::GPIOD)
  target_compile_definitions(robot_base_hal_rpi PUBLIC ROBOT_BASE_RPI)
endif()

add_library(robot_base_ipc STATIC
  src/ipc/config_file.cpp src/ipc/estop_mark.cpp src/ipc/framing.cpp src/ipc/log.cpp src/ipc/messages.cpp src/ipc/motion_server.cpp
  src/ipc/process_lock.cpp src/ipc/service_notify.cpp
  src/ipc/safety_server.cpp src/ipc/slow_bus_worker.cpp src/ipc/socket_server.cpp)
target_link_libraries(robot_base_ipc
  PUBLIC robot_base_core nlohmann_json::nlohmann_json
  PRIVATE robot_base_hal_rpi tomlplusplus::tomlplusplus robot_base_options)

# モーターに触れる道具は、motiond と同じ下位層を使う
add_library(robot_base_hwcheck STATIC src/hwcheck/hwcheck.cpp src/hwcheck/signals.cpp)
target_link_libraries(robot_base_hwcheck
  PUBLIC robot_base_hal_rpi PRIVATE robot_base_options)
if(ROBOT_BASE_RPI)
  add_executable(robot-base-hwcheck src/hwcheck/main.cpp)
  target_link_libraries(robot-base-hwcheck PRIVATE
    robot_base_hwcheck robot_base_ipc robot_base_hal_rpi robot_base_options)
endif()

add_library(robot_base_hal_sim STATIC src/hal/sim_hal.cpp)
target_link_libraries(robot_base_hal_sim
  PUBLIC robot_base_core Threads::Threads PRIVATE robot_base_ipc robot_base_options)

add_executable(robot-base-motiond src/main.cpp)
target_link_libraries(robot-base-motiond PRIVATE
  robot_base_core robot_base_ipc robot_base_hal_rpi robot_base_hal_sim robot_base_options
  Threads::Threads)

if(ROBOT_BASE_TESTS)
  enable_testing()
  FetchContent_Declare(googletest
    URL https://github.com/google/googletest/releases/download/v1.18.0/googletest-1.18.0.tar.gz
    URL_HASH SHA256=6e3191c1455468b3fc35a417fb565c1c5071aee1b7e7f85e30cf48a98d37d8b5
    SYSTEM)
  set(INSTALL_GTEST OFF)
  FetchContent_MakeAvailable(googletest)
  add_executable(motiond_tests
    tests/config_test.cpp tests/control_loop_test.cpp tests/estop_mark_test.cpp
    tests/framing_test.cpp tests/motion_test.cpp tests/rpi/encoder_test.cpp
    tests/rpi/parts_test.cpp tests/rpi/rpi_hal_test.cpp tests/rpi/sysfs_pwm_test.cpp
    tests/rpi/tb6612_test.cpp tests/safety_test.cpp tests/self_test_test.cpp
    tests/server_test.cpp tests/sim_hal_test.cpp tests/slow_bus_worker_test.cpp tests/vectors_test.cpp
    tests/wheel_guard_test.cpp
    tests/brake_guard_test.cpp tests/service_test.cpp tests/rpi/hwcheck_test.cpp)
  target_link_libraries(motiond_tests PRIVATE
    robot_base_core robot_base_ipc robot_base_hal_rpi robot_base_hal_sim robot_base_hwcheck
    robot_base_options
    GTest::gtest_main)
  target_compile_definitions(motiond_tests PRIVATE
    ROBOT_BASE_VECTORS_DIR="${CMAKE_CURRENT_SOURCE_DIR}/../../protocol/vectors"
    ROBOT_BASE_CONFIG_FILE="${CMAKE_CURRENT_SOURCE_DIR}/../deploy/robot.toml")
  if(ROBOT_BASE_RPI)
    target_sources(motiond_tests PRIVATE tests/rpi/linux_os_test.cpp)
  endif()
  include(GoogleTest)
  gtest_discover_tests(motiond_tests)
endif()
