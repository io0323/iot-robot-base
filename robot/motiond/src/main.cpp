#include <poll.h>
#include <pthread.h>
#include <sched.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <csignal>
#include <cstdlib>
#include <exception>
#include <memory>
#include <string>
#include <thread>
#include <vector>

#include "robot_base/core/constants.hpp"
#include "robot_base/core/control_loop.hpp"
#include "robot_base/hal/sim_hal.hpp"
#ifdef ROBOT_BASE_RPI
#include "robot_base/hal/rpi/linux_os.hpp"
#include "robot_base/hal/rpi/rpi_hal.hpp"
#endif
#include "robot_base/ipc/config_file.hpp"
#include "robot_base/ipc/estop_mark.hpp"
#include "robot_base/ipc/log.hpp"
#include "robot_base/ipc/motion_server.hpp"
#include "robot_base/ipc/process_lock.hpp"
#include "robot_base/ipc/safety_server.hpp"
#include "robot_base/ipc/service_notify.hpp"
#include "robot_base/ipc/shared_state.hpp"
#include "robot_base/ipc/slow_bus_worker.hpp"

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
// systemd の監視（1秒）に、十分間に合う間隔
constexpr std::chrono::milliseconds kNotifyInterval{200};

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
  robot_base::ipc::SlowBusWorker worker(bus, shared);
  auto next = start;
  while (!stopping) {
    std::this_thread::sleep_until(next);
    worker.step(std::chrono::duration<double>(kPeriod).count());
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
    const std::uint32_t parts = shared_.readings.get().failed_parts;
    for (std::size_t i = 0; i < robot_base::hal::kSlowPartNames.size(); ++i) {
      const std::uint32_t bit = 1u << i;
      if (((parts ^ failed_parts_) & bit) != 0) {
        const bool failed = (parts & bit) != 0;
        log_event(failed ? "ERROR" : "WARNING", failed ? "hal.part_failed" : "hal.part_recovered",
                  {{"part", robot_base::hal::kSlowPartNames[i]}});
      }
    }
    failed_parts_ = parts;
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
    if (loop.brake_failed && !brake_failed_) {
      brake_failed_ = true;
      // 理由はすでに SENSOR_FAULT で変わらないことが多いので、分けて書く
      log_event("CRITICAL", "brake.failed",
                {{"part", "brake"}, {"detail", "heartbeat stopped until restart"}});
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
  std::uint32_t reasons_{0}, failed_parts_{0};
  const char* failure_{nullptr};
  bool stuck_{false}, servo_failed_{false}, passed_{false}, brake_failed_{false};
};

void run_servers(const std::string& runtime_dir, SharedState& shared,
                 const robot_base::core::RobotConfig& config,
                 const robot_base::ipc::EstopMark& mark) {
  robot_base::ipc::MotionServer motion(runtime_dir + "/motion.sock", shared, config);
  robot_base::ipc::SafetyServer safety(runtime_dir + "/safety.sock", shared, mark);
  log_event("INFO", "motiond.ready");

  Monitor monitor(shared);
  Clock::time_point next_notify{};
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
      // 心拍を止めた故障でも続ける。systemd に再起動されると、人の確認なしに心拍が戻る
      if (now >= next_notify) {
        robot_base::ipc::notify_service("READY=1\nWATCHDOG=1");
        next_notify = now + kNotifyInterval;
      }
    }
  }
  monitor.report();
}

// 選んだ下位層。hal と bus は、同じものを指す
struct Hardware {
#ifdef ROBOT_BASE_RPI
  std::unique_ptr<robot_base::hal::rpi::Os> os;
#endif
  std::shared_ptr<robot_base::hal::Hal> hal;
  std::shared_ptr<robot_base::hal::SlowBus> bus;
  std::thread* encoder_thread{nullptr};
  const char* config_error{nullptr};
};

// 名前が違えば空のまま返す。sim に切り替えると、実機で動いていないことに気づけない
Hardware open_hardware(const std::string& name, [[maybe_unused]] const std::string& config_path,
                       [[maybe_unused]] const robot_base::core::RobotConfig& config) {
  Hardware hardware;
  if (name == "sim") {
    auto hal = std::make_shared<robot_base::hal::SimHal>(
        env("ROBOT_BASE_SIM_SOCKET", "/run/robot-base-sim/world.sock"));
    hardware.hal = hal;
    hardware.bus = hal;
  }
#ifdef ROBOT_BASE_RPI
  if (name == "rpi") {
    const auto file = robot_base::ipc::load_rpi_config(config_path, config);
    hardware.config_error = file.error;
    hardware.os = robot_base::hal::rpi::make_linux_os();
    auto hal = std::make_shared<robot_base::hal::rpi::RpiHal>(*hardware.os, file.config);
    if (hal->open_failure() != nullptr) {
      log_event("CRITICAL", "hal.open_failed", {{"part", hal->open_failure()}});
    }
    hardware.encoder_thread = hal->encoder_thread();
    hardware.hal = hal;
    hardware.bus = hal;
  }
#endif
  return hardware;
}

int run() {
  const std::string runtime_dir = env("ROBOT_BASE_RUNTIME_DIR", "/run/robot-base");
  const std::string config_path = env("ROBOT_BASE_CONFIG", "/etc/robot-base/robot.toml");
  const auto file = robot_base::ipc::load_config(config_path);
  // 出力に触れる前に取る。部品を確かめる道具と、同時に動かさない
  const robot_base::ipc::ProcessLock lock(runtime_dir + "/motiond.lock");
  if (!lock.held()) {
    log_event("CRITICAL", "motiond.locked",
              {{"detail", "another process is using the motors, or the lock cannot be created"}});
    return EXIT_FAILURE;
  }
  // 前のプロセスが残した出力を、ほかの準備より先に 0 にする
  const Hardware hardware = open_hardware(env("ROBOT_BASE_HAL", ""), config_path, file.config);
  if (!hardware.hal) {
    log_event("CRITICAL", "motiond.no_hal",
              {{"detail", "ROBOT_BASE_HAL must name a hardware layer in this build"}});
    return EXIT_FAILURE;
  }
  const robot_base::ipc::EstopMark mark(runtime_dir + "/estop.json");
  const std::uint32_t restored = mark.load();
  if (restored != 0) {
    log_event("WARNING", "safety.estop_restored");
  }

  robot_base::hal::Hal& hal = *hardware.hal;
  const char* config_error = file.error != nullptr ? file.error : hardware.config_error;
  robot_base::core::ControlLoop loop(hal, file.config, config_error, restored);
  SharedState shared;
  // 計測を制御の直前に終え、使うまでの遅れを短くする
  const auto start = Clock::now() + kPeriod;
  std::thread control([&] { run_control(loop, hal, shared, start); });
  std::thread slow_bus([&] { run_slow_bus(*hardware.bus, shared, start - kSlowBusLead); });
  const bool counting =
      hardware.encoder_thread == nullptr || set_realtime(*hardware.encoder_thread, 45);
  if (!set_realtime(control, 50) || !set_realtime(slow_bus, 40) || !counting) {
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
