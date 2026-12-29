#include <poll.h>
#include <pthread.h>
#include <sched.h>

#include <atomic>
#include <chrono>
#include <csignal>
#include <cstdlib>
#include <exception>
#include <string>
#include <thread>
#include <vector>

#include "robot_base/core/constants.hpp"
#include "robot_base/core/control_loop.hpp"
#include "robot_base/hal/sim_hal.hpp"
#include "robot_base/ipc/log.hpp"
#include "robot_base/ipc/motion_server.hpp"
#include "robot_base/ipc/safety_server.hpp"
#include "robot_base/ipc/shared_state.hpp"

namespace {

using robot_base::core::Clock;
using robot_base::ipc::log_event;
namespace limits = robot_base::core::constants;

constexpr std::chrono::milliseconds kPeriod{limits::control_loop::kPeriodMs};
constexpr std::chrono::milliseconds kLoopStuckAfter =
    kPeriod * limits::control_loop::kMaxConsecutiveOverruns;
// 緊急停止の反映を、この間隔で確かめて応答する
constexpr int kPollTimeoutMs = 5;

std::atomic<bool> stopping{false};
static_assert(std::atomic<bool>::is_always_lock_free);

extern "C" void on_signal(int /*number*/) { stopping = true; }

std::string env(const char* name, const char* fallback) {
  const char* value = std::getenv(name);  // NOLINT(concurrency-mt-unsafe) 起動時だけ読む
  return value != nullptr ? value : fallback;
}

bool set_realtime(std::thread& thread, int priority) {
  sched_param param{};
  param.sched_priority = priority;
  return ::pthread_setschedparam(thread.native_handle(), SCHED_FIFO, &param) == 0;
}

void run_control(robot_base::hal::Hal& hal, robot_base::ipc::SharedState& shared) {
  robot_base::core::ControlLoop loop(hal);
  auto next = Clock::now();
  while (!stopping) {
    shared.publish_loop(loop.tick(shared.estops_requested()));
    next += kPeriod;
    const auto now = Clock::now();
    if (now > next) {
      ++shared.overruns;
      // 遅れを取り戻そうとして、続けて何周も回さない
      next = now;
    }
    std::this_thread::sleep_until(next);
  }
  static_cast<void>(hal.write_motors(robot_base::hal::MotorOutput{}));
}

void run_slow_bus(robot_base::hal::SlowBus& bus, robot_base::ipc::SharedState& shared) {
  while (!stopping) {
    shared.publish_readings(bus.read(Clock::now()));
    std::this_thread::sleep_for(kPeriod);
  }
}

void run_servers(const std::string& runtime_dir, robot_base::ipc::SharedState& shared) {
  robot_base::ipc::MotionServer motion(runtime_dir + "/motion.sock", shared);
  robot_base::ipc::SafetyServer safety(runtime_dir + "/safety.sock", shared);
  log_event("INFO", "motiond.ready");

  std::vector<pollfd> fds;
  std::uint64_t last_cycles = 0;
  std::uint64_t last_overruns = 0;
  auto progressed_at = Clock::now();
  bool stuck = false;
  while (!stopping) {
    fds.clear();
    motion.add_poll_fds(fds);
    safety.add_poll_fds(fds);
    ::poll(fds.data(), static_cast<nfds_t>(fds.size()), kPollTimeoutMs);
    motion.step();
    safety.step();

    const auto now = Clock::now();
    const std::uint64_t cycles = shared.loop().cycles;
    if (cycles != last_cycles) {
      last_cycles = cycles;
      progressed_at = now;
    }
    // 制御ループが固まったら送るのをやめ、相手に「応答なし」と判断させる
    const bool stuck_now = now - progressed_at > kLoopStuckAfter;
    if (stuck_now != stuck) {
      stuck = stuck_now;
      log_event(stuck ? "ERROR" : "WARNING", stuck ? "control.stuck" : "control.recovered");
    }
    if (!stuck && cycles > 0) {
      motion.publish(now);
      safety.publish(now);
    }
    const std::uint64_t overruns = shared.overruns;
    if (overruns != last_overruns) {
      last_overruns = overruns;
      log_event("WARNING", "control.overrun", {{"total", std::to_string(overruns)}});
    }
  }
}

int run() {
  if (env("ROBOT_BASE_HAL", "") != "sim") {
    log_event("CRITICAL", "motiond.no_hal", {{"detail", "only ROBOT_BASE_HAL=sim is available"}});
    return EXIT_FAILURE;
  }
  const std::string runtime_dir = env("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base");
  robot_base::hal::SimHal hal(env("ROBOT_BASE_SIM_SOCKET", "/run/robot-base-sim/world.sock"));
  robot_base::ipc::SharedState shared;

  std::thread control([&] { run_control(hal, shared); });
  std::thread slow_bus([&] { run_slow_bus(hal, shared); });
  if (!set_realtime(control, 50) || !set_realtime(slow_bus, 40)) {
    log_event("WARNING", "motiond.no_realtime");
  }
  int status = EXIT_SUCCESS;
  try {
    run_servers(runtime_dir, shared);
  } catch (const std::exception& error) {
    log_event("CRITICAL", "motiond.failed", {{"detail", error.what()}});
    status = EXIT_FAILURE;
  }
  stopping = true;
  control.join();
  slow_bus.join();
  log_event("INFO", "motiond.stopped");
  return status;
}

}  // namespace

int main() {
  static_cast<void>(std::signal(SIGTERM, on_signal));
  static_cast<void>(std::signal(SIGINT, on_signal));
  static_cast<void>(std::signal(SIGPIPE, SIG_IGN));
  try {
    return run();
  } catch (const std::exception& error) {
    log_event("CRITICAL", "motiond.failed", {{"detail", error.what()}});
    return EXIT_FAILURE;
  }
}
