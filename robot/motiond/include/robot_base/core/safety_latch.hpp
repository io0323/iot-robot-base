#pragma once

#include "robot_base/core/safety.hpp"

namespace robot_base::core {

// P1 の間だけ使う、止まる方向にしか進まない安全状態。解除の手段を持たない
class SafetyLatch {
 public:
  void request_estop();
  [[nodiscard]] SafetyOutput output() const;

 private:
  std::uint32_t latched_{Restarted};
};

}  // namespace robot_base::core
