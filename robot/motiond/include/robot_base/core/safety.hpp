#pragma once

#include <chrono>
#include <cstdint>
#include <optional>

namespace robot_base::core {

using Clock = std::chrono::steady_clock;

enum class Safety { Ok, SafeStop, EStop };

enum Reason : std::uint32_t {
  CommLost = 1u << 0,
  Cliff = 1u << 1,
  Tilt = 1u << 2,
  BehaviorLost = 1u << 3,
  LowBattery = 1u << 4,
  SensorFault = 1u << 5,
  Restarted = 1u << 6,
  AppEstop = 1u << 7,
  DrivePowerOff = 1u << 8,
  ApiLost = 1u << 9,
};

// 初期値はすべて危険側。配線や初期化を忘れても、動く側には倒れない
struct Allow {
  bool forward{false}, backward{false}, rotate{false};
  double limit_mps{0.0};
};

struct SafetyInputs {
  Clock::time_point now;
  bool manual{false}, moving_mode{false};
  std::optional<Clock::time_point> drive_expires_at, behavior_beat_at;
  std::optional<double> range_front_left_m, range_front_right_m, range_rear_m;
  bool cliff_fl{true}, cliff_fr{true}, cliff_rl{true}, cliff_rr{true};
  double tilt_deg{0}, battery_v{0};
  bool drive_power{false}, sensors_ok{false};

  // ここから下は、設計書の判定に必要なために足した項目
  std::optional<Clock::time_point> tilt_measured_at;
  bool api_connected{false}, self_test_passed{false};
  bool wheels_ok{false};  // 車輪が回っていて、出力も書き込めている
  bool timing_ok{false};  // 制御ループが周期を守れている
  bool brake_ok{false};   // 短絡ブレーキが効いている
  // 左右とも止まっている。回っている間は確認で消せないだけで、新しい故障にはしない
  bool wheels_still{false};
  double limit_mps{0.0};  // 設定した速度の上限
  // 人の指令なしで動く。止める要求が届くことを、robot-api の心拍で確かめる
  bool autonomous{false};
  std::optional<Clock::time_point> api_beat_at;
};

enum CliffPosition : std::uint32_t {
  CliffFrontLeft = 1u << 0,
  CliffFrontRight = 1u << 1,
  CliffRearLeft = 1u << 2,
  CliffRearRight = 1u << 3,
};

struct SafetyOutput {
  Safety state{Safety::SafeStop};
  std::uint32_t reasons{Restarted};
  Allow allow;
  // 今、床を検出できない位置。人への案内にだけ使う。センサーを読めていなければ空
  std::optional<std::uint32_t> cliffs{};
};

constexpr std::uint32_t kEstopReasons = AppEstop | DrivePowerOff;

class SafetySupervisor {
 public:
  explicit SafetySupervisor(std::uint32_t restored);  // 印から戻した E_STOP の理由。なければ0
  SafetyOutput evaluate(const SafetyInputs& in);      // 20 msごとに1回
  void request_estop();                               // safety.sock から
  bool acknowledge(std::uint32_t reasons);            // SAFE_STOP の確認
  bool release();                                     // E_STOP の解除

  void report_self_test_failure();
  // 最後の evaluate の時点で、付いている E_STOP の理由をすべて解除できるか
  [[nodiscard]] bool releasable() const;
  // どの方向も許可しない、今の状態。自己診断が終わるまで使う
  [[nodiscard]] SafetyOutput stopped() const;

 private:
  using Since = std::optional<Clock::time_point>;

  void check_comm(const SafetyInputs& in);
  void check_cliff(const SafetyInputs& in);
  void check_tilt(const SafetyInputs& in);
  void check_behavior(const SafetyInputs& in);
  void check_api(const SafetyInputs& in);
  void check_sensors(const SafetyInputs& in);
  void check_drive_power(const SafetyInputs& in);
  void check_obstacles(const SafetyInputs& in);
  [[nodiscard]] Allow allow(const SafetyInputs& in) const;

  std::uint32_t latched_;       // Restarted | restored で始める
  std::uint32_t clearable_{0};  // 確認か解除で消せる理由
  Since manual_since_, tilted_since_, level_since_, beating_since_, healthy_since_, powered_since_,
      api_beating_since_;
  std::uint32_t cliffs_{0}, acknowledged_cliffs_{0};
  int power_low_count_{0};
  // 障害物で止めている向き。離れたと分かるまで許可しないため、止めた状態から始める
  bool front_blocked_{true}, rear_blocked_{true};
};

}  // namespace robot_base::core
