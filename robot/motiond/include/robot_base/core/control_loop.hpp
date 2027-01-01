#pragma once

#include <array>
#include <cstdint>
#include <optional>

#include "robot_base/core/commands.hpp"
#include "robot_base/core/motion.hpp"
#include "robot_base/core/robot_config.hpp"
#include "robot_base/core/safety.hpp"
#include "robot_base/core/self_test.hpp"
#include "robot_base/hal/hal.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::core {

struct LoopInputs {
  Clock::time_point now;
  BehaviorCommand command;
  bool api_connected{false};
  std::uint32_t estops_requested{0};
  SafetyRequest request;
  hal::SlowReadings slow;
  // 1つ前の周が、周期までに終わらなかった
  bool overran{true};
  std::optional<Clock::time_point> api_beat_at;
};

enum class RequestResult { Done, InvalidState, ReasonRemains };

struct LoopOutput {
  SafetyOutput safety;
  // ここまでの番号の緊急停止を反映し、止める出力を書き込んだ
  std::uint32_t estops_applied{0};
  std::uint32_t request_handled{0};
  RequestResult request_result{RequestResult::Done};
  bool releasable{false};
  bool output_ok{false};
  bool self_test_passed{false};
  const char* self_test_failure{nullptr};
  // SensorFault の条件が最後に成立したときの、部品の名前。記録に使う
  const char* faulty_part{nullptr};
  // 短絡ブレーキが効かず、心拍を止めた。再起動するまで戻さない
  bool brake_failed{false};
  // SensorFault になった周の、前の周からの間隔。周期の超過が原因かを、後で確かめるための記録
  Clock::duration fault_interval{0};
  std::optional<double> speed_mps, yaw_deg;
  std::uint64_t cycles{0};
};

// 20 msごとの処理の順番
class ControlLoop {
 public:
  // config_error は、設定の誤った項目の名前。restored は、印から戻した E_STOP の理由
  ControlLoop(hal::Hal& hal, const RobotConfig& config, const char* config_error,
              std::uint32_t restored);

  LoopOutput tick(const LoopInputs& in);
  // 終了時に、周期ごとに呼ぶ。短絡ブレーキをかけ、車輪が止まっていれば true
  bool brake_to_stop();

 private:
  void handle_requests(const LoopInputs& in);
  void measure(const hal::FastInputs& fast, const LoopInputs& in);
  [[nodiscard]] SafetyInputs safety_inputs(const hal::FastInputs& fast, const LoopInputs& in);
  [[nodiscard]] bool timing_ok(const LoopInputs& in);
  [[nodiscard]] bool wheels_ok(const LoopInputs& in);
  // 左右の車輪の最新の速度。読めていなければ空
  [[nodiscard]] std::array<std::optional<double>, 2> wheel_speeds(const hal::FastInputs& fast,
                                                                  const LoopInputs& in) const;
  // 走行を許す状態でなく、減速も終わった
  [[nodiscard]] bool waiting(const LoopInputs& in);
  hal::MotorOutput drive(const LoopInputs& in, double dt_s);
  bool write(const hal::MotorOutput& output);

  hal::Hal& hal_;
  RobotConfig config_;
  SafetySupervisor safety_;
  SelfTest self_test_;
  DiffDrive diff_drive_;
  VelocityShaper shaper_;
  WheelController left_, right_;
  WheelSpeedMeter left_speed_, right_speed_;
  StallDetector left_stall_, right_stall_;
  WheelGuard left_guard_, right_guard_;
  BrakeGuard left_brake_, right_brake_;
  TiltEstimator tilt_;
  BatteryAverage battery_;

  LoopOutput output_;
  hal::MotorOutput written_;
  WheelSpeeds targets_;
  std::optional<Clock::time_point> idle_since_;
  bool waiting_{false};
  std::optional<Clock::time_point> last_tick_, last_imu_at_, first_imu_at_;
  std::array<double, 3> integral_{};
  int overruns_{0};
  // 停止した後は、動かないモードに一度戻るまで指令を使わない
  bool blocked_{true};
};

}  // namespace robot_base::core
