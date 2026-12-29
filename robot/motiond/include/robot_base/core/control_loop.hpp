#pragma once

#include <cstdint>

#include "robot_base/core/safety.hpp"
#include "robot_base/core/safety_latch.hpp"
#include "robot_base/hal/hal.hpp"

namespace robot_base::core {

struct LoopOutput {
  SafetyOutput safety;
  // ここまでの番号の緊急停止を反映した
  std::uint32_t estops_applied{0};
  bool output_ok{false};
  std::uint64_t cycles{0};
};

// 20 msごとの処理。P1 ではモーターの出力を常に0とし、監視回路への心拍も出さない
class ControlLoop {
 public:
  explicit ControlLoop(hal::Hal& hal) : hal_(hal) {}

  LoopOutput tick(std::uint32_t estops_requested);

 private:
  hal::Hal& hal_;
  SafetyLatch safety_;
  LoopOutput output_;
};

}  // namespace robot_base::core
