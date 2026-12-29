#pragma once

#include <array>
#include <cstdint>
#include <optional>

#include "robot_base/core/safety.hpp"
#include "robot_base/hal/hal.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::core {

// 起動時の自己診断。部品の値を確かめ、静止した1秒間の角速度の平均をずれとして覚える
class SelfTest {
 public:
  // config_error は、設定の誤った項目の名前。正しければ nullptr
  explicit SelfTest(const char* config_error) : config_error_(config_error) {}

  void update(const hal::FastInputs& fast, const hal::SlowReadings& slow, Clock::time_point now);
  [[nodiscard]] bool passed() const { return passed_; }
  // 時間内に合格しなかった部品の名前。まだ待っている間は nullptr。調べるのは続ける
  [[nodiscard]] const char* failure() const { return failure_; }
  [[nodiscard]] const std::array<double, 3>& gyro_bias_rps() const { return bias_; }

 private:
  struct Still {
    Clock::time_point since, last_at;
    std::array<double, 3> first{}, last{}, min{}, max{};
    std::int64_t encoder_left{0}, encoder_right{0};
    int samples{0};
  };

  // 静止した時間が足りたら true
  bool measure_bias(const hal::FastInputs& fast, const hal::SlowReadings& slow);

  const char* config_error_;
  const char* failure_{nullptr};
  bool passed_{false};
  std::optional<Clock::time_point> started_at_;
  std::optional<Still> still_;
  std::array<double, 3> bias_{};
};

// 計測値が新しく、故障していないか。壊れている部品の名前を返し、なければ nullptr
const char* broken_sensor(const hal::FastInputs& fast, const hal::SlowReadings& slow,
                          Clock::time_point now);

}  // namespace robot_base::core
