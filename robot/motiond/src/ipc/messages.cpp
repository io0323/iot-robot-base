#include "robot_base/ipc/messages.hpp"

#include <array>
#include <cmath>
#include <nlohmann/json.hpp>
#include <stdexcept>
#include <utility>

#include "robot_base/core/constants.hpp"

namespace robot_base::ipc {
namespace {

using nlohmann::json;
namespace limits = core::constants;

template <typename T, std::size_t N>
using Names = std::array<std::pair<T, const char*>, N>;

constexpr Names<Mode, 5> kModes{{{Mode::Boot, "BOOT"},
                                 {Mode::Idle, "IDLE"},
                                 {Mode::Manual, "MANUAL"},
                                 {Mode::Patrol, "PATROL"},
                                 {Mode::Action, "ACTION"}}};
constexpr Names<Source, 3> kSources{
    {{Source::Manual, "MANUAL"}, {Source::Patrol, "PATROL"}, {Source::Action, "ACTION"}}};
constexpr Names<core::Safety, 3> kSafety{{{core::Safety::Ok, "OK"},
                                          {core::Safety::SafeStop, "SAFE_STOP"},
                                          {core::Safety::EStop, "E_STOP"}}};
constexpr Names<core::Reason, 10> kReasons{{{core::CommLost, "COMM_LOST"},
                                            {core::Cliff, "CLIFF"},
                                            {core::Tilt, "TILT"},
                                            {core::BehaviorLost, "BEHAVIOR_LOST"},
                                            {core::LowBattery, "LOW_BATTERY"},
                                            {core::SensorFault, "SENSOR_FAULT"},
                                            {core::Restarted, "RESTARTED"},
                                            {core::AppEstop, "APP_ESTOP"},
                                            {core::DrivePowerOff, "DRIVE_POWER_OFF"},
                                            {core::ApiLost, "API_LOST"}}};
constexpr Names<core::CliffPosition, 4> kCliffs{{{core::CliffFrontLeft, "front_left"},
                                                 {core::CliffFrontRight, "front_right"},
                                                 {core::CliffRearLeft, "rear_left"},
                                                 {core::CliffRearRight, "rear_right"}}};

template <typename T, std::size_t N>
const char* name_of(const Names<T, N>& names, T value) {
  for (const auto& [key, name] : names) {
    if (key == value) {
      return name;
    }
  }
  throw std::logic_error("value has no name");
}

template <typename T, std::size_t N>
T value_of(const Names<T, N>& names, const json& name) {
  for (const auto& [key, text] : names) {
    if (name == text) {
      return key;
    }
  }
  throw std::invalid_argument("unknown name");
}

// nlohmann::json の変換は真偽値を数値として通すため、型を先に確かめる
double number(const json& object, const char* key, double min, double max) {
  const json& value = object.at(key);
  if (!value.is_number()) {
    throw std::invalid_argument(key);
  }
  const auto result = value.get<double>();
  if (!std::isfinite(result) || result < min || result > max) {
    throw std::out_of_range(key);
  }
  return result;
}

std::string request_id(const json& object) {
  auto id = object.at("request_id").get<std::string>();
  if (id.empty()) {
    throw std::invalid_argument("request_id");
  }
  return id;
}

json reason_names(std::uint32_t reasons) {
  json names = json::array();
  for (const auto& [reason, name] : kReasons) {
    if ((reasons & reason) != 0) {
      names.push_back(name);
    }
  }
  return names;
}

json safety_fields(const core::SafetyOutput& safety) {
  return {{"safety", name_of(kSafety, safety.state)},
          {"reasons", reason_names(safety.reasons)},
          {"allow",
           {{"forward", safety.allow.forward},
            {"backward", safety.allow.backward},
            {"rotate", safety.allow.rotate},
            {"limit_mps", safety.allow.limit_mps}}}};
}

json optional_number(const std::optional<double>& value) {
  return value ? json(*value) : json(nullptr);
}

json range(const hal::Range& value) {
  switch (value.kind) {
    case hal::Range::Kind::Measured:
      return value.distance_m;
    case hal::Range::Kind::OutOfRange:
      return "OUT_OF_RANGE";
    case hal::Range::Kind::Fault:
      break;
  }
  return nullptr;
}

MotionMessage motion_from(const json& object) {
  const auto type = object.at("type").get<std::string>();
  if (type == "beat") {
    return Beat{value_of(kModes, object.at("mode"))};
  }
  if (type == "velocity") {
    const json& expires = object.at("expires_mono_ns");
    if (!expires.is_number_unsigned()) {
      throw std::invalid_argument("expires_mono_ns");
    }
    return Velocity{value_of(kSources, object.at("source")),
                    number(object, "linear_mps", -limits::drive::kBackwardMaxMps,
                           limits::drive::kForwardMaxMps),
                    number(object, "angular_rps", -limits::drive::kAngularMaxRps,
                           limits::drive::kAngularMaxRps),
                    expires.get<std::int64_t>()};
  }
  if (type == "head") {
    const Head head{
        number(object, "pan_deg", limits::head::kPanMinDeg, limits::head::kPanMaxDeg),
        number(object, "tilt_deg", limits::head::kTiltMinDeg, limits::head::kTiltMaxDeg),
        number(object, "max_dps", 0.0, limits::head::kMaxDps)};
    if (head.max_dps <= 0.0) {
      throw std::out_of_range("max_dps");
    }
    return head;
  }
  throw std::invalid_argument("type");
}

std::uint32_t reasons_from(const json& object) {
  const json& names = object.at("reasons");
  if (!names.is_array() || names.empty()) {
    throw std::invalid_argument("reasons");
  }
  std::uint32_t reasons = 0;
  for (const json& name : names) {
    reasons |= value_of(kReasons, name);
  }
  return reasons;
}

SafetyMessage safety_from(const json& object) {
  const auto type = object.at("type").get<std::string>();
  if (type == "beat") {
    return ApiBeat{};
  }
  if (type == "estop") {
    return Estop{request_id(object)};
  }
  if (type == "release") {
    return Release{request_id(object)};
  }
  if (type == "ack") {
    Ack ack{request_id(object), 0};
    ack.reasons = reasons_from(object);
    return ack;
  }
  throw std::invalid_argument("type");
}

// 受信した内容の誤りはここで空に変え、通信の処理を止めない
template <typename Parse>
auto parse(std::string_view text, Parse from) -> std::optional<decltype(from(json{}))> {
  try {
    const json object = json::parse(text);
    if (!object.is_object()) {
      return std::nullopt;
    }
    return from(object);
  } catch (const json::exception&) {
    return std::nullopt;
  } catch (const std::logic_error&) {
    return std::nullopt;
  }
}

template <typename... Handlers>
struct Overloaded : Handlers... {
  using Handlers::operator()...;
};
template <typename... Handlers>
Overloaded(Handlers...) -> Overloaded<Handlers...>;

}  // namespace

std::optional<MotionMessage> parse_motion(std::string_view text) {
  return parse(text, motion_from);
}

std::optional<SafetyMessage> parse_safety(std::string_view text) {
  return parse(text, safety_from);
}

std::string encode_mark(std::uint32_t reasons) {
  return json{{"reasons", reason_names(reasons)}}.dump();
}

std::optional<std::uint32_t> parse_mark(std::string_view text) {
  const auto reasons = parse(text, reasons_from);
  return reasons && (*reasons & ~core::kEstopReasons) == 0 ? reasons : std::nullopt;
}

bool looks_like_estop(std::string_view text) {
  const json object = json::parse(text, nullptr, false);
  if (!object.is_object()) {
    return false;
  }
  const auto type = object.find("type");
  return type != object.end() && *type == "estop";
}

std::string encode(const MotionMessage& message) {
  const json object =
      std::visit(Overloaded{[](const Beat& beat) {
                              return json{{"type", "beat"}, {"mode", name_of(kModes, beat.mode)}};
                            },
                            [](const Velocity& velocity) {
                              return json{{"type", "velocity"},
                                          {"source", name_of(kSources, velocity.source)},
                                          {"linear_mps", velocity.linear_mps},
                                          {"angular_rps", velocity.angular_rps},
                                          {"expires_mono_ns", velocity.expires_mono_ns}};
                            },
                            [](const Head& head) {
                              return json{{"type", "head"},
                                          {"pan_deg", head.pan_deg},
                                          {"tilt_deg", head.tilt_deg},
                                          {"max_dps", head.max_dps}};
                            }},
                 message);
  return object.dump();
}

std::string encode(const SafetyMessage& message) {
  const json object =
      std::visit(Overloaded{[](const ApiBeat& /*beat*/) { return json{{"type", "beat"}}; },
                            [](const Estop& estop) {
                              return json{{"type", "estop"}, {"request_id", estop.request_id}};
                            },
                            [](const Release& release) {
                              return json{{"type", "release"}, {"request_id", release.request_id}};
                            },
                            [](const Ack& ack) {
                              return json{{"type", "ack"},
                                          {"request_id", ack.request_id},
                                          {"reasons", reason_names(ack.reasons)}};
                            }},
                 message);
  return object.dump();
}

std::string encode(const Telemetry& message) {
  const hal::SlowReadings& readings = message.readings;
  json object = safety_fields(message.safety);
  object["type"] = "telemetry";
  object["speed_mps"] = optional_number(message.speed_mps);
  object["yaw_deg"] = optional_number(message.yaw_deg);
  object["pan_deg"] = optional_number(message.pan_deg);
  object["tilt_deg"] = optional_number(message.tilt_deg);
  object["battery_v"] = optional_number(readings.battery_v);
  object["temp_c"] = optional_number(readings.temp_c);
  object["humid_pct"] = optional_number(readings.humid_pct);
  object["ranges_m"] = {{"front_left", range(readings.front_left)},
                        {"front_right", range(readings.front_right)},
                        {"rear", range(readings.rear)}};
  return object.dump();
}

std::string encode(const Result& message) {
  return json{{"type", "result"},
              {"request_id", message.request_id},
              {"ok", !message.code.has_value()},
              {"code", message.code ? json(*message.code) : json(nullptr)}}
      .dump();
}

std::string encode(const core::SafetyOutput& message) {
  json object = safety_fields(message);
  object["type"] = "safety";
  if (message.cliffs) {
    json names = json::array();
    for (const auto& [cliff, name] : kCliffs) {
      if ((*message.cliffs & cliff) != 0) {
        names.push_back(name);
      }
    }
    object["cliffs"] = std::move(names);
  }
  return object.dump();
}

}  // namespace robot_base::ipc
