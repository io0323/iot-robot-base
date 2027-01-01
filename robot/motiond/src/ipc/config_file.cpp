#include "robot_base/ipc/config_file.hpp"

#include <array>
#include <optional>
#include <toml++/toml.hpp>

namespace robot_base::ipc {
namespace {

// "+x"、"-z" のような2文字
std::optional<hal::rpi::Axis> parse_axis(const std::optional<std::string>& text) {
  if (!text || text->size() != 2 || ((*text)[0] != '+' && (*text)[0] != '-') || (*text)[1] < 'x' ||
      (*text)[1] > 'z') {
    return std::nullopt;
  }
  return hal::rpi::Axis{static_cast<std::size_t>((*text)[1] - 'x'), (*text)[0] == '+' ? 1.0 : -1.0};
}

}  // namespace

ConfigFile load_config(const std::string& path) {
  ConfigFile file;
  toml::table table;
  try {
    table = toml::parse_file(path);
  } catch (const toml::parse_error&) {
    file.error = "robot.toml";
    return file;
  }
  for (const core::ConfigField& field : core::kConfigFields) {
    const auto node = table[field.section][field.key];
    // 文字列や真偽値を、数値に読み替えない
    if (!node.is_number()) {
      file.error = field.key;
      return file;
    }
    file.config.*field.member = node.value<double>().value_or(-1.0);
  }
  file.error = core::invalid_field(file.config);
  return file;
}

RpiConfigFile load_rpi_config(const std::string& path, const core::RobotConfig& robot) {
  using hal::rpi::RpiConfig;
  RpiConfigFile file;
  toml::table table;
  try {
    table = toml::parse_file(path);
  } catch (const toml::parse_error&) {
    file.error = "robot.toml";
    return file;
  }
  struct Flag {
    const char* key;
    bool RpiConfig::* member;
  };
  constexpr std::array<Flag, 6> kFlags{{
      {"motor_left_inverted", &RpiConfig::motor_left_inverted},
      {"motor_right_inverted", &RpiConfig::motor_right_inverted},
      {"encoder_left_inverted", &RpiConfig::encoder_left_inverted},
      {"encoder_right_inverted", &RpiConfig::encoder_right_inverted},
      {"pan_inverted", &RpiConfig::pan_inverted},
      {"tilt_inverted", &RpiConfig::tilt_inverted},
  }};
  for (const Flag& flag : kFlags) {
    const auto value = table["mounting"][flag.key].value_exact<bool>();
    if (!value) {
      // 向きを取り違えると、速度の制御が逆に働く。書いていなければ、決めつけずに断る
      file.error = flag.key;
      return file;
    }
    file.config.*flag.member = *value;
  }
  constexpr std::array<const char*, 3> kAxes{"imu_front", "imu_left", "imu_up"};
  for (std::size_t i = 0; i < kAxes.size(); ++i) {
    const auto axis = parse_axis(table["mounting"][kAxes[i]].value_exact<std::string>());
    if (!axis) {
      file.error = kAxes[i];
      return file;
    }
    file.config.imu_axes[i] = *axis;
  }
  if (!hal::rpi::valid_axes(file.config.imu_axes)) {
    file.error = "imu_axes";
    return file;
  }
  file.config.pan_center_us = robot.pan_center_us;
  file.config.tilt_center_us = robot.tilt_center_us;
  file.config.us_per_deg = robot.us_per_deg;
  return file;
}

}  // namespace robot_base::ipc
