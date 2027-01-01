#pragma once

#include <array>
#include <cstddef>

namespace robot_base::hal::rpi {

// 機体の1つの軸に当たる、部品の軸と符号
struct Axis {
  std::size_t index{0};
  double sign{0.0};
};

// 取り付け方で変わる値。初期値は不正な値にして、読み忘れを見つける
struct RpiConfig {
  bool motor_left_inverted{false}, motor_right_inverted{false};
  bool encoder_left_inverted{false}, encoder_right_inverted{false};
  bool pan_inverted{false}, tilt_inverted{false};
  std::array<Axis, 3> imu_axes{};
  double pan_center_us{0}, tilt_center_us{0}, us_per_deg{0};
};

// 3つの軸が重ならず、右手系のままなら true
[[nodiscard]] bool valid_axes(const std::array<Axis, 3>& axes);

}  // namespace robot_base::hal::rpi
