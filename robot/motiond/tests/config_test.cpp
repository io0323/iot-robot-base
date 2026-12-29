#include <gtest/gtest.h>

#include <fstream>
#include <limits>
#include <regex>
#include <sstream>

#include "client.hpp"
#include "fake_hal.hpp"
#include "robot_base/ipc/config_file.hpp"

namespace robot_base {
namespace {

std::string default_text() {
  std::ostringstream text;
  text << std::ifstream(ROBOT_BASE_CONFIG_FILE).rdbuf();
  return text.str();
}

const char* error_of(const std::string& text) {
  const test::TempDir dir;
  const std::string path = dir.path + "/robot.toml";
  std::ofstream(path) << text;
  return ipc::load_config(path).error;
}

std::string with(const std::string& key, const std::string& line) {
  return std::regex_replace(default_text(), std::regex(key + " = [^\n]*"), line);
}

TEST(Config, DeployedFileIsValid) {
  const auto file = ipc::load_config(ROBOT_BASE_CONFIG_FILE);
  EXPECT_EQ(file.error, nullptr);
  const auto expected = test::default_config();
  for (const auto& field : core::kConfigFields) {
    EXPECT_EQ(file.config.*field.member, expected.*field.member) << field.key;
  }
}

TEST(Config, MissingBrokenOrNonNumericValuesAreRejected) {
  EXPECT_STREQ(ipc::load_config("/nonexistent/robot.toml").error, "robot.toml");
  EXPECT_STREQ(error_of("[wheels"), "robot.toml");
  for (const auto& field : core::kConfigFields) {
    const std::string key = field.key;
    for (const std::string& line : {std::string(), key + " = \"1\"", key + " = true",
                                    key + " = nan", key + " = inf", key + " = -1"}) {
      EXPECT_STREQ(error_of(with("\n" + key, "\n" + line)), field.key) << line;
    }
  }
  EXPECT_STREQ(error_of(with("track_m", "track_m = 0")), "track_m");
}

TEST(Config, LimitsAreCheckedAgainstTheConstants) {
  for (const char* line :
       {"forward_mps = 0.5", "angular_rps = 1.5", "kp = 0", "ki = 0", "emergency_decel_mps2 = 3"}) {
    const std::string text(line);
    EXPECT_EQ(error_of(with(text.substr(0, text.find(' ')), text)), nullptr) << line;
  }
  for (const char* line :
       {"forward_mps = 0.501", "backward_mps = 0.151", "angular_rps = 1.51", "accel_mps2 = 0.51",
        "decel_mps2 = 0.99", "emergency_decel_mps2 = 1.99"}) {
    const std::string text(line);
    const std::string key = text.substr(0, text.find(' '));
    EXPECT_EQ(std::string(error_of(with("\n" + key, "\n" + text))), key) << line;
  }
  // 通常の減速より弱い非常の減速は、意味がない
  EXPECT_STREQ(error_of(with("\ndecel_mps2", "\ndecel_mps2 = 2.5")), "emergency_decel_mps2");
}

}  // namespace
}  // namespace robot_base
