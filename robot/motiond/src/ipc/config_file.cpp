#include "robot_base/ipc/config_file.hpp"

#include <toml++/toml.hpp>

namespace robot_base::ipc {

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

}  // namespace robot_base::ipc
