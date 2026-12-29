#include "robot_base/core/safety_latch.hpp"

namespace robot_base::core {

void SafetyLatch::request_estop() { latched_ |= AppEstop; }

SafetyOutput SafetyLatch::output() const {
  const bool estop = (latched_ & AppEstop) != 0;
  return {estop ? Safety::EStop : Safety::SafeStop, latched_, Allow{}};
}

}  // namespace robot_base::core
