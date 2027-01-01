#include <gtest/gtest.h>

#include <algorithm>
#include <cmath>
#include <string>

#include "fake_hal.hpp"
#include "robot_base/core/control_loop.hpp"

namespace robot_base {
namespace {

using core::Mode;
using core::RequestResult;
using core::Safety;
using test::milliseconds;
using test::Rig;
using test::Wiring;
using Kind = core::SafetyRequest::Kind;

constexpr Wiring kBroken{1.0, 1.0, false};  // 全開のまま、短絡ブレーキも効かない

void drive(Rig& rig, double linear_mps) {
  rig.start_manual();
  rig.in.command.twist = {linear_mps, 0.0};
  rig.run(milliseconds(1500));
  ASSERT_EQ(rig.out.safety.reasons, 0u);
}

// 心拍が止まるまでの時間。止まらなければ limit を返す
milliseconds until_silent(Rig& rig, milliseconds limit) {
  milliseconds passed{0};
  for (int before = -1; passed < limit && rig.hal.heartbeats != before;) {
    before = rig.hal.heartbeats;
    rig.tick();
    passed += milliseconds(20);
  }
  return passed;
}

void expect_beating(Rig& rig, milliseconds duration) {
  for (milliseconds passed{0}; passed < duration; passed += milliseconds(20)) {
    const int before = rig.hal.heartbeats;
    rig.tick();
    ASSERT_EQ(rig.hal.heartbeats, before + 1) << passed.count() << " ms";
  }
}

struct BrokenCase {
  const char* name;
  bool left, right;
};

class BrokenBrakeTest : public ::testing::TestWithParam<BrokenCase> {
 protected:
  void break_wheels() {
    if (GetParam().left) {
      rig.left_wheel = kBroken;
    }
    if (GetParam().right) {
      rig.right_wheel = kBroken;
    }
  }
  void fail() {
    drive(rig, 0.3);
    break_wheels();
    while (!rig.hal.outputs.back().brake) {
      rig.tick();
    }
    until_silent(rig, milliseconds(3000));
  }

  Rig rig;
};

TEST_P(BrokenBrakeTest, StopsTheHeartbeatAfterOneSecond) {
  drive(rig, 0.3);
  break_wheels();
  for (int i = 0; i < 100 && !rig.hal.outputs.back().brake; ++i) {
    rig.tick();
  }
  ASSERT_TRUE(rig.hal.outputs.back().brake);
  const milliseconds passed = until_silent(rig, milliseconds(3000));
  EXPECT_GE(passed, milliseconds(1000));
  EXPECT_LE(passed, milliseconds(1020));
  EXPECT_NE(rig.out.safety.reasons & core::SensorFault, 0u);
  EXPECT_STREQ(rig.out.faulty_part, "brake");
  rig.run(milliseconds(2000));
  EXPECT_LT(std::max(std::abs(rig.left_mps), std::abs(rig.right_mps)), 0.001);
  EXPECT_TRUE(rig.hal.outputs.back().brake);
}

TEST_P(BrokenBrakeTest, NothingButARestartBringsTheHeartbeatBack) {
  fail();
  const int beats = rig.hal.heartbeats;
  rig.run(milliseconds(3000));
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::ReasonRemains);
  rig.in.command.twist = {};
  for (const Mode mode : {Mode::Idle, Mode::Manual, Mode::Idle}) {
    rig.in.command.mode = mode;
    rig.run(milliseconds(2000));
  }
  ++rig.in.estops_requested;
  rig.run(milliseconds(1000));
  EXPECT_EQ(rig.request(Kind::Release), RequestResult::Done);
  EXPECT_EQ(rig.out.safety.state, Safety::SafeStop);
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::ReasonRemains);
  rig.run(milliseconds(2000));
  EXPECT_EQ(rig.hal.heartbeats, beats);
  EXPECT_STREQ(rig.out.faulty_part, "brake");
}

TEST_P(BrokenBrakeTest, FinishingDoesNotBringTheHeartbeatBack) {
  fail();
  const int beats = rig.hal.heartbeats;
  const std::size_t outputs = rig.hal.outputs.size();
  for (int i = 0; i < 10; ++i) {
    *rig.hal.inputs.sampled_at += milliseconds(20);
    static_cast<void>(rig.loop.brake_to_stop());
  }
  EXPECT_EQ(rig.hal.heartbeats, beats);
  EXPECT_EQ(rig.hal.outputs.size(), outputs + 10);
  EXPECT_TRUE(rig.hal.outputs.back().brake);
}

INSTANTIATE_TEST_SUITE_P(Wheels, BrokenBrakeTest,
                         ::testing::Values(BrokenCase{"left", true, false},
                                           BrokenCase{"right", false, true},
                                           BrokenCase{"both", true, true}),
                         [](const auto& test_case) { return std::string(test_case.param.name); });

TEST(BrakeGuard, AWheelThatKeepsTurningWhileWaitingStopsTheHeartbeat) {
  Rig rig;
  drive(rig, 0.0);
  rig.in.command.mode = Mode::Idle;
  rig.left_wheel = {1.0, 0.15, false};
  // 待機に入って1秒でブレーキになり、さらに1秒で諦める
  EXPECT_LE(until_silent(rig, milliseconds(5000)), milliseconds(2100));
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_STREQ(rig.out.faulty_part, "brake");
}

TEST(BrakeGuard, AMomentaryDipIsNotAStop) {
  Rig rig;
  drive(rig, 0.3);
  rig.in.estops_requested = 1;
  rig.pushed_mps = 0.3;
  rig.run(milliseconds(500));
  rig.pushed_mps = 0.0;
  rig.run(milliseconds(60));
  rig.pushed_mps = 0.3;
  EXPECT_LE(until_silent(rig, milliseconds(3000)), milliseconds(480));
}

TEST(BrakeGuard, AWheelThatIsJustStoppingAtTheLimitIsGivenTimeToSettle) {
  Rig rig;
  drive(rig, 0.3);
  rig.in.estops_requested = 1;
  rig.pushed_mps = 0.3;
  rig.run(milliseconds(960));
  rig.pushed_mps = 0.0;
  expect_beating(rig, milliseconds(1000));
}

// 読めない車輪を、止まったとみなさない
TEST(BrakeGuard, AWheelThatCannotBeReadIsNotAStop) {
  Rig rig;
  drive(rig, 0.3);
  rig.sensors_alive = false;
  rig.hal.inputs.sampled_at.reset();
  EXPECT_LE(until_silent(rig, milliseconds(3000)), milliseconds(1100));
  EXPECT_STREQ(rig.out.faulty_part, "brake");
}

// 数えられなくなったエンコーダーは、速度 0 に見える
TEST(BrakeGuard, AWheelThatCannotBeCountedIsNotAStop) {
  Rig rig;
  drive(rig, 0.3);
  rig.hal.inputs.encoder_ok = false;
  EXPECT_LE(until_silent(rig, milliseconds(3000)), milliseconds(1100));
  EXPECT_STREQ(rig.out.faulty_part, "brake");
}

TEST(BrakeGuard, LosingTheEncoderAfterAStopKeepsTheHeartbeat) {
  Rig rig;
  drive(rig, 0.3);
  rig.in.command.mode = Mode::Idle;
  rig.run(milliseconds(1500));
  rig.hal.inputs.encoder_ok = false;
  expect_beating(rig, milliseconds(3000));
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::ReasonRemains);
}

// --- 非常停止ボタンで、モーターの電源が切れている間 ---

class PowerCutTest : public ::testing::Test {
 protected:
  // 0.3 m/s から 0.05 m/s になるまで、惰性で1.5秒かかる車輪
  void SetUp() override {
    rig.coast_s = 1.5 / std::log(0.3 / 0.05);
    drive(rig, 0.3);
    rig.hal.inputs.drive_power = false;
    // 止まったことを見て、behavior は待機に戻る
    expect_beating(rig, milliseconds(100));
    rig.in.command.mode = Mode::Idle;
  }
  void restore() { rig.hal.inputs.drive_power = true; }

  Rig rig;
};

TEST_F(PowerCutTest, CoastingLongerThanASecondIsNotABrokenBrake) {
  expect_beating(rig, milliseconds(1300));
  EXPECT_GT(std::abs(rig.left_mps), 0.05);
  expect_beating(rig, milliseconds(2000));
  EXPECT_EQ(rig.out.safety.reasons, core::DrivePowerOff);
  restore();
  rig.run(milliseconds(600));
  EXPECT_EQ(rig.request(Kind::Release), RequestResult::Done);
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::DrivePowerOff), RequestResult::Done);
  rig.in.command.mode = Mode::Manual;
  rig.run(milliseconds(1000));
  EXPECT_GT(rig.speed(), 0.2);
}

TEST_F(PowerCutTest, AQuickReturnWithAWorkingBrakeIsNotAFault) {
  expect_beating(rig, milliseconds(880));
  EXPECT_GT(std::abs(rig.left_mps), 0.05);
  restore();
  expect_beating(rig, milliseconds(3000));
  EXPECT_EQ(rig.out.safety.reasons, core::DrivePowerOff);
}

TEST_F(PowerCutTest, ABrokenBrakeIsFoundOneSecondAfterTheReturn) {
  rig.left_wheel = kBroken;
  expect_beating(rig, milliseconds(300));
  restore();
  const milliseconds passed = until_silent(rig, milliseconds(3000));
  EXPECT_GE(passed, milliseconds(1000));
  EXPECT_LE(passed, milliseconds(1040));
  EXPECT_STREQ(rig.out.faulty_part, "brake");
}

// 切れている間に止まったことを、ブレーキが効いた証拠にしない
TEST_F(PowerCutTest, StoppingWithoutPowerDoesNotProveTheBrake) {
  rig.left_wheel = kBroken;
  expect_beating(rig, milliseconds(4000));
  restore();
  EXPECT_LE(until_silent(rig, milliseconds(3000)), milliseconds(1100));
  EXPECT_STREQ(rig.out.faulty_part, "brake");
}

// 読めない入力は「電源が切れた」と同じ値になる。数えるのをやめない
TEST(BrakeGuard, AnUnreadablePowerLineIsNotAPowerCut) {
  Rig rig;
  drive(rig, 0.3);
  rig.sensors_alive = false;
  rig.hal.inputs = {};
  EXPECT_LE(until_silent(rig, milliseconds(3000)), milliseconds(1100));
  EXPECT_STREQ(rig.out.faulty_part, "brake");
}

enum class Stop { Idle, AppEstop, Button, Cliff, SensorFault, CommLost };

class WorkingBrakeTest : public ::testing::TestWithParam<Stop> {
 protected:
  void stop() {
    switch (GetParam()) {
      case Stop::Idle:
        rig.in.command.mode = Mode::Idle;
        break;
      case Stop::AppEstop:
        rig.in.estops_requested = 1;
        break;
      case Stop::Button:
        rig.hal.inputs.drive_power = false;
        break;
      case Stop::Cliff:
        rig.hal.inputs.cliff_fl = true;
        break;
      case Stop::SensorFault:
        rig.in.slow.rear = {hal::Range::Kind::Fault, 0.0};
        break;
      case Stop::CommLost:
        rig.commanding = false;
        break;
    }
  }

  Rig rig;
};

TEST_P(WorkingBrakeTest, KeepsTheHeartbeatEvenWhenPushedByHand) {
  drive(rig, 0.5);
  stop();
  expect_beating(rig, milliseconds(3000));
  rig.in.command.mode = Mode::Idle;  // 停止した後、behavior は待機に戻る
  expect_beating(rig, milliseconds(200));
  for (const double push_mps : {0.3, -0.6}) {
    rig.pushed_mps = push_mps;
    expect_beating(rig, milliseconds(3000));
  }
}

INSTANTIATE_TEST_SUITE_P(Reasons, WorkingBrakeTest,
                         ::testing::Values(Stop::Idle, Stop::AppEstop, Stop::Button, Stop::Cliff,
                                           Stop::SensorFault, Stop::CommLost));

TEST(BrakeGuard, EachNewBrakeIsJudgedAgain) {
  Rig rig;
  drive(rig, 0.3);
  for (int i = 0; i < 3; ++i) {
    rig.in.command.mode = Mode::Idle;
    expect_beating(rig, milliseconds(1500));
    rig.in.command.mode = Mode::Manual;
    expect_beating(rig, milliseconds(1500));
  }
  rig.right_wheel = kBroken;
  EXPECT_LE(until_silent(rig, milliseconds(5000)), milliseconds(1500));
}

class AcknowledgeTest : public ::testing::TestWithParam<Mode> {};

TEST_P(AcknowledgeTest, NeedsBothWheelsStillForASecond) {
  Rig rig;
  drive(rig, 0.3);
  rig.in.slow.rear = {hal::Range::Kind::Fault, 0.0};
  rig.run(milliseconds(1500));
  ASSERT_EQ(rig.out.safety.reasons, core::SensorFault);
  rig.in.slow.rear = {hal::Range::Kind::OutOfRange, 0.0};
  rig.in.command.mode = GetParam();
  rig.in.command.twist = {};
  rig.pushed_mps = 0.1;
  rig.run(milliseconds(3000));
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::ReasonRemains);
  rig.pushed_mps = 0.0;
  rig.run(milliseconds(900));
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::ReasonRemains);
  rig.run(milliseconds(200));
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::Done);
}

INSTANTIATE_TEST_SUITE_P(Modes, AcknowledgeTest,
                         ::testing::Values(Mode::Idle, Mode::Manual, Mode::Patrol));

}  // namespace
}  // namespace robot_base
