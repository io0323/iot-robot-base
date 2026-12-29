#pragma once

#include <chrono>
#include <optional>

namespace robot_base::hal {

// 範囲外（障害物なし）と故障を取り違えないように、別の値で表す
struct Range {
  enum class Kind { Fault, OutOfRange, Measured };
  Kind kind{Kind::Fault};
  double distance_m{0.0};
};

// 取得できていない値は空にする
struct SlowReadings {
  std::optional<std::chrono::steady_clock::time_point> read_at;
  Range front_left, front_right, rear;
  std::optional<double> yaw_deg, battery_v, temp_c, humid_pct;
  std::optional<double> pan_deg, tilt_deg;
};

// I2C のスレッドから呼ぶ。固まっても制御ループを巻き込まない
class SlowBus {
 public:
  SlowBus() = default;
  SlowBus(const SlowBus&) = delete;
  SlowBus& operator=(const SlowBus&) = delete;
  virtual ~SlowBus() = default;

  virtual SlowReadings read(std::chrono::steady_clock::time_point now) = 0;
  virtual bool write_servo(double pan_deg, double tilt_deg) = 0;
};

}  // namespace robot_base::hal
