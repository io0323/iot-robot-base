#include "robot_base/core/head_mover.hpp"

#include <algorithm>

#include "robot_base/core/constants.hpp"

namespace robot_base::core {
namespace {

constexpr double kSettleS = static_cast<double>(constants::head::kSettleMs) / 1000.0;
// 1回の失敗で角度を捨てない。20 ms ごとの書き込みで、0.1 秒続いたら部品が外れたとみなす
constexpr int kMaxFailures = 5;

}  // namespace

HeadMover::Output HeadMover::step(const std::optional<HeadTarget>& target, bool powered,
                                  double dt_s) {
  if (!powered) {
    // 電源が切れている間に、手で動かされることがある
    drop();
  }
  if (!released_) {
    return Output::Release;
  }
  if (state_ == State::Unknown) {
    if (!powered || !target) {
      return Output::None;
    }
    state_ = State::Settling;
    pan_deg_ = tilt_deg_ = settled_s_ = 0.0;
    return Output::Write;
  }
  if (write_again_) {
    return Output::Write;
  }
  if (state_ == State::Settling) {
    settled_s_ += dt_s;
    if (settled_s_ < kSettleS) {
      return Output::None;
    }
    state_ = State::Known;
  }
  if (!target || (target->pan_deg == pan_deg_ && target->tilt_deg == tilt_deg_)) {
    return Output::None;
  }
  const double limit = target->max_dps * dt_s;
  pan_deg_ += std::clamp(target->pan_deg - pan_deg_, -limit, limit);
  tilt_deg_ += std::clamp(target->tilt_deg - tilt_deg_, -limit, limit);
  return Output::Write;
}

void HeadMover::written(bool ok) {
  if (state_ == State::Unknown) {
    released_ = ok;
    return;
  }
  write_again_ = !ok;
  failures_ = ok ? 0 : failures_ + 1;
  if (failures_ >= kMaxFailures) {
    drop();
  }
}

void HeadMover::drop() {
  if (state_ != State::Unknown) {
    state_ = State::Unknown;
    released_ = write_again_ = false;
    failures_ = 0;
  }
}

}  // namespace robot_base::core
