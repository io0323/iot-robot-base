#pragma once

#include <vector>

#include "robot_base/hal/hal.hpp"

namespace robot_base::test {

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

}  // namespace robot_base::test
