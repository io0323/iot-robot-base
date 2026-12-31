#include <gtest/gtest.h>

#include <algorithm>
#include <cmath>
#include <string>
#include <vector>

#include "fake_hal.hpp"
#include "robot_base/core/control_loop.hpp"

namespace robot_base {
namespace {

using core::Mode;
using core::RequestResult;
using core::Safety;
using test::milliseconds;
using test::Rig;
using Kind = core::SafetyRequest::Kind;

double fastest(const Rig& rig) { return std::max(std::abs(rig.left_mps), std::abs(rig.right_mps)); }

// 故障になるまでの時間。ならなければ limit を返す
milliseconds until_fault(Rig& rig, milliseconds limit) {
  milliseconds passed{0};
  while (passed < limit && rig.out.safety.reasons == 0) {
    rig.tick();
    passed += milliseconds(20);
  }
  return passed;
}

void expect_stopped_until_a_new_start(Rig& rig) {
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_STREQ(rig.out.faulty_part, "wheel");
  EXPECT_TRUE(rig.hal.outputs.back().brake);
  rig.run(milliseconds(1500));
  EXPECT_LT(fastest(rig), 0.001);
  // 確認しただけでは、前から続くモードの指令で動き出さない
  const double left_m = rig.left_m;
  const double right_m = rig.right_m;
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::Done);
  rig.run(milliseconds(1000));
  EXPECT_NEAR(rig.left_m, left_m, 0.001);
  EXPECT_NEAR(rig.right_m, right_m, 0.001);
}

struct WiringCase {
  const char* name;
  double left_gain, right_gain;
};

class ReversedWheelTest : public ::testing::TestWithParam<WiringCase> {};

TEST_P(ReversedWheelTest, IsAFaultAndStops) {
  Rig rig;
  rig.start_manual();
  rig.left_wheel.gain = GetParam().left_gain;
  rig.right_wheel.gain = GetParam().right_gain;
  rig.in.command.twist = {0.3, 0.0};
  EXPECT_LE(until_fault(rig, milliseconds(3000)), milliseconds(600));
  expect_stopped_until_a_new_start(rig);
}

INSTANTIATE_TEST_SUITE_P(Wiring, ReversedWheelTest,
                         ::testing::Values(WiringCase{"both", -1.0, -1.0},
                                           WiringCase{"left", -1.0, 1.0},
                                           WiringCase{"right", 1.0, -1.0}),
                         [](const auto& test_case) { return std::string(test_case.param.name); });

TEST(WheelGuard, AWheelThatKeepsTurningWithoutATargetIsAFault) {
  Rig rig;
  rig.start_manual();
  rig.run(milliseconds(500));
  rig.right_wheel.stuck = 0.15;
  const milliseconds passed = until_fault(rig, milliseconds(3000));
  // 目標が 0 になってから1秒は待つ
  EXPECT_GE(passed, milliseconds(600));
  EXPECT_LE(passed, milliseconds(800));
  expect_stopped_until_a_new_start(rig);
}

TEST(WheelGuard, AWheelAtFullPowerIsAFault) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.run(milliseconds(1500));
  ASSERT_EQ(rig.out.safety.reasons, 0u);
  rig.left_wheel.stuck = 1.0;
  EXPECT_LE(until_fault(rig, milliseconds(3000)), milliseconds(500));
  expect_stopped_until_a_new_start(rig);
}

TEST(WheelGuard, OrdinaryDrivingIsNotAFault) {
  const std::vector<core::Twist> moves = {{0.5, 0.0},  {0.0, 0.0},   {0.5, 0.0},  {-0.15, 0.0},
                                          {0.5, 0.0},  {0.0, 1.5},   {0.0, -1.5}, {0.5, 1.5},
                                          {0.5, -1.5}, {-0.15, 1.5}, {0.0, 0.0},  {0.075, 1.0}};
  // 床や電池で、同じ出力でも速さが変わる
  for (const double gain : {0.8, 1.0, 1.2}) {
    for (const int hold_ms : {200, 400, 1500}) {
      Rig rig;
      rig.left_wheel.gain = rig.right_wheel.gain = gain;
      rig.start_manual();
      for (const core::Twist& twist : moves) {
        rig.in.command.twist = twist;
        rig.run(milliseconds(hold_ms));
        ASSERT_EQ(rig.out.safety.reasons, 0u)
            << gain << " " << hold_ms << " " << twist.linear_mps << " " << twist.angular_rps;
      }
    }
  }
}

TEST(WheelGuard, EmergencyDecelerationIsNotAFault) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.5, 0.0};
  rig.run(milliseconds(2000));
  rig.commanding = false;
  rig.run(milliseconds(3000));
  EXPECT_EQ(rig.out.safety.reasons, core::CommLost);
}

TEST(WheelGuard, WaitingBrakesAndDoesNotPushBack) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.run(milliseconds(1000));
  rig.in.command.mode = Mode::Idle;
  rig.tick();
  EXPECT_FALSE(rig.hal.outputs.back().brake);  // 先に減速する
  rig.run(milliseconds(1000));
  EXPECT_TRUE(rig.hal.outputs.back().brake);
  const std::size_t before = rig.hal.outputs.size();
  for (const double push : {0.3, -0.6}) {
    rig.pushed_mps = push;
    rig.run(milliseconds(1500));
  }
  for (std::size_t i = before; i < rig.hal.outputs.size(); ++i) {
    ASSERT_TRUE(rig.hal.outputs[i].brake);
  }
  EXPECT_EQ(rig.out.safety.state, Safety::Ok);
  // 押されていた分を、次の操縦で取り返さない
  rig.pushed_mps.reset();
  rig.left_mps = rig.right_mps = 0.0;
  rig.run(milliseconds(100));
  rig.in.command.twist = {};
  rig.in.command.mode = Mode::Manual;
  rig.run(milliseconds(500));
  EXPECT_LT(fastest(rig), 0.001);
}

TEST(WheelGuard, WaitingBrakesWithinASecondEvenIfAWheelKeepsTurning) {
  Rig rig;
  rig.start_manual();
  rig.run(milliseconds(100));
  rig.in.command.mode = Mode::Idle;
  rig.right_wheel.stuck = 0.15;
  rig.pushed_mps = 0.1;
  rig.tick();
  rig.run(milliseconds(1000));
  EXPECT_TRUE(rig.hal.outputs.back().brake);
}

TEST(WheelGuard, ASensorFaultBrakesInTheSameCycle) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.run(milliseconds(1000));
  rig.in.slow.rear = {hal::Range::Kind::Fault, 0.0};
  rig.tick();
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_TRUE(rig.hal.outputs.back().brake);
}

}  // namespace
}  // namespace robot_base
