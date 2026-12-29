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
};

struct SafetyOutput {
  Safety state{Safety::SafeStop};
  std::uint32_t reasons{Restarted};
  Allow allow;
};

// P2 で実装する。P1 では宣言だけを置き、代わりに SafetyLatch を使う
class SafetySupervisor {
 public:
  SafetyOutput evaluate(const SafetyInputs& in);  // 20 msごとに1回
  void request_estop();                           // safety.sock から
  bool acknowledge(std::uint32_t reasons);        // SAFE_STOP の確認
  bool release();                                 // E_STOP の解除

 private:
  std::uint32_t latched_{Restarted};
};

}  // namespace robot_base::core
