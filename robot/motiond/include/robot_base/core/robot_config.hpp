#pragma once

#include <array>
#include <cstddef>

namespace robot_base::core {

// robot.toml の内容。初期値は不正な値にして、読み忘れを自己診断で見つける
struct RobotConfig {
  double wheel_diameter_m{0}, track_m{0}, edges_per_rev{0};
  double forward_mps{0}, backward_mps{0}, angular_rps{0};
  double accel_mps2{0}, decel_mps2{0}, emergency_decel_mps2{0};
  double kff{0}, kp{-1}, ki{-1};
  double pan_center_us{0}, tilt_center_us{0}, us_per_deg{0};
};

struct ConfigField {
  const char* section;
  const char* key;
  double RobotConfig::* member;
};

constexpr std::array<ConfigField, 15> kConfigFields{{
    {"wheels", "diameter_m", &RobotConfig::wheel_diameter_m},
    {"wheels", "track_m", &RobotConfig::track_m},
    {"wheels", "edges_per_rev", &RobotConfig::edges_per_rev},
    {"limits", "forward_mps", &RobotConfig::forward_mps},
    {"limits", "backward_mps", &RobotConfig::backward_mps},
    {"limits", "angular_rps", &RobotConfig::angular_rps},
    {"limits", "accel_mps2", &RobotConfig::accel_mps2},
    {"limits", "decel_mps2", &RobotConfig::decel_mps2},
    {"limits", "emergency_decel_mps2", &RobotConfig::emergency_decel_mps2},
    {"pi", "kff", &RobotConfig::kff},
    {"pi", "kp", &RobotConfig::kp},
    {"pi", "ki", &RobotConfig::ki},
    {"servo", "pan_center_us", &RobotConfig::pan_center_us},
    {"servo", "tilt_center_us", &RobotConfig::tilt_center_us},
    {"servo", "us_per_deg", &RobotConfig::us_per_deg},
}};

// 範囲を外れた最初の項目の名前。すべて正しければ nullptr
const char* invalid_field(const RobotConfig& config);

}  // namespace robot_base::core
