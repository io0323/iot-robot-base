#include "robot_base/core/robot_config.hpp"

#include <cmath>

#include "robot_base/core/constants.hpp"

namespace robot_base::core {
namespace {

namespace limits = constants::drive;

bool in_range(double value, double max) { return value > 0.0 && value <= max; }

}  // namespace

const char* invalid_field(const RobotConfig& config) {
  for (const ConfigField& field : kConfigFields) {
    const double value = config.*field.member;
    // 比例と積分だけは 0 を許す。調整の途中で使う
    const bool allows_zero = field.member == &RobotConfig::kp || field.member == &RobotConfig::ki;
    if (!std::isfinite(value) || value < 0.0 || (value == 0.0 && !allows_zero)) {
      return field.key;
    }
  }
  if (!in_range(config.forward_mps, limits::kForwardMaxMps)) return "forward_mps";
  if (!in_range(config.backward_mps, limits::kBackwardMaxMps)) return "backward_mps";
  if (!in_range(config.angular_rps, limits::kAngularMaxRps)) return "angular_rps";
  if (!in_range(config.accel_mps2, limits::kAccelMps2)) return "accel_mps2";
  // 減速が弱いと、停止距離の見積もりより長く走る
  if (config.decel_mps2 < limits::kDecelMps2) return "decel_mps2";
  if (config.emergency_decel_mps2 < limits::kEmergencyDecelMps2 ||
      config.emergency_decel_mps2 < config.decel_mps2) {
    return "emergency_decel_mps2";
  }
  return nullptr;
}

}  // namespace robot_base::core
