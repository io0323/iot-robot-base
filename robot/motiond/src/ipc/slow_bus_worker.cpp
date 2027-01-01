#include "robot_base/ipc/slow_bus_worker.hpp"

namespace robot_base::ipc {

void SlowBusWorker::step(double dt_s) {
  const hal::SlowReadings readings = bus_.read_slow();
  shared_.readings.set(readings);
  if ((readings.failed_parts & hal::kServoDriverFailed) != 0) {
    // 部品が初期値に戻ると、書き込みに失敗しないまま信号だけが止まる
    head_.drop();
  }

  const core::SafetyOutput safety = shared_.loop.get().safety;
  const bool powered = (safety.reasons & core::DrivePowerOff) == 0;
  const bool keep = safety.state == core::Safety::Ok && powered && !head_.lost();
  std::optional<core::HeadTarget> target;
  shared_.head_target.update([&](std::optional<core::HeadTarget>& latest) {
    if (!keep) {
      // 確認の後に、停止する前の目標へ動き出さない
      latest.reset();
    }
    target = latest;
  });
  const auto output = head_.step(target, powered, dt_s);
  if (output != core::HeadMover::Output::None) {
    const bool written = output == core::HeadMover::Output::Release
                             ? bus_.release_servo()
                             : bus_.write_servo(head_.pan_deg(), head_.tilt_deg());
    head_.written(written);
    shared_.servo_ok = written;
  }
  shared_.head.set(head_.known() ? HeadPosition{head_.pan_deg(), head_.tilt_deg()}
                                 : HeadPosition{});
}

}  // namespace robot_base::ipc
