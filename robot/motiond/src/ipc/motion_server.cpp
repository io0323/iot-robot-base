#include "robot_base/ipc/motion_server.hpp"

#include <algorithm>
#include <cmath>
#include <utility>

#include "robot_base/core/constants.hpp"
#include "robot_base/ipc/log.hpp"

namespace robot_base::ipc {
namespace {

using std::chrono::milliseconds;
namespace limits = core::constants;

bool matches(Source source, core::Mode mode) {
  switch (source) {
    case Source::Manual:
      return mode == core::Mode::Manual;
    case Source::Patrol:
      return mode == core::Mode::Patrol;
    case Source::Action:
      return mode == core::Mode::Action;
  }
  return false;
}

// 古い計測値を、今の値として伝えない
hal::SlowReadings fresh(hal::SlowReadings readings, core::Clock::time_point now) {
  const auto stale = [now](const hal::SlowReadings::Time& at, std::int64_t after_ms) {
    return !at || now - *at > milliseconds(after_ms);
  };
  if (stale(readings.ranges_at, limits::safety::kRangeStaleMs)) {
    readings.front_left = readings.front_right = readings.rear = hal::Range{};
  }
  if (stale(readings.battery_at, limits::safety::kBatteryStaleMs)) {
    readings.battery_v.reset();
  }
  if (stale(readings.env_at, limits::safety::kEnvStaleMs)) {
    readings.temp_c.reset();
    readings.humid_pct.reset();
  }
  return readings;
}

}  // namespace

MotionServer::MotionServer(std::string path, SharedState& shared, const core::RobotConfig& config)
    : SocketServer(std::move(path)), shared_(shared), config_(config) {}

void MotionServer::publish(core::Clock::time_point now) {
  if (now < next_) {
    return;
  }
  next_ = now + milliseconds(1000 / limits::ipc::kTelemetryHz);
  const core::LoopOutput loop = shared_.loop.get();
  const HeadPosition head = shared_.head.get();
  broadcast(encode(Telemetry{loop.safety, loop.speed_mps, loop.yaw_deg, head.pan_deg, head.tilt_deg,
                             fresh(shared_.readings.get(), now)}));
}

void MotionServer::on_message(ConnectionId /*connection*/, std::string_view body) {
  const auto message = parse_motion(body);
  const auto now = core::Clock::now();
  if (!message) {
    log_event("WARNING", "motion.invalid_message");
  } else if (const auto* beat = std::get_if<Beat>(&*message)) {
    accept_beat(beat->mode, now);
  } else if (const auto* velocity = std::get_if<Velocity>(&*message)) {
    accept_velocity(*velocity, now);
  } else if (const auto* head = std::get_if<Head>(&*message)) {
    if (shared_.command.get().mode >= core::Mode::Manual) {
      shared_.head_target.set(core::HeadTarget{head->pan_deg, head->tilt_deg, head->max_dps});
    }
  }
}

void MotionServer::accept_beat(core::Mode mode, core::Clock::time_point now) {
  shared_.command.update([&](core::BehaviorCommand& command) {
    if (command.mode != mode) {
      // 前のモードの指令で、次のモードを動かさない
      command = core::BehaviorCommand{};
      command.mode = mode;
    }
    command.beat_at = now;
  });
}

void MotionServer::accept_velocity(const Velocity& velocity, core::Clock::time_point now) {
  // 本体の設定の上限を超えた指令は、丸めずに捨てる
  if (velocity.linear_mps > config_.forward_mps || velocity.linear_mps < -config_.backward_mps ||
      std::abs(velocity.angular_rps) > config_.angular_rps) {
    log_event("WARNING", "motion.over_limit");
    return;
  }
  // 遠い先の期限を渡されても、決めた時間より長くは走らない
  const auto expires_at =
      std::min(core::Clock::time_point(std::chrono::nanoseconds(velocity.expires_mono_ns)),
               now + std::chrono::nanoseconds(milliseconds(limits::drive::kTtlMaxMs)));
  shared_.command.update([&](core::BehaviorCommand& command) {
    if (matches(velocity.source, command.mode)) {
      command.expires_at = expires_at;
      command.twist = {velocity.linear_mps, velocity.angular_rps};
    }
  });
}

}  // namespace robot_base::ipc
