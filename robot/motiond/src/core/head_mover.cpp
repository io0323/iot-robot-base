#include "robot_base/core/head_mover.hpp"

#include <algorithm>

namespace robot_base::core {

bool HeadMover::step(double pan_deg, double tilt_deg, double max_dps, bool allowed, double dt_s) {
  if (!started_) {
    started_ = true;
    return true;
  }
  if (!allowed || (pan_deg == pan_deg_ && tilt_deg == tilt_deg_)) {
    return false;
  }
  const double limit = max_dps * dt_s;
  pan_deg_ += std::clamp(pan_deg - pan_deg_, -limit, limit);
  tilt_deg_ += std::clamp(tilt_deg - tilt_deg_, -limit, limit);
  return true;
}

}  // namespace robot_base::core
