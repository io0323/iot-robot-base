#include "robot_base/core/control_loop.hpp"

#include <gtest/gtest.h>

#include "fake_hal.hpp"
#include "robot_base/core/head_mover.hpp"

namespace robot_base {
namespace {

using core::Mode;
using core::RequestResult;
using core::Safety;
using test::milliseconds;
using test::Rig;
using Kind = core::SafetyRequest::Kind;

bool idle(const hal::MotorOutput& output) { return output.left == 0.0 && output.right == 0.0; }

TEST(ControlLoop, StaysStoppedWithoutHeartbeatUntilTheSelfTestPasses) {
  Rig rig;
  while (!rig.out.self_test_passed) {
    EXPECT_EQ(rig.hal.heartbeats, 0);
    rig.tick();
    EXPECT_EQ(rig.out.safety.state, Safety::SafeStop);
    EXPECT_EQ(rig.out.safety.reasons, core::Restarted);
    ASSERT_LT(rig.out.cycles, 100u);
  }
  EXPECT_GE(rig.out.cycles, 50u);  // 静止した1秒
  for (const auto& output : rig.hal.outputs) {
    EXPECT_TRUE(idle(output) && output.brake);
  }
}

TEST(ControlLoop, HeartbeatContinuesDuringStops) {
  Rig rig;
  rig.run(milliseconds(1200));
  for (const std::uint32_t estops : {0u, 1u}) {
    rig.in.estops_requested = estops;
    const int before = rig.hal.heartbeats;
    rig.run(milliseconds(200));
    EXPECT_EQ(rig.hal.heartbeats, before + 10);
    EXPECT_NE(rig.out.safety.state, Safety::Ok);
  }
}

TEST(ControlLoop, DrivesOnlyAfterAcknowledgeAndWithAMatchingCommand) {
  Rig rig;
  rig.in.command.twist = {0.3, 0.0};
  rig.in.command.mode = Mode::Manual;
  rig.commanding = true;
  rig.run(milliseconds(2000));
  EXPECT_EQ(rig.left_m, 0.0);  // 確認していない
  ASSERT_EQ(rig.request(Kind::Acknowledge, core::Restarted), RequestResult::Done);
  rig.run(milliseconds(500));
  EXPECT_EQ(rig.left_m, 0.0);  // 確認だけで、前から続くモードの指令を使わない
  EXPECT_EQ(rig.out.safety.state, Safety::Ok);
  rig.in.command.mode = Mode::Idle;
  rig.run(milliseconds(1000));
  EXPECT_EQ(rig.left_m, 0.0);
  rig.in.command.mode = Mode::Manual;
  rig.run(milliseconds(3000));
  EXPECT_GT(rig.left_m, 0.3);
}

TEST(ControlLoop, ReachesTheTargetSpeedWithinTheTolerances) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  double fastest = 0.0;
  for (int i = 0; i < 200; ++i) {
    rig.tick();
    fastest = std::max(fastest, rig.speed());
    if (i > 100) {
      EXPECT_NEAR(rig.speed(), 0.3, 0.3 * 0.05);
    }
  }
  EXPECT_LE(fastest, 0.345);
  EXPECT_NEAR(*rig.out.speed_mps, rig.speed(), 0.02);
}

TEST(ControlLoop, BrakesInTheSameCycleAsAnEstop) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.run(milliseconds(1000));
  ASSERT_FALSE(rig.hal.outputs.back().brake);
  rig.in.estops_requested = 1;
  rig.tick();
  EXPECT_TRUE(rig.hal.outputs.back().brake);
  EXPECT_EQ(rig.out.estops_applied, 1u);
  EXPECT_EQ(rig.out.safety.state, Safety::EStop);
  rig.run(milliseconds(10000));
  EXPECT_TRUE(rig.hal.outputs.back().brake);
}

TEST(ControlLoop, EstopIsAcceptedDuringTheSelfTest) {
  Rig rig;
  rig.in.estops_requested = 1;
  EXPECT_EQ(rig.tick().safety.reasons, core::Restarted | core::AppEstop);
}

TEST(ControlLoop, ExpiredCommandSlowsDownAndStaysStopped) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.run(milliseconds(1000));
  rig.commanding = false;
  rig.run(milliseconds(1500));
  EXPECT_EQ(rig.out.safety.reasons, core::CommLost);
  EXPECT_FALSE(rig.hal.outputs.back().brake);
  EXPECT_NEAR(rig.speed(), 0.0, 0.01);
  // 指令が戻っただけでは動かない
  rig.commanding = true;
  const double before = rig.left_m;
  rig.run(milliseconds(1000));
  EXPECT_NEAR(rig.left_m, before, 0.002);
}

TEST(ControlLoop, StopsByItselfWhenTheApiHangs) {
  for (const Mode mode : {Mode::Action, Mode::Patrol}) {
    Rig rig;
    rig.start_manual();
    rig.in.command.mode = mode;
    rig.in.command.twist = {0.2, 0.0};
    rig.run(milliseconds(1000));
    ASSERT_GT(rig.speed(), 0.18);
    // 指令も behavior の心拍も続いている
    rig.api_beating = false;
    rig.run(milliseconds(480));
    EXPECT_EQ(rig.out.safety.reasons, 0u);
    rig.run(milliseconds(20));
    EXPECT_EQ(rig.out.safety.reasons, core::ApiLost);
    rig.run(milliseconds(1500));
    rig.api_beating = true;
    const double stopped = rig.left_m;
    rig.run(milliseconds(2000));
    EXPECT_NEAR(rig.left_m, stopped, 0.002);
    // 確認しても、動いていたモードのままでは続きを走らない
    EXPECT_EQ(rig.request(core::SafetyRequest::Kind::Acknowledge, core::ApiLost),
              core::RequestResult::Done);
    rig.run(milliseconds(1000));
    EXPECT_NEAR(rig.left_m, stopped, 0.002);
  }
}

TEST(ControlLoop, ManualDriveIgnoresTheApiBeat) {
  Rig rig;
  rig.start_manual();
  rig.api_beating = false;
  rig.run(milliseconds(1500));
  EXPECT_EQ(rig.out.safety.reasons, 0u);
}

TEST(ControlLoop, JammedWheelStops) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.run(milliseconds(1000));
  rig.jammed = true;
  rig.run(milliseconds(600));
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_STREQ(rig.out.faulty_part, "wheel");
}

TEST(ControlLoop, FiveOverrunsInARowAreAFault) {
  Rig rig;
  rig.start_manual();
  rig.in.overran = true;
  for (int i = 0; i < 4; ++i) {
    EXPECT_EQ(rig.tick().safety.reasons, 0u);
  }
  rig.in.overran = false;
  rig.tick();
  rig.in.overran = true;
  for (int i = 0; i < 4; ++i) {
    EXPECT_EQ(rig.tick().safety.reasons, 0u);
  }
  EXPECT_EQ(rig.tick().safety.reasons, core::SensorFault);
  EXPECT_STREQ(rig.out.faulty_part, "timing");
}

TEST(ControlLoop, LongPauseIsAFault) {
  Rig rig;
  rig.start_manual();
  rig.tick(milliseconds(120));
  EXPECT_EQ(rig.out.safety.reasons, 0u);
  rig.tick(milliseconds(121));
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_EQ(rig.out.fault_interval, milliseconds(121));
  rig.tick();
  EXPECT_EQ(rig.out.fault_interval, milliseconds(121));
}

TEST(ControlLoop, FailedWriteStopsTheHeartbeatAndNeedsAcknowledge) {
  Rig rig;
  rig.start_manual();
  const int before = rig.hal.heartbeats;
  rig.hal.write_ok = false;
  EXPECT_FALSE(rig.tick().output_ok);
  rig.tick();
  EXPECT_EQ(rig.hal.heartbeats, before);
  EXPECT_STREQ(rig.out.faulty_part, "output");
  rig.hal.write_ok = true;
  rig.run(milliseconds(2000));
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::SensorFault), RequestResult::Done);
}

TEST(ControlLoop, StaleSensorsStop) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.sensors_alive = false;
  rig.run(milliseconds(120));
  EXPECT_EQ(rig.out.safety.reasons, core::SensorFault);
  EXPECT_STREQ(rig.out.faulty_part, "gpio");
  // 周期どおりに回っていた。周期の超過による故障と区別できる
  EXPECT_EQ(rig.out.fault_interval, milliseconds(20));
}

TEST(ControlLoop, TurningCommandDrivesTheWheelsInOppositeDirections) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.0, 1.0};
  rig.run(milliseconds(1500));
  EXPECT_NEAR(rig.left_mps, -0.075, 0.01);
  EXPECT_NEAR(rig.right_mps, 0.075, 0.01);
}

TEST(ControlLoop, StopsBeforeAWallAndCanBackAway) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  const double wall_m = 1.0;
  for (int i = 0; i < 700; ++i) {
    rig.in.slow.front_left = {hal::Range::Kind::Measured, wall_m - rig.left_m};
    rig.tick();
  }
  EXPECT_GE(wall_m - rig.left_m, 0.25);
  EXPECT_EQ(rig.out.safety.reasons, 0u);
  EXPECT_FALSE(rig.out.safety.allow.forward);
  // 距離のずれで境目をまたいでも、進まない（OQ-19）
  const double stopped_m = rig.left_m;
  for (int i = 0; i < 500; ++i) {
    const double error_m = i % 2 == 0 ? 0.01 : -0.01;
    rig.in.slow.front_left = {hal::Range::Kind::Measured, wall_m - rig.left_m + error_m};
    rig.tick();
  }
  EXPECT_NEAR(rig.left_m, stopped_m, 1e-3);
  const double before = rig.left_m;
  rig.in.command.twist = {-0.15, 0.0};
  rig.run(milliseconds(1000));
  EXPECT_LT(rig.left_m, before - 0.05);
}

TEST(ControlLoop, RequestsAreHandledOnce) {
  Rig rig;
  rig.start_manual();
  EXPECT_EQ(rig.request(Kind::Release), RequestResult::InvalidState);
  rig.in.estops_requested = 1;
  rig.tick();
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::AppEstop), RequestResult::ReasonRemains);
  EXPECT_EQ(rig.request(Kind::Release), RequestResult::Done);
  EXPECT_EQ(rig.out.safety.state, Safety::Ok);
  // 同じ番号の要求が残っていても、次の緊急停止は解除されない
  rig.in.estops_requested = 2;
  EXPECT_EQ(rig.tick().safety.state, Safety::EStop);
  EXPECT_EQ(rig.tick().safety.state, Safety::EStop);
}

TEST(ControlLoop, ReleaseDecidedBeforeANewerEstopIsRefused) {
  Rig rig;
  rig.start_manual();
  rig.in.estops_requested = 1;
  rig.tick();
  rig.in.request = {rig.in.request.id + 1, Kind::Release, 0, 1};
  rig.in.estops_requested = 2;
  EXPECT_EQ(rig.tick().request_result, RequestResult::ReasonRemains);
  EXPECT_EQ(rig.out.safety.state, Safety::EStop);
}

TEST(ControlLoop, BadConfigurationNeverStarts) {
  Rig rig(0, "track_m");
  rig.run(milliseconds(8000));
  EXPECT_FALSE(rig.out.self_test_passed);
  EXPECT_STREQ(rig.out.self_test_failure, "track_m");
  EXPECT_EQ(rig.hal.heartbeats, 0);
  EXPECT_EQ(rig.request(Kind::Acknowledge, core::Restarted | core::SensorFault),
            RequestResult::ReasonRemains);
}

TEST(ControlLoop, RestoredEstopStartsInEstop) {
  Rig rig(core::DrivePowerOff);
  rig.run(milliseconds(2000));
  EXPECT_EQ(rig.out.safety.reasons, core::Restarted | core::DrivePowerOff);
  EXPECT_EQ(rig.request(Kind::Release), RequestResult::Done);
  EXPECT_EQ(rig.out.safety.state, Safety::SafeStop);
}

TEST(ControlLoop, BrakesUntilTheWheelsStopWhenFinishing) {
  Rig rig;
  rig.start_manual();
  rig.in.command.twist = {0.3, 0.0};
  rig.run(milliseconds(1000));
  const int before = rig.hal.heartbeats;
  EXPECT_FALSE(rig.loop.brake_to_stop());
  EXPECT_TRUE(rig.hal.outputs.back().brake);
  EXPECT_EQ(rig.hal.heartbeats, before + 1);
  bool stopped = false;
  for (int i = 1; i < 10 && !stopped; ++i) {
    // 位置が変わらなければ、止まったとみなす
    *rig.hal.inputs.sampled_at += milliseconds(20);
    stopped = rig.loop.brake_to_stop();
  }
  EXPECT_TRUE(stopped);
  rig.hal.inputs.sampled_at.reset();
  EXPECT_TRUE(rig.loop.brake_to_stop());
}

TEST(ControlLoop, ReportsWhereTheFloorIsMissing) {
  Rig rig;
  rig.start_manual();
  EXPECT_EQ(rig.tick().safety.cliffs, 0u);
  rig.hal.inputs.cliff_fr = rig.hal.inputs.cliff_rl = true;
  EXPECT_EQ(rig.tick().safety.cliffs, core::CliffFrontRight | core::CliffRearLeft);
  // 読めないときは、床がないとも、あるとも伝えない
  rig.sensors_alive = false;
  rig.run(milliseconds(120));
  EXPECT_FALSE(rig.out.safety.cliffs);
}

using Output = core::HeadMover::Output;

// 起動したときの信号の停止を済ませた状態
core::HeadMover released_head() {
  core::HeadMover head;
  EXPECT_EQ(head.step({}, true, 0.02), Output::Release);
  head.written(true);
  return head;
}

core::HeadMover known_head() {
  core::HeadMover head = released_head();
  const core::HeadTarget center{0, 0, 100};
  EXPECT_EQ(head.step(center, true, 0.02), Output::Write);
  head.written(true);
  for (int i = 0; i < 25; ++i) {
    EXPECT_FALSE(head.known());
    EXPECT_EQ(head.step(center, true, 0.02), Output::None);
  }
  EXPECT_TRUE(head.known());
  return head;
}

TEST(HeadMover, GivesNoSignalUntilTheFirstCommand) {
  core::HeadMover head;
  // 前のプロセスの信号を止められるまで、ほかのことをしない
  EXPECT_EQ(head.step(core::HeadTarget{40, 0, 100}, true, 0.02), Output::Release);
  head.written(false);
  EXPECT_EQ(head.step(core::HeadTarget{40, 0, 100}, true, 0.02), Output::Release);
  head.written(true);
  for (int i = 0; i < 100; ++i) {
    EXPECT_EQ(head.step({}, true, 0.02), Output::None);
  }
  EXPECT_FALSE(head.known());
  EXPECT_FALSE(head.lost());
}

TEST(HeadMover, StartsAtTheCenterAndWaitsBeforeMoving) {
  core::HeadMover head = released_head();
  const core::HeadTarget target{40, -1, 100};
  EXPECT_EQ(head.step(target, true, 0.02), Output::Write);
  EXPECT_EQ(head.pan_deg(), 0.0);
  EXPECT_EQ(head.tilt_deg(), 0.0);
  head.written(false);
  EXPECT_EQ(head.step(target, true, 0.02), Output::Write);
  EXPECT_EQ(head.pan_deg(), 0.0);
  head.written(true);
  for (int i = 0; i < 24; ++i) {
    EXPECT_EQ(head.step(target, true, 0.02), Output::None) << i;
    EXPECT_FALSE(head.known());
  }
  EXPECT_EQ(head.step(target, true, 0.02), Output::Write);
  EXPECT_TRUE(head.known());
  EXPECT_DOUBLE_EQ(head.pan_deg(), 2.0);
  EXPECT_DOUBLE_EQ(head.tilt_deg(), -1.0);
}

TEST(HeadMover, MovesAtTheGivenSpeedOnlyWithATarget) {
  core::HeadMover head = known_head();
  EXPECT_EQ(head.step(core::HeadTarget{40, -1, 100}, true, 0.02), Output::Write);
  EXPECT_DOUBLE_EQ(head.pan_deg(), 2.0);
  EXPECT_DOUBLE_EQ(head.tilt_deg(), -1.0);
  head.written(true);
  EXPECT_EQ(head.step({}, true, 0.02), Output::None);
  EXPECT_EQ(head.step(core::HeadTarget{2, -1, 100}, true, 0.02), Output::None);
  EXPECT_EQ(head.step(core::HeadTarget{40, -1, 100}, true, 0.02), Output::Write);
  head.written(false);
  // 書けなかった角度を、止まっていても書き直す
  EXPECT_EQ(head.step({}, true, 0.02), Output::Write);
  EXPECT_DOUBLE_EQ(head.pan_deg(), 4.0);
}

TEST(HeadMover, ForgetsTheAngleWithoutPower) {
  core::HeadMover head = known_head();
  EXPECT_EQ(head.step(core::HeadTarget{40, 0, 100}, false, 0.02), Output::Release);
  EXPECT_FALSE(head.known());
  head.written(true);
  EXPECT_EQ(head.step(core::HeadTarget{40, 0, 100}, false, 0.02), Output::None);
  // 電源を戻しただけでは動かさない
  EXPECT_EQ(head.step({}, true, 0.02), Output::None);
  EXPECT_EQ(head.step(core::HeadTarget{40, 0, 100}, true, 0.02), Output::Write);
  EXPECT_EQ(head.pan_deg(), 0.0);
}

TEST(HeadMover, GivesUpWhenThePartIsGone) {
  core::HeadMover head = known_head();
  const core::HeadTarget target{40, 0, 100};
  for (int i = 0; i < 5; ++i) {
    EXPECT_FALSE(head.lost());
    EXPECT_EQ(head.step(target, true, 0.02), Output::Write);
    head.written(false);
  }
  EXPECT_TRUE(head.lost());
  EXPECT_EQ(head.step({}, true, 0.02), Output::Release);
  head.written(true);
  EXPECT_FALSE(head.lost());
  EXPECT_FALSE(head.known());
}

}  // namespace
}  // namespace robot_base
