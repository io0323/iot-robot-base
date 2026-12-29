#pragma once

#include <array>
#include <chrono>
#include <cstddef>
#include <optional>

#include "robot_base/core/commands.hpp"
#include "robot_base/core/robot_config.hpp"
#include "robot_base/core/safety.hpp"

namespace robot_base::core {

struct WheelSpeeds {
  double left_mps{0.0}, right_mps{0.0};
};

// 車体と車輪の速度の変換
class DiffDrive {
 public:
  explicit DiffDrive(double track_m) : track_m_(track_m) {}

  // どちらかが上限を超えたら、曲がる半径を変えないように両方を同じ比率で下げる
  [[nodiscard]] WheelSpeeds to_wheels(const Twist& twist) const;

 private:
  double track_m_;
};

// 障害物と段差による上限をかけ、加減速を制限する
class VelocityShaper {
 public:
  explicit VelocityShaper(const RobotConfig& config) : config_(config) {}

  Twist update(const Twist& target, const SafetyOutput& safety, double front_distance_m,
               double dt_s);
  // ブレーキをかけた後は、0 から加速し直す
  void reset() { current_ = {}; }

  [[nodiscard]] static double obstacle_limit(double distance_m);

 private:
  RobotConfig config_;
  Twist current_;
};

// 1輪分の速度制御。出力は -1〜1
class WheelController {
 public:
  explicit WheelController(const RobotConfig& config) : config_(config) {}

  double update(double target_mps, double speed_mps, double dt_s);
  void reset() { integral_ = 0.0; }

 private:
  RobotConfig config_;
  double integral_{0.0};
};

// エンコーダーから、直近3周の平均と、最新の1周の速度を求める
class WheelSpeedMeter {
 public:
  explicit WheelSpeedMeter(const RobotConfig& config);

  void update(std::int64_t edges, Clock::time_point sampled_at);
  [[nodiscard]] double average_mps() const { return average_mps_; }
  [[nodiscard]] double latest_mps() const { return latest_mps_; }

 private:
  struct Sample {
    std::int64_t edges{0};
    Clock::time_point at;
  };

  double meters_per_edge_;
  std::array<Sample, 4> samples_{};
  std::size_t count_{0};
  double average_mps_{0.0}, latest_mps_{0.0};
};

// 角速度98%、加速度2%の比率で傾きを計算する
class TiltEstimator {
 public:
  using Vector = std::array<double, 3>;

  void reset(const Vector& accel_mps2, const Vector& angle_integral_rad);
  // angle_integral_rad は、ずれを除いた角速度の積分。取りこぼしがないように、積分のまま受け取る
  void update(const Vector& accel_mps2, const Vector& angle_integral_rad);
  [[nodiscard]] double tilt_deg() const;

 private:
  double roll_rad_{0.0}, pitch_rad_{0.0};
  Vector last_integral_{};
};

// 出力しても回らない車輪を検出する
class StallDetector {
 public:
  bool update(double output, double speed_mps, Clock::time_point now);

 private:
  std::optional<Clock::time_point> since_;
};

// 1秒の平均の電圧
class BatteryAverage {
 public:
  void update(double volts, Clock::time_point sampled_at);
  [[nodiscard]] double volts() const;

 private:
  struct Sample {
    double volts{0.0};
    Clock::time_point at;
  };

  std::array<Sample, 10> samples_{};
  std::size_t count_{0}, next_{0};
};

}  // namespace robot_base::core
