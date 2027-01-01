#pragma once

#include <string>

#include "robot_base/core/robot_config.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"

namespace robot_base::ipc {

struct ConfigFile {
  core::RobotConfig config;
  // 誤りのある最初の項目の名前。正しければ nullptr
  const char* error{nullptr};
};

// robot.toml を読み、範囲を確かめる。起動時に1回だけ使う
ConfigFile load_config(const std::string& path);

struct RpiConfigFile {
  hal::rpi::RpiConfig config;
  const char* error{nullptr};
};

// robot.toml の、取り付け方で変わる値。実機の下位層だけが使う
RpiConfigFile load_rpi_config(const std::string& path, const core::RobotConfig& robot);

}  // namespace robot_base::ipc
