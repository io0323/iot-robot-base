#pragma once

#include "robot_base/hal/rpi/part.hpp"
#include "robot_base/hal/rpi/pca9685.hpp"

namespace robot_base::hal::rpi {

// 距離センサー1個。起こして、アドレスを変え、33 ms ごとに測る
class Vl53l1x : public Part {
 public:
  // waking は、同じ初期アドレスを使う部品どうしで共有する。起こすのは1度に1個だけ
  Vl53l1x(I2c& bus, Pca9685& power, unsigned channel, std::uint8_t address, Vl53l1x*& waking,
          Range& range);

  Step step(Clock::time_point now, SlowReadings& readings) override;
  void restart() override;
  // 起こす前の状態に戻し、値を故障にする
  void power_down();

  [[nodiscard]] SlowReadings::Time measured_at() const { return measured_at_; }
  [[nodiscard]] Range range() const { return range_; }

  // 状態の生の値と距離から、範囲外と故障を分ける。使えない値なら false
  static bool classify(std::uint8_t status, std::uint16_t distance_mm, Range& range);

 private:
  enum class State { Off, Shutdown, Booting, Configuring, Calibrating, Running };

  Step wake(Clock::time_point now);
  Step find(Clock::time_point now);
  Step configure(Clock::time_point now);
  Step calibrate(Clock::time_point now);
  Step measure(Clock::time_point now);
  bool data_ready(bool& ready);

  bool write(std::uint16_t reg, const std::uint8_t* data, std::size_t size);
  bool write8(std::uint16_t reg, std::uint8_t value) { return write(reg, &value, 1); }
  bool write16(std::uint16_t reg, std::uint16_t value);
  bool read(std::uint8_t address, std::uint16_t reg, std::uint8_t* data, std::size_t size);
  bool identified(std::uint8_t address);

  I2c& bus_;
  Pca9685& power_;
  unsigned channel_;
  std::uint8_t address_;
  Vl53l1x*& waking_;
  Range& range_;
  State state_{State::Off};
  int generation_{0};
  Clock::time_point next_at_{}, since_{};
  SlowReadings::Time measured_at_;
};

}  // namespace robot_base::hal::rpi
