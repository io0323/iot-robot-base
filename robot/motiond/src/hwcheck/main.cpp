#include <unistd.h>

#include <array>
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <ctime>
#include <exception>
#include <iostream>
#include <optional>
#include <string>
#include <thread>
#include <vector>

#include "robot_base/core/constants.hpp"
#include "robot_base/hal/rpi/linux_os.hpp"
#include "robot_base/hwcheck/hwcheck.hpp"
#include "robot_base/hwcheck/signals.hpp"
#include "robot_base/ipc/config_file.hpp"
#include "robot_base/ipc/process_lock.hpp"

namespace {

constexpr std::chrono::milliseconds kPeriod{robot_base::core::constants::control_loop::kPeriodMs};

std::string env(const char* name, const char* fallback) {
  const char* value = std::getenv(name);  // NOLINT(concurrency-mt-unsafe) 起動時だけ読む
  return value != nullptr ? value : fallback;
}

std::string today() {
  const std::time_t seconds = std::time(nullptr);
  std::tm utc{};
  gmtime_r(&seconds, &utc);
  std::array<char, 32> date{};
  static_cast<void>(std::strftime(date.data(), date.size(), "%Y-%m-%d %H:%M", &utc));
  return date.data();
}

std::optional<std::string> ask(const std::string& question) {
  // パイプで答えを流し込んで、人のいない所で動かせないようにする
  if (::isatty(STDIN_FILENO) == 0) {
    std::cout << "端末から入力してください。\n";
    return std::nullopt;
  }
  std::cout << question << std::flush;
  std::string answer;
  return std::getline(std::cin, answer) ? std::optional(answer) : std::nullopt;
}

int check(const std::vector<std::string>& arguments) {
  namespace hwcheck = robot_base::hwcheck;
  std::string error;
  const auto options = hwcheck::parse(arguments, error);
  if (!options) {
    std::cerr << error << "\n";
    return hwcheck::kRefused;
  }
  const robot_base::ipc::ProcessLock lock(env("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base") +
                                          "/motiond.lock");
  if (!lock.held()) {
    std::cerr << "始めない：motiond が動いているか、錠を作れません。"
                 "sudo systemctl stop robot-base-motiond の後に、sudo で実行してください。\n";
    return hwcheck::kRefused;
  }
  auto next = std::chrono::steady_clock::now();
  const hwcheck::Environment environment{ask,
                                         [&next] {
                                           // 遅れを取り戻そうとして、続けて回さない
                                           next = std::max(next + kPeriod,
                                                           std::chrono::steady_clock::now());
                                           std::this_thread::sleep_until(next);
                                         },
                                         std::cout, today(), hwcheck::install_signals()};
  if (!hwcheck::confirmed(*options, environment)) {
    return hwcheck::kRefused;
  }
  const std::string path = env("ROBOT_BASE_CONFIG", "/etc/robot-base/robot.toml");
  const auto robot = robot_base::ipc::load_config(path);
  const auto mounting = robot_base::ipc::load_rpi_config(path, robot.config);
  const char* wrong = robot.error != nullptr ? robot.error : mounting.error;
  if (wrong != nullptr) {
    std::cerr << path << " に誤りがあります：" << wrong << "\n";
    return hwcheck::kRefused;
  }
  const auto os = robot_base::hal::rpi::make_linux_os();
  next = std::chrono::steady_clock::now();
  return hwcheck::run(*options, *os, mounting.config, environment);
}

}  // namespace

int main(int argc, char** argv) {
  try {
    return check({argv + 1, argv + argc});
  } catch (const std::exception& error) {
    std::cerr << "止めました：" << error.what() << "\n";
    return robot_base::hwcheck::kFailed;
  }
}
