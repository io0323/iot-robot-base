#pragma once

#include <gtest/gtest.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <optional>
#include <vector>

#include "robot_base/core/control_loop.hpp"
#include "robot_base/hal/hal.hpp"

namespace robot_base::test {

using std::chrono::milliseconds;

// robot/deploy/robot.toml と同じ値
inline core::RobotConfig default_config() {
  return {0.070, 0.150, 1204, 0.30, 0.15, 1.00, 0.5, 1.0, 2.0, 1.43, 1.2, 6.0, 1500, 1500, 10.0};
}

class FakeHal : public hal::Hal {
 public:
  hal::FastInputs read() override { return inputs; }
  bool write_motors(const hal::MotorOutput& output) override {
    outputs.push_back(output);
    return write_ok;
  }
  bool toggle_heartbeat() override {
    ++heartbeats;
    return true;
  }

  hal::FastInputs inputs;
  std::vector<hal::MotorOutput> outputs;
  bool write_ok{true};
  int heartbeats{0};
};

// 1輪分の配線。gain が負なら、向きが逆につながっている
struct Wiring {
  double gain{1.0};
  std::optional<double> stuck;  // 指令に関係なく出続ける出力
  bool brake_works{true};

  [[nodiscard]] double output(double command, bool brake) const {
    return brake && brake_works ? 0.0 : stuck.value_or(command * gain);
  }
};

// 時刻を手で進める、平らな床の上の仮想のロボット
class Rig {
 public:
  explicit Rig(std::uint32_t restored = 0, const char* config_error = nullptr)
      : loop(hal, default_config(), config_error, restored) {
    hal.inputs = {in.now, 0, 0, false, false, false, false, true, true};
    in.overran = false;
    in.api_connected = true;
    in.slow.imu.accel_mps2 = {0.0, 0.0, 9.80665};
    in.slow.front_left = in.slow.front_right = in.slow.rear = {hal::Range::Kind::OutOfRange, 0.0};
    in.slow.battery_v = 7.8;
    in.slow.temp_c = 24.0;
    in.slow.humid_pct = 45.0;
  }

  core::LoopOutput tick(milliseconds step = milliseconds(20)) {
    in.now += step;
    const double dt_s = std::chrono::duration<double>(step).count();
    const hal::MotorOutput motors = hal.outputs.empty() ? hal::MotorOutput{} : hal.outputs.back();
    // coast_s を決めた試験だけ、モーターの電源が切れると惰性で回る
    const bool coasting = coast_s && !hal.inputs.drive_power;
    const double power = driver_enabled() && !coasting ? 1.0 : 0.0;
    const double settle_s = coasting ? *coast_s : 0.15;
    move(left_mps, left_m, power * left_wheel.output(motors.left, motors.brake), jammed, dt_s,
         settle_s);
    move(right_mps, right_m, power * right_wheel.output(motors.right, motors.brake), false, dt_s,
         settle_s);
    if (pushed_mps) {
      left_mps = right_mps = *pushed_mps;
      left_m += *pushed_mps * dt_s;
      right_m += *pushed_mps * dt_s;
    }
    if (sensors_alive) {
      hal.inputs.sampled_at = in.now;
      in.slow.imu_at = in.slow.ranges_at = in.slow.battery_at = in.slow.env_at = in.now;
      hal.inputs.encoder_left = edges(left_m);
      hal.inputs.encoder_right = edges(right_m);
    }
    if (beating) {
      in.command.beat_at = in.now;
    }
    if (api_beating) {
      in.api_beat_at = in.now;
    }
    if (commanding) {
      in.command.expires_at = in.now + milliseconds(300);
    }
    out = loop.tick(in);
    return out;
  }
  core::LoopOutput run(milliseconds duration) {
    for (milliseconds passed{0}; passed < duration; passed += milliseconds(20)) {
      tick();
    }
    return out;
  }
  core::RequestResult request(core::SafetyRequest::Kind kind, std::uint32_t reasons = 0) {
    in.request = {in.request.id + 1, kind, reasons, in.estops_requested};
    return tick().request_result;
  }
  // 自己診断、確認、操縦の開始まで進める
  void start_manual() {
    run(milliseconds(1200));
    EXPECT_TRUE(out.self_test_passed);
    EXPECT_EQ(request(core::SafetyRequest::Kind::Acknowledge, core::Restarted),
              core::RequestResult::Done);
    in.command.mode = core::Mode::Manual;
    commanding = true;
  }
  [[nodiscard]] double speed() const { return (left_mps + right_mps) / 2.0; }

  FakeHal hal;
  core::LoopInputs in{
      core::Clock::time_point(std::chrono::seconds(100)), {}, false, 0, {}, {}, true, {}};
  core::ControlLoop loop;
  core::LoopOutput out;
  bool sensors_alive{true}, beating{true}, api_beating{true}, commanding{false}, jammed{false};
  double left_mps{0}, right_mps{0}, left_m{0}, right_m{0};
  Wiring left_wheel, right_wheel;
  std::optional<double> pushed_mps;  // 人が押している速さ
  std::optional<double> coast_s;     // 惰性で遅くなる時定数

 private:
  // 監視回路。心拍が途切れると、モータードライバーを止める
  bool driver_enabled() {
    if (hal.heartbeats != seen_beats_) {
      seen_beats_ = hal.heartbeats;
      last_beat_at_ = in.now;
    }
    return last_beat_at_ && in.now - *last_beat_at_ <= milliseconds(200);
  }
  static std::int64_t edges(double travel_m) {
    return std::llround(travel_m * 1204 / (3.14159265358979 * 0.070));
  }
  static void move(double& speed, double& travel, double output, bool jam, double dt_s,
                   double settle_s) {
    speed = jam ? 0.0 : speed + (output * 0.7 - speed) * (1.0 - std::exp(-dt_s / settle_s));
    travel += speed * dt_s;
  }

  int seen_beats_{0};
  std::optional<core::Clock::time_point> last_beat_at_;
};

}  // namespace robot_base::test
