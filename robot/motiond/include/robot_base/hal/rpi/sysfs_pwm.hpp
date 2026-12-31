#pragma once

#include <memory>
#include <string>

#include "robot_base/hal/rpi/os.hpp"

namespace robot_base::hal::rpi {

// root は、pwmchip が並ぶフォルダー。device は、その中から選ぶ部品の名前
std::unique_ptr<Pwm> open_sysfs_pwm(const std::string& root, const std::string& device);

}  // namespace robot_base::hal::rpi
