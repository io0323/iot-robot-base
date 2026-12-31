#pragma once

#include "robot_base/hal/rpi/part.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"

namespace robot_base::hal::rpi {

// 首のサーボと、距離センサーの XSHUT。初期化すると、全部の出力が Low になる
class Pca9685 : public Part {
 public:
  Pca9685(I2c& bus, const RpiConfig& config);

  Step step(Clock::time_point now, SlowReadings& readings) override;
  void restart() override;

  [[nodiscard]] bool ready() const { return state_ == State::Running; }
  // 初期化するたびに変わる。XSHUT も Low に戻ったことを、距離センサーの側で知るため
  [[nodiscard]] int generation() const { return generation_; }

  bool write_servo(double pan_deg, double tilt_deg);
  bool release_servo();
  bool set_xshut(unsigned channel, bool high);

 private:
  enum class State { Start, Waking, Running };

  Registers registers_;
  RpiConfig config_;
  State state_{State::Start};
  Clock::time_point next_at_{};
  int generation_{0};
};

}  // namespace robot_base::hal::rpi
