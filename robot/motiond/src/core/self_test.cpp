#include "robot_base/core/self_test.hpp"

#include <algorithm>
#include <cmath>

#include "robot_base/core/constants.hpp"

namespace robot_base::core {
namespace {

namespace limits = constants::safety;
using Seconds = std::chrono::duration<double>;
using std::chrono::milliseconds;

// 自己診断だけで使う目安。走行中の安全の判定には使わない
constexpr milliseconds kGiveUpAfter{5000};
constexpr milliseconds kStillFor{1000};
constexpr double kStillRateSpreadRps = 0.05;
constexpr double kGravityMps2 = 9.80665;
constexpr double kGravityTolerance = 0.2;
constexpr double kBatteryMinV = 4.0, kBatteryMaxV = 9.0;

bool fresh(const hal::SlowReadings::Time& at, Clock::time_point now, std::int64_t stale_ms) {
  // 今より大きく先の時刻は、時計が食い違っている。いつまでも新しいとみなさない
  return at && std::chrono::abs(now - *at) <= milliseconds(stale_ms);
}

const char* implausible(const hal::SlowReadings& slow, Clock::time_point now) {
  const auto& accel = slow.imu.accel_mps2;
  const double gravity = std::hypot(accel[0], accel[1], accel[2]);
  if (!(std::abs(gravity - kGravityMps2) <= kGravityTolerance * kGravityMps2)) {
    return "imu";
  }
  const double volts = slow.battery_v.value_or(0.0);
  if (!(volts >= kBatteryMinV && volts <= kBatteryMaxV)) {
    return "battery";
  }
  if (!fresh(slow.env_at, now, limits::kEnvStaleMs)) {
    return "environment";
  }
  return nullptr;
}

}  // namespace

const char* broken_sensor(const hal::FastInputs& fast, const hal::SlowReadings& slow,
                          Clock::time_point now) {
  // エンコーダーと段差は毎周読むので、姿勢と同じ古さまでしか許さない
  if (!fresh(fast.sampled_at, now, limits::kImuStaleMs)) {
    return "gpio";
  }
  if (!fast.encoder_ok) {
    return "encoder";
  }
  if (!fresh(slow.imu_at, now, limits::kImuStaleMs)) {
    return "imu";
  }
  const auto fault = [](const hal::Range& range) { return range.kind == hal::Range::Kind::Fault; };
  if (!fresh(slow.ranges_at, now, limits::kRangeStaleMs) || fault(slow.front_left) ||
      fault(slow.front_right) || fault(slow.rear)) {
    return "range";
  }
  if (!slow.battery_v || !fresh(slow.battery_at, now, limits::kBatteryStaleMs)) {
    return "battery";
  }
  return nullptr;
}

void SelfTest::update(const hal::FastInputs& fast, const hal::SlowReadings& slow,
                      Clock::time_point now) {
  const Clock::time_point started_at = started_at_.value_or(now);
  started_at_ = started_at;
  if (config_error_ != nullptr) {
    failure_ = config_error_;
    return;
  }
  const char* part = broken_sensor(fast, slow, now);
  if (part == nullptr) {
    part = implausible(slow, now);
  }
  if (part != nullptr) {
    still_.reset();
  } else if (measure_bias(fast, slow)) {
    passed_ = true;
    failure_ = nullptr;
    return;
  } else {
    part = "moving";
  }
  if (now - started_at >= kGiveUpAfter) {
    failure_ = part;
  }
}

bool SelfTest::measure_bias(const hal::FastInputs& fast, const hal::SlowReadings& slow) {
  if (!slow.imu_at) {
    return false;
  }
  const auto& integral = slow.imu.angle_integral_rad;
  const Clock::time_point at = *slow.imu_at;
  if (!still_ || still_->encoder_left != fast.encoder_left ||
      still_->encoder_right != fast.encoder_right) {
    still_ = Still{at, at, integral, integral, {}, {}, fast.encoder_left, fast.encoder_right, 0};
    return false;
  }
  if (at <= still_->last_at) {
    return false;
  }
  const double dt_s = Seconds(at - still_->last_at).count();
  bool moved = false;
  for (std::size_t axis = 0; axis < integral.size(); ++axis) {
    // ずれの大きさは部品ごとに違うため、角速度そのものではなく、ばらつきで動きを見つける
    const double rate = (integral[axis] - still_->last[axis]) / dt_s;
    double& min = still_->min[axis];
    double& max = still_->max[axis];
    min = still_->samples == 0 ? rate : std::min(min, rate);
    max = still_->samples == 0 ? rate : std::max(max, rate);
    moved = moved || max - min > kStillRateSpreadRps;
  }
  if (moved) {
    still_.reset();
    return false;
  }
  still_->last = integral;
  still_->last_at = at;
  ++still_->samples;
  const auto duration = at - still_->since;
  if (duration < kStillFor) {
    return false;
  }
  for (std::size_t axis = 0; axis < integral.size(); ++axis) {
    bias_[axis] = (integral[axis] - still_->first[axis]) / Seconds(duration).count();
  }
  return true;
}

}  // namespace robot_base::core
