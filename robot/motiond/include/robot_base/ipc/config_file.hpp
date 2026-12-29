#pragma once

#include <string>

#include "robot_base/core/robot_config.hpp"

namespace robot_base::ipc {

struct ConfigFile {
  core::RobotConfig config;
  // 誤りのある最初の項目の名前。正しければ nullptr
  const char* error{nullptr};
};

// robot.toml を読み、範囲を確かめる。起動時に1回だけ使う
ConfigFile load_config(const std::string& path);

}  // namespace robot_base::ipc
