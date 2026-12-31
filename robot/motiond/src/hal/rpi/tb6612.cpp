#include "robot_base/hal/rpi/tb6612.hpp"

#include <cmath>
#include <utility>

namespace robot_base::hal::rpi {

// TB6612FNG の真理値表（STBY が High のとき）
//   IN1 と IN2 が High：短絡ブレーキ。PWM の値によらない
//   片方だけ High：PWM が High の間だけ回し、Low の間は短絡ブレーキ
//   IN1 と IN2 が Low で PWM が High：空回り。PWM が Low の組は表にないので、走行には使わない
// 空回りは、心拍を止めて STBY を Low にしたときだけ使う
Tb6612::Tb6612(std::unique_ptr<Pwm> pwm, std::unique_ptr<Outputs> direction,
               const RpiConfig& config)
    : pwm_(std::move(pwm)),
      direction_(std::move(direction)),
      inverted_{config.motor_left_inverted, config.motor_right_inverted} {}

Tb6612::~Tb6612() {
  stop();
  const std::array<bool, 4> low{};
  static_cast<void>(direction_->set(low.data(), low.size()));
}

bool Tb6612::stop() {
  // 片方が失敗しても、もう片方は必ず 0 にする
  const bool left = pwm_->set_duty(0, 0.0);
  const bool right = pwm_->set_duty(1, 0.0);
  return left && right;
}

Tb6612::Direction Tb6612::direction_of(double output, bool inverted, Direction current) {
  if (output == 0.0) {
    // 0 の前後で、方向を切り替え続けない
    return current.in1 != current.in2 ? current : Direction{true, false};
  }
  const bool forward = (output > 0.0) != inverted;
  return {forward, !forward};
}

bool Tb6612::write(const MotorOutput& output) {
  const std::array<double, 2> wanted{output.left, output.right};
  std::array<double, 2> duty{};
  std::array<Direction, 2> next{};
  bool valid = true;
  for (std::size_t side = 0; side < wanted.size(); ++side) {
    // 範囲の外の値は、丸めずに断って止める
    valid = valid && std::abs(wanted[side]) <= 1.0;
  }
  for (std::size_t side = 0; side < wanted.size(); ++side) {
    const bool brake = output.brake || !valid;
    next[side] =
        brake ? Direction{true, true} : direction_of(wanted[side], inverted_[side], current_[side]);
    duty[side] = brake ? 0.0 : std::abs(wanted[side]);
  }

  bool ok = true;
  if (!known_ || next[0] != current_[0] || next[1] != current_[1]) {
    // 変わる側だけを、方向を変える前に 0 にする
    for (std::size_t side = 0; side < next.size(); ++side) {
      if (!known_ || next[side] != current_[side]) {
        ok = pwm_->set_duty(side, 0.0) && ok;
      }
    }
    const std::array<bool, 4> levels{next[0].in1, next[0].in2, next[1].in1, next[1].in2};
    ok = ok && direction_->set(levels.data(), levels.size());
  }
  for (std::size_t side = 0; ok && side < duty.size(); ++side) {
    ok = pwm_->set_duty(side, duty[side]);
  }
  known_ = ok;
  if (ok) {
    current_ = next;
  } else {
    stop();
  }
  return ok && valid;
}

}  // namespace robot_base::hal::rpi
