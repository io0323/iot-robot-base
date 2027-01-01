#include <gtest/gtest.h>

#include <filesystem>
#include <fstream>
#include <nlohmann/json.hpp>

#include "robot_base/ipc/messages.hpp"

namespace robot_base::ipc {
namespace {

using nlohmann::json;

std::vector<std::filesystem::path> files(const std::string& prefix) {
  std::vector<std::filesystem::path> result;
  for (const auto& entry :
       std::filesystem::directory_iterator(std::string(ROBOT_BASE_VECTORS_DIR) + "/ipc")) {
    if (entry.path().filename().string().rfind(prefix, 0) == 0) {
      result.push_back(entry.path());
    }
  }
  return result;
}

json load(const std::filesystem::path& path) { return json::parse(std::ifstream(path)); }

std::string text_of(const json& item) {
  return item.contains("raw") ? item.at("raw").get<std::string>() : item.at("message").dump();
}

json known_fields(json message) {
  message.erase("future_field");
  return message;
}

std::optional<double> number(const json& value) {
  return value.is_null() ? std::nullopt : std::optional(value.get<double>());
}

hal::Range range(const json& value) {
  if (value.is_number()) {
    return {hal::Range::Kind::Measured, value.get<double>()};
  }
  return {value.is_null() ? hal::Range::Kind::Fault : hal::Range::Kind::OutOfRange, 0.0};
}

core::SafetyOutput safety(const json& message) {
  const auto& allow = message.at("allow");
  // 理由の名前の変換は、受信側の処理をそのまま使って確かめる
  std::uint32_t reasons = 0;
  if (!message.at("reasons").empty()) {
    const auto ack = parse_safety(
        json{{"type", "ack"}, {"request_id", "x"}, {"reasons", message.at("reasons")}}.dump());
    reasons = std::get<Ack>(ack.value()).reasons;
  }
  std::optional<std::uint32_t> cliffs;
  if (message.contains("cliffs")) {
    cliffs = 0;
    for (const json& name : message.at("cliffs")) {
      *cliffs |= name == "front_left"    ? core::CliffFrontLeft
                 : name == "front_right" ? core::CliffFrontRight
                 : name == "rear_left"   ? core::CliffRearLeft
                                         : core::CliffRearRight;
    }
  }
  const auto name = message.at("safety").get<std::string>();
  return {name == "OK"       ? core::Safety::Ok
          : name == "E_STOP" ? core::Safety::EStop
                             : core::Safety::SafeStop,
          reasons,
          {allow.at("forward"), allow.at("backward"), allow.at("rotate"), allow.at("limit_mps")},
          cliffs};
}

template <typename Parse>
void check_incoming(const std::filesystem::path& path, Parse parse) {
  const json vectors = load(path);
  ASSERT_FALSE(vectors.at("valid").empty());
  ASSERT_FALSE(vectors.at("invalid").empty());
  for (const json& item : vectors.at("valid")) {
    SCOPED_TRACE(path.filename().string() + ": " + item.at("name").get<std::string>());
    const auto message = parse(text_of(item));
    ASSERT_TRUE(message);
    EXPECT_EQ(json::parse(encode(*message)), known_fields(item.at("message")));
  }
  for (const json& item : vectors.at("invalid")) {
    SCOPED_TRACE(path.filename().string() + ": " + item.at("name").get<std::string>());
    EXPECT_FALSE(parse(text_of(item)));
  }
}

TEST(Vectors, Motion) {
  int count = 0;
  for (const auto& path : files("motion.")) {
    if (path.filename() != "motion.telemetry.json") {
      check_incoming(path, parse_motion);
      ++count;
    }
  }
  EXPECT_EQ(count, 3);
}

TEST(Vectors, Safety) {
  for (const char* name : {"safety.beat", "safety.estop", "safety.release", "safety.ack"}) {
    ASSERT_EQ(files(name).size(), 1u);
    check_incoming(files(name).front(), parse_safety);
  }
}

TEST(Vectors, TelemetryIsWrittenAsSpecified) {
  const json vectors = load(files("motion.telemetry").at(0));
  for (const json& item : vectors.at("valid")) {
    const json& message = item.at("message");
    const json& ranges = message.at("ranges_m");
    Telemetry telemetry;
    telemetry.safety = safety(message);
    telemetry.speed_mps = number(message.at("speed_mps"));
    telemetry.yaw_deg = number(message.at("yaw_deg"));
    telemetry.pan_deg = number(message.at("pan_deg"));
    telemetry.tilt_deg = number(message.at("tilt_deg"));
    telemetry.readings.battery_v = number(message.at("battery_v"));
    telemetry.readings.temp_c = number(message.at("temp_c"));
    telemetry.readings.humid_pct = number(message.at("humid_pct"));
    telemetry.readings.front_left = range(ranges.at("front_left"));
    telemetry.readings.front_right = range(ranges.at("front_right"));
    telemetry.readings.rear = range(ranges.at("rear"));
    EXPECT_EQ(json::parse(encode(telemetry)), known_fields(message));
  }
}

TEST(Vectors, ResultIsWrittenAsSpecified) {
  const json vectors = load(files("safety.result").at(0));
  for (const json& item : vectors.at("valid")) {
    const json& message = item.at("message");
    Result result{message.at("request_id"), std::nullopt};
    if (message.at("code").is_string()) {
      result.code = message.at("code").get<std::string>();
    }
    EXPECT_EQ(json::parse(encode(result)), known_fields(message));
  }
}

TEST(Vectors, SafetyStateIsWrittenAsSpecified) {
  const json vectors = load(files("safety.safety").at(0));
  for (const json& item : vectors.at("valid")) {
    const json& message = item.at("message");
    EXPECT_EQ(json::parse(encode(safety(message))), known_fields(message));
  }
}

}  // namespace
}  // namespace robot_base::ipc
