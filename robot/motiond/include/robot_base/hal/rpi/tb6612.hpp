#pragma once

#include <array>
#include <memory>
#include <optional>

#include "robot_base/hal/hal.hpp"
#include "robot_base/hal/rpi/os.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"

namespace robot_base::hal::rpi {

// モーターのドライバー。制御スレッドだけが使う
class Tb6612 {
 public:
  Tb6612(std::unique_ptr<Pwm> pwm, std::unique_ptr<Outputs> direction, const RpiConfig& config);
  ~Tb6612();
  Tb6612(const Tb6612&) = delete;
  Tb6612& operator=(const Tb6612&) = delete;

  bool write(const MotorOutput& output);

 private:
  struct Direction {
    bool in1{false}, in2{false};
    bool operator!=(const Direction& other) const { return in1 != other.in1 || in2 != other.in2; }
  };
  [[nodiscard]] static Direction direction_of(double output, bool inverted, Direction current);
  bool stop();

  std::unique_ptr<Pwm> pwm_;
  std::unique_ptr<Outputs> direction_;
  std::array<bool, 2> inverted_;
  std::array<Direction, 2> current_{};
  // 書き込みに失敗すると、今の出力が分からない
  bool known_{true};
};

}  // namespace robot_base::hal::rpi
