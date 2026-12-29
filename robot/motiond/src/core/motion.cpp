#include "robot_base/core/motion.hpp"

#include <algorithm>
#include <cmath>

#include "robot_base/core/constants.hpp"

namespace robot_base::core {
namespace {

using Seconds = std::chrono::duration<double>;
using std::chrono::milliseconds;

constexpr double kPi = 3.14159265358979323846;
constexpr double kGyroWeight = 0.98;

// 0 へ近づく間は減速、0 から離れる間は加速の上限を使う
double ramp(double current, double target, double accel, double decel, double dt_s) {
  if (current * target < 0.0) {
    target = 0.0;  // 向きを変えるときは、いったん止まる
  }
  const double limit = (std::abs(target) < std::abs(current) ? decel : accel) * dt_s;
  return current + std::clamp(target - current, -limit, limit);
}

double wrap(double angle_rad) { return std::remainder(angle_rad, 2.0 * kPi); }

}  // namespace

WheelSpeeds DiffDrive::to_wheels(const Twist& twist) const {
  const double turn = twist.angular_rps * track_m_ / 2.0;
  WheelSpeeds wheels{twist.linear_mps - turn, twist.linear_mps + turn};
  const double fastest = std::max(std::abs(wheels.left_mps), std::abs(wheels.right_mps));
  if (fastest > constants::drive::kForwardMaxMps) {
    const double scale = constants::drive::kForwardMaxMps / fastest;
    wheels.left_mps *= scale;
    wheels.right_mps *= scale;
  }
  return wheels;
}

double VelocityShaper::obstacle_limit(double distance_m) {
  const double span = constants::safety::kObstacleSlowM - constants::safety::kObstacleStopM;
  const double limit =
      constants::drive::kForwardMaxMps * (distance_m - constants::safety::kObstacleStopM) / span;
  return std::clamp(limit, 0.0, constants::drive::kForwardMaxMps);
}

Twist VelocityShaper::update(const Twist& target, const SafetyOutput& safety,
                             double front_distance_m, double dt_s) {
  Twist goal;
  const bool running = safety.state == Safety::Ok;
  if (target.linear_mps > 0.0 && safety.allow.forward) {
    goal.linear_mps =
        std::min({target.linear_mps, safety.allow.limit_mps, obstacle_limit(front_distance_m)});
    if (obstacle_limit(front_distance_m) < constants::safety::kStallSpeedMps) {
      // 止まったとみなす速さでは、少しずつ進み続けて 25 cm の線を越えうる
      goal.linear_mps = 0.0;
    }
  } else if (target.linear_mps < 0.0 && safety.allow.backward) {
    goal.linear_mps = std::max(target.linear_mps, -safety.allow.limit_mps);
  }
  if (safety.allow.rotate) {
    goal.angular_rps = target.angular_rps;
  }
  const double decel = running ? config_.decel_mps2 : config_.emergency_decel_mps2;
  // 旋回は、車輪の縁の加速度が同じ上限になるように換算する
  const double radius_m = config_.track_m / 2.0;
  current_.linear_mps = ramp(current_.linear_mps, goal.linear_mps, config_.accel_mps2, decel, dt_s);
  current_.angular_rps = ramp(current_.angular_rps, goal.angular_rps, config_.accel_mps2 / radius_m,
                              decel / radius_m, dt_s);
  return current_;
}

double WheelController::update(double target_mps, double speed_mps, double dt_s) {
  if (target_mps == 0.0 && std::abs(speed_mps) < constants::safety::kStallSpeedMps) {
    integral_ = 0.0;
    return 0.0;
  }
  const double error = target_mps - speed_mps;
  const double next = integral_ + config_.ki * error * dt_s;
  const double output = config_.kff * target_mps + config_.kp * error + next;
  if (std::abs(output) < 1.0) {
    integral_ = next;
  }
  return std::clamp(output, -1.0, 1.0);
}

WheelSpeedMeter::WheelSpeedMeter(const RobotConfig& config)
    : meters_per_edge_(kPi * config.wheel_diameter_m / config.edges_per_rev) {}

void WheelSpeedMeter::update(std::int64_t edges, Clock::time_point sampled_at) {
  if (count_ > 0 && sampled_at <= samples_[0].at) {
    return;  // 新しい計測値がない。古さは別に調べる
  }
  std::copy_backward(samples_.begin(), samples_.end() - 1, samples_.end());
  samples_[0] = {edges, sampled_at};
  count_ = std::min(count_ + 1, samples_.size());
  if (count_ < 2) {
    return;
  }
  const auto speed_since = [this](const Sample& old) {
    const double distance_m = static_cast<double>(samples_[0].edges - old.edges) * meters_per_edge_;
    return distance_m / Seconds(samples_[0].at - old.at).count();
  };
  latest_mps_ = speed_since(samples_[1]);
  average_mps_ = speed_since(samples_[count_ - 1]);
}

void TiltEstimator::reset(const Vector& accel_mps2, const Vector& angle_integral_rad) {
  roll_rad_ = std::atan2(accel_mps2[1], accel_mps2[2]);
  pitch_rad_ = std::atan2(-accel_mps2[0], std::hypot(accel_mps2[1], accel_mps2[2]));
  last_integral_ = angle_integral_rad;
}

void TiltEstimator::update(const Vector& accel_mps2, const Vector& angle_integral_rad) {
  const double roll = roll_rad_ + angle_integral_rad[0] - last_integral_[0];
  const double pitch = pitch_rad_ + angle_integral_rad[1] - last_integral_[1];
  last_integral_ = angle_integral_rad;
  const double accel_roll = std::atan2(accel_mps2[1], accel_mps2[2]);
  const double accel_pitch = std::atan2(-accel_mps2[0], std::hypot(accel_mps2[1], accel_mps2[2]));
  roll_rad_ = wrap(roll + (1.0 - kGyroWeight) * wrap(accel_roll - roll));
  pitch_rad_ = wrap(pitch + (1.0 - kGyroWeight) * wrap(accel_pitch - pitch));
}

double TiltEstimator::tilt_deg() const {
  return std::acos(std::cos(roll_rad_) * std::cos(pitch_rad_)) * 180.0 / kPi;
}

bool StallDetector::update(double output, double speed_mps, Clock::time_point now) {
  if (std::abs(output) <= constants::safety::kStallOutput ||
      std::abs(speed_mps) >= constants::safety::kStallSpeedMps) {
    since_.reset();
    return false;
  }
  if (!since_) {
    since_ = now;
  }
  return now - *since_ >= milliseconds(constants::safety::kStallAfterMs);
}

void BatteryAverage::update(double volts, Clock::time_point sampled_at) {
  const auto interval = milliseconds(constants::battery::kAverageMs) / samples_.size();
  const std::size_t last = (next_ + samples_.size() - 1) % samples_.size();
  if (count_ > 0 && sampled_at - samples_[last].at < interval) {
    return;
  }
  samples_[next_] = {volts, sampled_at};
  next_ = (next_ + 1) % samples_.size();
  count_ = std::min(count_ + 1, samples_.size());
}

double BatteryAverage::volts() const {
  if (count_ == 0) {
    return 0.0;  // 分からない電圧を、十分にあるとみなさない
  }
  double sum = 0.0;
  for (std::size_t i = 0; i < count_; ++i) {
    sum += samples_[i].volts;
  }
  return sum / static_cast<double>(count_);
}

}  // namespace robot_base::core
