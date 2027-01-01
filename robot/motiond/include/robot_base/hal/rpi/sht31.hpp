#pragma once

#include "robot_base/hal/rpi/part.hpp"

namespace robot_base::hal::rpi {

// 温度と湿度
class Sht31 : public Part {
 public:
  explicit Sht31(I2c& bus);
  Step step(Clock::time_point now, SlowReadings& readings) override;
  void restart() override { measuring_ = false; }

  // 初期値 0xFF、多項式 0x31
  [[nodiscard]] static std::uint8_t crc(const std::uint8_t* data, std::size_t size);

 private:
  Registers registers_;
  bool measuring_{false};
  Clock::time_point next_at_{};
};

}  // namespace robot_base::hal::rpi
