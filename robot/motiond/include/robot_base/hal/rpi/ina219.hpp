#pragma once

#include "robot_base/hal/rpi/part.hpp"

namespace robot_base::hal::rpi {

// 電池の電圧と、モーターの電流
class Ina219 : public Part {
 public:
  explicit Ina219(I2c& bus);
  Step step(Clock::time_point now, SlowReadings& readings) override;
  void restart() override { configured_ = false; }

 private:
  Registers registers_;
  bool configured_{false};
  Clock::time_point next_at_{}, measured_at_{};
};

}  // namespace robot_base::hal::rpi
