#include <poll.h>
#include <pthread.h>
#include <sched.h>

#include <algorithm>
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
#include "robot_base/core/head_mover.hpp"
#include "robot_base/hal/sim_hal.hpp"
#include "robot_base/ipc/config_file.hpp"
#include "robot_base/ipc/estop_mark.hpp"
#include "robot_base/ipc/log.hpp"
#include "robot_base/ipc/motion_server.hpp"
#include "robot_base/ipc/safety_server.hpp"
#include "robot_base/ipc/shared_state.hpp"

namespace {

using robot_base::core::Clock;
using robot_base::ipc::log_event;
using robot_base::ipc::LoopTiming;
using robot_base::ipc::SharedState;
namespace limits = robot_base::core::constants;

constexpr std::chrono::milliseconds kPeriod{limits::control_loop::kPeriodMs};
constexpr std::chrono::milliseconds kLoopStuckAfter =
    kPeriod * limits::control_loop::kMaxConsecutiveOverruns;
// 緊急停止の反映を、この間隔で確かめて応答する
constexpr int kPollTimeoutMs = 5;
constexpr std::chrono::milliseconds kStopWait{limits::drive::kStopWaitMs};
constexpr std::chrono::milliseconds kSlowBusLead{5};
constexpr std::chrono::seconds kReportInterval{10};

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

std::int64_t microseconds(Clock::duration duration) {
  return std::chrono::duration_cast<std::chrono::microseconds>(duration).count();
}

// 止まるまで短絡ブレーキをかけ、PWM を 0 にして心拍を止める
void finish(robot_base::core::ControlLoop& loop, robot_base::hal::Hal& hal) {
  const auto deadline = Clock::now() + kStopWait;
  while (!loop.brake_to_stop() && Clock::now() < deadline) {
    std::this_thread::sleep_for(kPeriod);
  }
  static_cast<void>(hal.write_motors({0.0, 0.0, false}));
}

void run_control(robot_base::core::ControlLoop& loop, robot_base::hal::Hal& hal,
                 SharedState& shared, Clock::time_point start) {
  robot_base::core::LoopInputs in;
  LoopTiming timing;
  auto next = start;
  in.overran = false;
  while (!stopping) {
    std::this_thread::sleep_until(next);
    in.now = Clock::now();
    shared.fill(in);
    shared.loop.try_set(loop.tick(in));

    const auto finished = Clock::now();
    timing.max_wake_delay_us = std::max(timing.max_wake_delay_us, microseconds(in.now - next));
    timing.max_work_us = std::max(timing.max_work_us, microseconds(finished - in.now));
    next += kPeriod;
    in.overran = finished > next;
    while (finished > next) {
      // 遅れを取り戻そうとして、続けて何周も回さない
      next += kPeriod;
    }
    ++timing.cycles;
    timing.overruns += in.overran ? 1u : 0u;
    shared.timing.try_set(timing);
  }
  finish(loop, hal);
}

void run_slow_bus(robot_base::hal::SlowBus& bus, SharedState& shared, Clock::time_point start) {
  robot_base::core::HeadMover head;
  auto next = start;
  while (!stopping) {
    std::this_thread::sleep_until(next);
    shared.readings.set(bus.read_slow());
    // 起動した直後は中央へ動かす。その後は、安全状態が OK の間だけ動かす
    const bool allowed = shared.loop.get().safety.state == robot_base::core::Safety::Ok;
    if (!allowed) {
      // 確認の後に、停止する前の目標へ動き出さない
      shared.head_target.set({head.pan_deg(), head.tilt_deg(), 0.0});
    }
    const auto target = shared.head_target.get();
    if (head.step(target.pan_deg, target.tilt_deg, target.max_dps, allowed,
                  std::chrono::duration<double>(kPeriod).count())) {
      const bool written = bus.write_servo(head.pan_deg(), head.tilt_deg());
      if (!written) {
        head.write_again();
      }
      shared.servo_ok = written;
      shared.head.set({head.pan_deg(), head.tilt_deg()});
    }
    next = std::max(next + kPeriod, Clock::now());
  }
}

// 通信スレッドから見た、制御ループの変化をログに書く
class Monitor {
 public:
  explicit Monitor(const SharedState& shared) : shared_(shared), progressed_at_(Clock::now()) {}

  // 制御ループが固まっていれば false
  bool update(Clock::time_point now) {
    const auto loop = shared_.loop.get();
    if (loop.cycles != cycles_) {
      cycles_ = loop.cycles;
      progressed_at_ = now;
    }
    log_change(stuck_, now - progressed_at_ > kLoopStuckAfter, "control.stuck",
               "control.recovered");
    log_change(servo_failed_, !shared_.servo_ok, "servo.write_failed", "servo.recovered");
    if (loop.self_test_failure != failure_) {
      failure_ = loop.self_test_failure;
      if (failure_ != nullptr) {
        log_event("ERROR", "self_test.failed", {{"part", failure_}});
      }
    }
    if (loop.self_test_passed && !passed_) {
      passed_ = true;
      log_event("INFO", "self_test.passed");
    }
    if (loop.safety.reasons != reasons_) {
      reasons_ = loop.safety.reasons;
      const bool fault = (reasons_ & robot_base::core::SensorFault) != 0;
      log_event("WARNING", "safety.changed",
                {{"state", robot_base::ipc::encode(loop.safety)},
                 {"part", fault && loop.faulty_part != nullptr ? loop.faulty_part : ""},
                 {"interval_us", fault ? std::to_string(microseconds(loop.fault_interval)) : ""}});
    }
    if (now >= next_report_) {
      report();
      next_report_ = now + kReportInterval;
    }
    return !stuck_ && cycles_ > 0;
  }

  void report() const {
    const LoopTiming timing = shared_.timing.get();
    log_event("INFO", "control.timing",
              {{"cycles", std::to_string(timing.cycles)},
               {"overruns", std::to_string(timing.overruns)},
               {"max_wake_delay_us", std::to_string(timing.max_wake_delay_us)},
               {"max_work_us", std::to_string(timing.max_work_us)}});
  }

 private:
  static void log_change(bool& current, bool now, const char* bad, const char* good) {
    if (current != now) {
      current = now;
      log_event(now ? "ERROR" : "WARNING", now ? bad : good);
    }
  }

  const SharedState& shared_;
  Clock::time_point progressed_at_, next_report_{Clock::now() + kReportInterval};
  std::uint64_t cycles_{0};
  std::uint32_t reasons_{0};
  const char* failure_{nullptr};
  bool stuck_{false}, servo_failed_{false}, passed_{false};
};

void run_servers(const std::string& runtime_dir, SharedState& shared,
                 const robot_base::core::RobotConfig& config,
                 const robot_base::ipc::EstopMark& mark) {
  robot_base::ipc::MotionServer motion(runtime_dir + "/motion.sock", shared, config);
  robot_base::ipc::SafetyServer safety(runtime_dir + "/safety.sock", shared, mark);
  log_event("INFO", "motiond.ready");

  Monitor monitor(shared);
  std::vector<pollfd> fds;
  while (!stopping) {
    fds.clear();
    motion.add_poll_fds(fds);
    safety.add_poll_fds(fds);
    ::poll(fds.data(), static_cast<nfds_t>(fds.size()), kPollTimeoutMs);
    motion.step();
    safety.step();
    const auto now = Clock::now();
    // 制御ループが固まったら送るのをやめ、相手に「応答なし」と判断させる
    if (monitor.update(now)) {
      safety.publish(now);
      motion.publish(now);
    }
  }
  monitor.report();
}

int run() {
  if (env("ROBOT_BASE_HAL", "") != "sim") {
    log_event("CRITICAL", "motiond.no_hal", {{"detail", "only ROBOT_BASE_HAL=sim is available"}});
    return EXIT_FAILURE;
  }
  const std::string runtime_dir = env("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base");
  const auto file =
      robot_base::ipc::load_config(env("ROBOT_BASE_CONFIG", "/etc/robot-base/robot.toml"));
  const robot_base::ipc::EstopMark mark(runtime_dir + "/estop.json");
  const std::uint32_t restored = mark.load();
  if (restored != 0) {
    log_event("WARNING", "safety.estop_restored");
  }

  robot_base::hal::SimHal hal(env("ROBOT_BASE_SIM_SOCKET", "/run/robot-base-sim/world.sock"));
  robot_base::core::ControlLoop loop(hal, file.config, file.error, restored);
  SharedState shared;
  // 計測を制御の直前に終え、使うまでの遅れを短くする
  const auto start = Clock::now() + kPeriod;
  std::thread control([&] { run_control(loop, hal, shared, start); });
  std::thread slow_bus([&] { run_slow_bus(hal, shared, start - kSlowBusLead); });
  if (!set_realtime(control, 50) || !set_realtime(slow_bus, 40)) {
    log_event("WARNING", "motiond.no_realtime");
  }
  int status = EXIT_SUCCESS;
  try {
    run_servers(runtime_dir, shared, file.config, mark);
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
