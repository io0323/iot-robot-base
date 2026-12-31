#include <algorithm>
#include <cmath>

#include "robot_base/core/constants.hpp"
#include "robot_base/core/motion.hpp"
#include "robot_base/core/safety.hpp"

namespace robot_base::core {
namespace {

namespace limits = constants::safety;
using std::chrono::milliseconds;

constexpr std::uint32_t kFrontCliffs = CliffFrontLeft | CliffFrontRight;
constexpr std::uint32_t kRearCliffs = CliffRearLeft | CliffRearRight;
constexpr int kPowerLowCycles = 2;

// 条件が続いている時間。途切れたら数え直す
bool lasted(std::optional<Clock::time_point>& since, bool condition, Clock::time_point now,
            std::int64_t duration_ms) {
  if (!condition) {
    since.reset();
    return false;
  }
  if (!since) {
    since = now;
  }
  return now - *since >= milliseconds(duration_ms);
}

}  // namespace

SafetySupervisor::SafetySupervisor(std::uint32_t restored)
    : latched_(Restarted | (restored & kEstopReasons)) {}

void SafetySupervisor::request_estop() { latched_ |= AppEstop; }

void SafetySupervisor::report_self_test_failure() { latched_ |= SensorFault; }

SafetyOutput SafetySupervisor::evaluate(const SafetyInputs& in) {
  clearable_ = AppEstop | Cliff;
  if (in.self_test_passed) {
    clearable_ |= Restarted;
  }
  check_comm(in);
  check_cliff(in);
  check_tilt(in);
  check_behavior(in);
  check_api(in);
  check_sensors(in);
  check_drive_power(in);
  check_obstacles(in);
  // 消す条件はない。NaN も低いとみなす
  if (!(in.battery_v >= constants::battery::kCriticalV)) {
    latched_ |= LowBattery;
  }
  SafetyOutput output = stopped();
  if (latched_ == 0) {
    output.state = Safety::Ok;
    output.allow = allow(in);
  }
  return output;
}

SafetyOutput SafetySupervisor::stopped() const {
  return {(latched_ & kEstopReasons) != 0 ? Safety::EStop : Safety::SafeStop, latched_, Allow{}};
}

bool SafetySupervisor::acknowledge(std::uint32_t reasons) {
  const std::uint32_t cleared = reasons & clearable_ & ~kEstopReasons;
  if ((cleared & latched_ & Cliff) != 0) {
    // 今ある段差は確認済み。離れてからもう一度検出したら、また止まる
    acknowledged_cliffs_ = cliffs_;
  }
  latched_ &= ~cleared;
  return (latched_ & reasons) == 0;
}

bool SafetySupervisor::releasable() const { return (latched_ & kEstopReasons & ~clearable_) == 0; }

bool SafetySupervisor::release() {
  if ((latched_ & kEstopReasons) == 0 || !releasable()) {
    return false;
  }
  latched_ &= ~kEstopReasons;
  return true;
}

void SafetySupervisor::check_comm(const SafetyInputs& in) {
  const bool waited =
      lasted(manual_since_, in.manual, in.now, constants::drive::kFirstCommandTimeoutMs);
  const bool expired = in.manual && (in.drive_expires_at ? in.now >= *in.drive_expires_at : waited);
  if (expired) {
    latched_ |= CommLost;
  } else if (in.api_connected) {
    clearable_ |= CommLost;
  }
}

void SafetySupervisor::check_cliff(const SafetyInputs& in) {
  cliffs_ = (in.cliff_fl ? CliffFrontLeft : 0u) | (in.cliff_fr ? CliffFrontRight : 0u) |
            (in.cliff_rl ? CliffRearLeft : 0u) | (in.cliff_rr ? CliffRearRight : 0u);
  acknowledged_cliffs_ &= cliffs_;
  if ((cliffs_ & ~acknowledged_cliffs_) != 0) {
    latched_ |= Cliff;
  }
}

void SafetySupervisor::check_tilt(const SafetyInputs& in) {
  // 比較の向きは、NaN を「傾いている」とみなすように選ぶ
  const bool tilted = !(std::abs(in.tilt_deg) <= limits::kTiltStopDeg);
  if (tilted && !tilted_since_) {
    tilted_since_ = in.tilt_measured_at.value_or(in.now);
  }
  if (lasted(tilted_since_, tilted, in.now, limits::kTiltStopAfterMs)) {
    latched_ |= Tilt;
  }
  const bool level = std::abs(in.tilt_deg) <= limits::kTiltClearDeg;
  if (lasted(level_since_, level, in.now, limits::kClearAfterMs)) {
    clearable_ |= Tilt;
  }
}

void SafetySupervisor::check_behavior(const SafetyInputs& in) {
  const bool beating =
      in.behavior_beat_at &&
      in.now - *in.behavior_beat_at < milliseconds(constants::control_loop::kBehaviorBeatTimeoutMs);
  if (in.moving_mode && !beating) {
    latched_ |= BehaviorLost;
  }
  if (lasted(beating_since_, beating, in.now, limits::kClearAfterMs)) {
    clearable_ |= BehaviorLost;
  }
}

void SafetySupervisor::check_api(const SafetyInputs& in) {
  // 接続が切れたら、心拍の時間を待たない。待つ間に再生が中断されて、止まった理由が残らなくなる
  const bool beating =
      in.api_connected && in.api_beat_at &&
      in.now - *in.api_beat_at < milliseconds(constants::control_loop::kApiBeatTimeoutMs);
  if (in.autonomous && !beating) {
    latched_ |= ApiLost;
  }
  if (lasted(api_beating_since_, beating, in.now, limits::kClearAfterMs)) {
    clearable_ |= ApiLost;
  }
}

void SafetySupervisor::check_sensors(const SafetyInputs& in) {
  const bool healthy = in.sensors_ok && in.wheels_ok && in.timing_ok;
  if (!healthy) {
    latched_ |= SensorFault;
  }
  if (lasted(healthy_since_, healthy, in.now, limits::kClearAfterMs)) {
    clearable_ |= SensorFault;
  }
}

void SafetySupervisor::check_drive_power(const SafetyInputs& in) {
  power_low_count_ = in.drive_power ? 0 : power_low_count_ + 1;
  if (power_low_count_ >= kPowerLowCycles) {
    latched_ |= DrivePowerOff;
    power_low_count_ = kPowerLowCycles;
  }
  if (lasted(powered_since_, in.drive_power, in.now, limits::kDrivePowerRestoreMs)) {
    clearable_ |= DrivePowerOff;
  }
}

void SafetySupervisor::check_obstacles(const SafetyInputs& in) {
  // 止める距離と解く距離を離す。同じにすると、距離のずれで境目をまたぐたびに少しずつ進む
  const auto update = [](bool& blocked, double distance_m, bool too_close) {
    if (too_close) {
      blocked = true;
    } else if (distance_m >= limits::kObstacleResumeM) {
      blocked = false;
    }
  };
  // 分からない距離と NaN は、ふさがっているとみなす
  const auto known = [](const std::optional<double>& distance_m) {
    return distance_m && !std::isnan(*distance_m) ? *distance_m : 0.0;
  };
  const double front_m = std::min(known(in.range_front_left_m), known(in.range_front_right_m));
  const double rear_m = known(in.range_rear_m);
  // 止まったとみなす速さでは、少しずつ進み続けて 25 cm の線を越えうる
  update(front_blocked_, front_m, VelocityShaper::obstacle_limit(front_m) < limits::kStallSpeedMps);
  update(rear_blocked_, rear_m, rear_m <= limits::kObstacleStopM);
}

Allow SafetySupervisor::allow(const SafetyInputs& in) const {
  const bool front_cliff = (cliffs_ & kFrontCliffs) != 0;
  const bool rear_cliff = (cliffs_ & kRearCliffs) != 0;
  if (front_cliff && rear_cliff) {
    return {};
  }
  Allow result;
  result.forward = !front_cliff && !front_blocked_;
  result.backward = !rear_cliff && !rear_blocked_;
  result.rotate = !front_cliff && !rear_cliff;
  // 走り始めの行き過ぎを含めた実際の速度を、復帰の上限に収めるため、指令はそれより低くする
  result.limit_mps =
      result.rotate ? in.limit_mps : std::fmin(in.limit_mps, limits::kCliffRecoveryCommandMaxMps);
  return result;
}

}  // namespace robot_base::core
