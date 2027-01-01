#include "robot_base/hal/rpi/rpi_config.hpp"

namespace robot_base::hal::rpi {

bool valid_axes(const std::array<Axis, 3>& axes) {
  std::array<bool, 3> used{};
  double sign = 1.0;
  for (const Axis& axis : axes) {
    if (axis.index >= used.size() || used[axis.index] || (axis.sign != 1.0 && axis.sign != -1.0)) {
      return false;
    }
    used[axis.index] = true;
    sign *= axis.sign;
  }
  // 並べ替えが順送りなら右手系のまま。入れ替えなら、符号も奇数個変わっている必要がある
  const bool cyclic = (axes[0].index + 1) % 3 == axes[1].index;
  return sign == (cyclic ? 1.0 : -1.0);
}

}  // namespace robot_base::hal::rpi
