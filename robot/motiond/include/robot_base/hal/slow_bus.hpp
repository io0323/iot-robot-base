#pragma once

#include <array>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <optional>

namespace robot_base::hal {

// 範囲外（障害物なし）と故障を取り違えないように、別の値で表す
struct Range {
  enum class Kind { Fault, OutOfRange, Measured };
  Kind kind{Kind::Fault};
  double distance_m{0.0};
};

struct Imu {
  std::array<double, 3> accel_mps2{};
  // 起動からの角速度の積分。読む周期がずれても、間の動きを取りこぼさない
  std::array<double, 3> angle_integral_rad{};
};

// failed_parts の、下のビットからの並び。記録に出す名前
constexpr std::array<const char*, 7> kSlowPartNames{
    "pca9685", "range_front_left", "range_front_right", "range_rear",
    "imu",     "battery",          "environment"};
constexpr std::uint32_t kServoDriverFailed = 1u << 0;

// 取得できていない値は空にする。時刻は、それぞれを最後に読めた時刻
struct SlowReadings {
  using Time = std::optional<std::chrono::steady_clock::time_point>;
  Time imu_at, ranges_at, battery_at, env_at;
  Imu imu;
  Range front_left, front_right, rear;
  std::optional<double> battery_v, temp_c, humid_pct;
  // モーターの系統の電流。判定には使わない
  std::optional<double> motor_a;
  // 応答しない部品。判定には使わず、どれが壊れたかを知らせるために使う
  std::uint32_t failed_parts{0};
};

// I2C のスレッドから呼ぶ。固まっても制御ループを巻き込まない
class SlowBus {
 public:
  SlowBus() = default;
  SlowBus(const SlowBus&) = delete;
  SlowBus& operator=(const SlowBus&) = delete;
  virtual ~SlowBus() = default;

  virtual SlowReadings read_slow() = 0;
  virtual bool write_servo(double pan_deg, double tilt_deg) = 0;
  // 首の信号を止める。起動してから最初の write_servo までも、信号を出さない
  virtual bool release_servo() = 0;
};

}  // namespace robot_base::hal
