#pragma once

#include "robot_base/core/head_mover.hpp"
#include "robot_base/hal/slow_bus.hpp"
#include "robot_base/ipc/shared_state.hpp"

namespace robot_base::ipc {

// I2C のスレッドの1周。計測値を渡し、首を動かす
class SlowBusWorker {
 public:
  SlowBusWorker(hal::SlowBus& bus, SharedState& shared) : bus_(bus), shared_(shared) {}
  void step(double dt_s);

 private:
  hal::SlowBus& bus_;
  SharedState& shared_;
  core::HeadMover head_;
};

}  // namespace robot_base::ipc
