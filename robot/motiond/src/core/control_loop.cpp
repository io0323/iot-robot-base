#include "robot_base/core/control_loop.hpp"

#include <algorithm>
#include <cmath>
#include <iterator>
#include <limits>

#include "robot_base/core/constants.hpp"

namespace robot_base::core {
namespace {

using Seconds = std::chrono::duration<double>;
using std::chrono::milliseconds;

constexpr milliseconds kPeriod{constants::control_loop::kPeriodMs};
constexpr double kDegPerRad = 57.29577951308232;

bool is_moving(Mode mode) {
  return mode == Mode::Manual || mode == Mode::Patrol || mode == Mode::Action;
}

std::optional<double> distance(const hal::Range& range) {
  switch (range.kind) {
    case hal::Range::Kind::Measured:
      return range.distance_m;
    case hal::Range::Kind::OutOfRange:
      return std::numeric_limits<double>::infinity();
    case hal::Range::Kind::Fault:
      break;
  }
  return std::nullopt;
}

std::optional<std::uint32_t> cliffs(const hal::FastInputs& fast, Clock::time_point now) {
  if (!fast.sampled_at || now - *fast.sampled_at > milliseconds(constants::safety::kImuStaleMs)) {
    return std::nullopt;
  }
  return (fast.cliff_fl ? CliffFrontLeft : 0u) | (fast.cliff_fr ? CliffFrontRight : 0u) |
         (fast.cliff_rl ? CliffRearLeft : 0u) | (fast.cliff_rr ? CliffRearRight : 0u);
}

}  // namespace

ControlLoop::ControlLoop(hal::Hal& hal, const RobotConfig& config, const char* config_error,
                         std::uint32_t restored)
    : hal_(hal),
      config_(config),
      safety_(restored),
      self_test_(config_error),
      diff_drive_(config.track_m),
      shaper_(config),
      left_(config),
      right_(config),
      left_speed_(config),
      right_speed_(config) {
  output_.safety = safety_.stopped();
}

LoopOutput ControlLoop::tick(const LoopInputs& in) {
  const hal::FastInputs fast = hal_.read();
  // 止まっていた時間が長いとき、その分をまとめて加速しない
  const double dt_s = last_tick_ ? std::clamp(Seconds(in.now - *last_tick_).count(), 0.0,
                                              2.0 * Seconds(kPeriod).count())
                                 : 0.0;
  const auto interval = last_tick_ ? in.now - *last_tick_ : Clock::duration{0};
  const bool in_time = timing_ok(in);
  last_tick_ = in.now;

  if (in.estops_requested != output_.estops_applied) {
    safety_.request_estop();
  }
  handle_requests(in);

  hal::MotorOutput motors;  // 初期値は短絡ブレーキ
  if (self_test_.passed()) {
    measure(fast, in);
    SafetyInputs inputs = safety_inputs(fast, in);
    inputs.timing_ok = in_time;
    if (!in_time && !output_.brake_failed) {
      output_.faulty_part = "timing";
    }
    const bool faulty = (output_.safety.reasons & SensorFault) != 0;
    output_.safety = safety_.evaluate(inputs);
    if (!faulty && (output_.safety.reasons & SensorFault) != 0) {
      output_.fault_interval = interval;
    }
    motors = drive(in, dt_s);
  } else {
    self_test_.update(fast, in.slow, in.now);
    if (self_test_.failure() != nullptr) {
      safety_.report_self_test_failure();
    }
    output_.safety = safety_.stopped();
  }

  output_.safety.cliffs = cliffs(fast, in.now);
  output_.output_ok = write(motors);
  // 監視回路への心拍は、ここでだけ反転する
  if (output_.output_ok && self_test_.passed() && !output_.brake_failed) {
    output_.output_ok = hal_.toggle_heartbeat();
  }
  output_.estops_applied = in.estops_requested;
  output_.releasable = safety_.releasable();
  output_.self_test_passed = self_test_.passed();
  output_.self_test_failure = self_test_.failure();
  ++output_.cycles;
  return output_;
}

bool ControlLoop::timing_ok(const LoopInputs& in) {
  overruns_ = in.overran ? overruns_ + 1 : 0;
  const auto limit = constants::control_loop::kMaxConsecutiveOverruns;
  overruns_ = std::min(overruns_, static_cast<int>(limit));
  // 1周だけでも5周分より長く止まっていたら、監視回路が駆動を切っている。
  // 黙って走り出さないように、同じ故障として扱う
  const bool frozen = last_tick_ && in.now - *last_tick_ > kPeriod * (limit + 1);
  return overruns_ < limit && !frozen;
}

void ControlLoop::handle_requests(const LoopInputs& in) {
  const SafetyRequest& request = in.request;
  if (request.id == output_.request_handled) {
    return;
  }
  output_.request_handled = request.id;
  if (request.kind == SafetyRequest::Kind::Acknowledge) {
    output_.request_result =
        safety_.acknowledge(request.reasons) ? RequestResult::Done : RequestResult::ReasonRemains;
    return;
  }
  if (safety_.stopped().state != Safety::EStop) {
    output_.request_result = RequestResult::InvalidState;
  } else if (request.estops_seen != in.estops_requested || !safety_.release()) {
    output_.request_result = RequestResult::ReasonRemains;
  } else {
    output_.request_result = RequestResult::Done;
  }
}

void ControlLoop::measure(const hal::FastInputs& fast, const LoopInputs& in) {
  if (fast.sampled_at) {
    left_speed_.update(fast.encoder_left, *fast.sampled_at);
    right_speed_.update(fast.encoder_right, *fast.sampled_at);
  }
  output_.speed_mps = (left_speed_.average_mps() + right_speed_.average_mps()) / 2.0;

  const auto& imu_at = in.slow.imu_at;
  if (imu_at && imu_at != last_imu_at_) {
    if (!first_imu_at_) {
      first_imu_at_ = imu_at;
    }
    const double elapsed_s = Seconds(*imu_at - *first_imu_at_).count();
    for (std::size_t axis = 0; axis < integral_.size(); ++axis) {
      integral_[axis] =
          in.slow.imu.angle_integral_rad[axis] - self_test_.gyro_bias_rps()[axis] * elapsed_s;
    }
    if (last_imu_at_) {
      tilt_.update(in.slow.imu.accel_mps2, integral_);
    } else {
      tilt_.reset(in.slow.imu.accel_mps2, integral_);
    }
    last_imu_at_ = imu_at;
    output_.yaw_deg = std::remainder(integral_[2] * kDegPerRad, 360.0);
  }
  if (in.slow.battery_v && in.slow.battery_at) {
    battery_.update(*in.slow.battery_v, *in.slow.battery_at);
  }
}

SafetyInputs ControlLoop::safety_inputs(const hal::FastInputs& fast, const LoopInputs& in) {
  SafetyInputs inputs;
  inputs.now = in.now;
  inputs.manual = in.command.mode == Mode::Manual;
  inputs.moving_mode = is_moving(in.command.mode);
  inputs.drive_expires_at = in.command.expires_at;
  inputs.behavior_beat_at = in.command.beat_at;
  inputs.range_front_left_m = distance(in.slow.front_left);
  inputs.range_front_right_m = distance(in.slow.front_right);
  inputs.range_rear_m = distance(in.slow.rear);
  inputs.cliff_fl = fast.cliff_fl;
  inputs.cliff_fr = fast.cliff_fr;
  inputs.cliff_rl = fast.cliff_rl;
  inputs.cliff_rr = fast.cliff_rr;
  inputs.tilt_deg = tilt_.tilt_deg();
  inputs.tilt_measured_at = in.slow.imu_at;
  inputs.battery_v = battery_.volts();
  inputs.drive_power = fast.drive_power;
  const char* broken = broken_sensor(fast, in.slow, in.now);
  inputs.sensors_ok = broken == nullptr;
  inputs.api_connected = in.api_connected;
  inputs.api_beat_at = in.api_beat_at;
  inputs.autonomous = in.command.mode == Mode::Patrol || in.command.mode == Mode::Action;
  inputs.self_test_passed = true;
  // 書き込みに失敗した後も、直っただけでは走り出さない
  inputs.wheels_ok = wheels_ok(in) && output_.output_ok;
  const auto speeds = wheel_speeds(fast, in);
  // モーターの電源が切れている間は、正常なブレーキも効かない。戻ってから数え直す。
  // 読めない線も同じ値になるので、読めたときだけ「切れている」とみなす
  const bool power_cut = cliffs(fast, in.now) && !fast.drive_power;
  const bool braking = written_.brake && !power_cut;
  const bool left_failed = left_brake_.update(braking, speeds[0], in.now);
  const bool right_failed = right_brake_.update(braking, speeds[1], in.now);
  // 方向と PWM の端子では止められないので、別の線の STBY を監視回路に切らせる
  output_.brake_failed |= left_failed || right_failed;
  inputs.brake_ok = !output_.brake_failed;
  inputs.wheels_still =
      std::all_of(speeds.begin(), speeds.end(), [](const std::optional<double>& speed_mps) {
        return speed_mps && std::abs(*speed_mps) < constants::safety::kWheelStoppedMps;
      });
  if (output_.brake_failed) {
    output_.faulty_part = "brake";
  } else if (broken != nullptr) {
    output_.faulty_part = broken;
  } else if (!inputs.wheels_ok) {
    output_.faulty_part = output_.output_ok ? "wheel" : "output";
  }
  inputs.limit_mps = config_.forward_mps;
  return inputs;
}

std::array<std::optional<double>, 2> ControlLoop::wheel_speeds(const hal::FastInputs& fast,
                                                               const LoopInputs& in) const {
  // 壊れたエンコーダーの数は変わらないので、止まったように見える
  if (!fast.encoder_ok || !fast.sampled_at ||
      in.now - *fast.sampled_at > milliseconds(constants::safety::kImuStaleMs)) {
    return {};
  }
  return {left_speed_.latest_mps(), right_speed_.latest_mps()};
}

bool ControlLoop::wheels_ok(const LoopInputs& in) {
  // 平均では止まったことに気づくのが遅れるため、最新の1周の速度で調べる
  const double left_mps = left_speed_.latest_mps();
  const double right_mps = right_speed_.latest_mps();
  const bool moving = is_moving(in.command.mode) && !waiting_;
  // どれかで故障と分かっても、残りの時間も数え続ける
  const bool faults[] = {
      left_stall_.update(written_.left, left_mps, in.now),
      right_stall_.update(written_.right, right_mps, in.now),
      left_guard_.update({moving, written_.brake, written_.left, targets_.left_mps, left_mps},
                         in.now),
      right_guard_.update({moving, written_.brake, written_.right, targets_.right_mps, right_mps},
                          in.now)};
  return std::none_of(std::begin(faults), std::end(faults), [](bool fault) { return fault; });
}

bool ControlLoop::waiting(const LoopInputs& in) {
  // 確認の後、前から続くモードのままなら、動かないモードと同じに扱う。
  // 制御に戻すと、故障した車輪が確認だけで回り出しうる
  const bool idle = !is_moving(in.command.mode) || (blocked_ && output_.safety.state == Safety::Ok);
  const bool late = lasted(idle_since_, idle, in.now, constants::safety::kWheelStopWaitMs);
  const auto still = [](double target_mps, const WheelSpeedMeter& meter) {
    return target_mps == 0.0 && std::abs(meter.average_mps()) < constants::safety::kStallSpeedMps;
  };
  const bool stopped =
      still(targets_.left_mps, left_speed_) && still(targets_.right_mps, right_speed_);
  // 一度止まったら、手で押されても制御に戻らない
  waiting_ = idle && (waiting_ || late || stopped);
  return waiting_;
}

hal::MotorOutput ControlLoop::drive(const LoopInputs& in, double dt_s) {
  const SafetyOutput& safety = output_.safety;
  if (safety.state != Safety::Ok) {
    blocked_ = true;
  } else if (!is_moving(in.command.mode)) {
    blocked_ = false;
  }
  // 車輪か計測を信用できないときに速度制御を続けると、向きが逆なら全開で回り続ける
  const bool brake_now = safety.state == Safety::EStop ||
                         (safety.reasons & (Cliff | DrivePowerOff | SensorFault)) != 0;
  if (waiting(in) || brake_now) {
    targets_ = {};
    shaper_.reset();
    left_.reset();
    right_.reset();
    return {};
  }
  const bool valid = in.command.expires_at && in.now < *in.command.expires_at;
  const Twist target =
      valid && !blocked_ && is_moving(in.command.mode) ? in.command.twist : Twist{};
  const auto left_m = distance(in.slow.front_left);
  const auto right_m = distance(in.slow.front_right);
  const double front_m = std::min(left_m.value_or(0.0), right_m.value_or(0.0));
  targets_ = diff_drive_.to_wheels(shaper_.update(target, safety, front_m, dt_s));
  hal::MotorOutput motors;
  motors.brake = false;
  motors.left = left_.update(targets_.left_mps, left_speed_.average_mps(), dt_s);
  motors.right = right_.update(targets_.right_mps, right_speed_.average_mps(), dt_s);
  return motors;
}

bool ControlLoop::write(const hal::MotorOutput& output) {
  written_ = output;
  return hal_.write_motors(output);
}

bool ControlLoop::brake_to_stop() {
  const hal::FastInputs fast = hal_.read();
  if (fast.sampled_at) {
    left_speed_.update(fast.encoder_left, *fast.sampled_at);
    right_speed_.update(fast.encoder_right, *fast.sampled_at);
  }
  // 短絡ブレーキにはドライバーが有効である必要があるため、止まるまで心拍を続ける。
  // ブレーキが効かないと分かった後は、有効に戻すと回り出す
  if (write(hal::MotorOutput{}) && self_test_.passed() && !output_.brake_failed) {
    static_cast<void>(hal_.toggle_heartbeat());
  }
  const auto still = [](const WheelSpeedMeter& meter) {
    return std::abs(meter.average_mps()) < constants::safety::kStallSpeedMps;
  };
  return still(left_speed_) && still(right_speed_);
}

}  // namespace robot_base::core
