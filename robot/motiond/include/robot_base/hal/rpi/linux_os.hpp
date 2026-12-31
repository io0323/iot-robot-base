#pragma once

#include <memory>
#include <string>

#include "robot_base/hal/rpi/os.hpp"

namespace robot_base::hal::rpi {

struct LinuxPaths {
  // GPIO は番号でなく名前で選ぶ。別の部品の線を動かさないため
  std::string gpio_label{"pinctrl-bcm2711"};
  std::string pwm_root{"/sys/class/pwm"};
  std::string pwm_device{"fe20c000.pwm"};
  std::string i2c{"/dev/i2c-1"};
};

std::unique_ptr<Os> make_linux_os(LinuxPaths paths = {});

}  // namespace robot_base::hal::rpi
