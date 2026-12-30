#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <string_view>
#include <variant>

#include "robot_base/core/commands.hpp"
#include "robot_base/core/safety.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::ipc {

using core::Mode;
enum class Source { Manual, Patrol, Action };

// behavior → motiond
struct Beat {
  Mode mode{Mode::Boot};
};
struct Velocity {
  Source source{Source::Manual};
  double linear_mps{0}, angular_rps{0};
  std::int64_t expires_mono_ns{0};
};
struct Head {
  double pan_deg{0}, tilt_deg{0}, max_dps{0};
};
using MotionMessage = std::variant<Beat, Velocity, Head>;

// robot-api → motiond
struct ApiBeat {};
struct Estop {
  std::string request_id;
};
struct Release {
  std::string request_id;
};
struct Ack {
  std::string request_id;
  std::uint32_t reasons{0};
};
using SafetyMessage = std::variant<ApiBeat, Estop, Release, Ack>;

// motiond → behavior
struct Telemetry {
  core::SafetyOutput safety;
  std::optional<double> speed_mps, yaw_deg, pan_deg, tilt_deg;
  hal::SlowReadings readings;
};

// motiond → robot-api
struct Result {
  std::string request_id;
  std::optional<std::string> code;  // 空なら成功
};

// 不正なら空を返す。範囲を外れた値は、丸めずに拒否する
std::optional<MotionMessage> parse_motion(std::string_view text);
std::optional<SafetyMessage> parse_safety(std::string_view text);

// 不正な内容でも、緊急停止のつもりで送られたものかを調べる
bool looks_like_estop(std::string_view text);

// 緊急停止の印の中身。E_STOP 以外の理由や、知らない理由があれば空
std::string encode_mark(std::uint32_t reasons);
std::optional<std::uint32_t> parse_mark(std::string_view text);

std::string encode(const MotionMessage& message);
std::string encode(const SafetyMessage& message);
std::string encode(const Telemetry& message);
std::string encode(const Result& message);
std::string encode(const core::SafetyOutput& message);

}  // namespace robot_base::ipc
