#include "robot_base/core/control_loop.hpp"

namespace robot_base::core {

LoopOutput ControlLoop::tick(std::uint32_t estops_requested) {
  static_cast<void>(hal_.read());
  if (estops_requested != output_.estops_applied) {
    safety_.request_estop();
  }
  output_.output_ok = hal_.write_motors(hal::MotorOutput{});
  // 出力を止めた後に、反映済みとして知らせる
  output_.estops_applied = estops_requested;
  output_.safety = safety_.output();
  ++output_.cycles;
  return output_;
}

}  // namespace robot_base::core
