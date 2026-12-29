#pragma once

#include <chrono>
#include <cstdint>
#include <optional>

namespace robot_base::core {

enum class Mode { Boot, Idle, Manual, Patrol, Action };

struct Twist {
  double linear_mps{0.0}, angular_rps{0.0};
};

// behavior から届いた最新の内容。モードが変わったら、前のモードの指令は捨てる
struct BehaviorCommand {
  Mode mode{Mode::Boot};
  std::optional<std::chrono::steady_clock::time_point> beat_at;
  std::optional<std::chrono::steady_clock::time_point> expires_at;
  Twist twist;
};

// 通信スレッドから制御ループへの、確認と解除の要求。番号が変わったら1回だけ処理する
struct SafetyRequest {
  enum class Kind { Acknowledge, Release };
  std::uint32_t id{0};
  Kind kind{Kind::Acknowledge};
  std::uint32_t reasons{0};
  // 解除を決めたときの緊急停止の番号。その後に次が来ていたら、解除を取りやめる
  std::uint32_t estops_seen{0};
};

}  // namespace robot_base::core
