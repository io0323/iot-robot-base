#include "robot_base/core/motion.hpp"

#include <gtest/gtest.h>

#include <limits>

#include "fake_hal.hpp"

namespace robot_base::core {
namespace {

using test::default_config;
using test::milliseconds;

constexpr double kDt = 0.02;
constexpr double kFar = std::numeric_limits<double>::infinity();
const Clock::time_point kStart{std::chrono::seconds(100)};

SafetyOutput ok(double limit = 0.5) { return {Safety::Ok, 0, {true, true, true, limit}}; }

Twist settle(VelocityShaper& shaper, Twist target, const SafetyOutput& safety, double distance) {
  Twist result;
  for (int i = 0; i < 500; ++i) {
    result = shaper.update(target, safety, distance, kDt);
  }
  return result;
}

TEST(DiffDrive, ConvertsBodySpeedToWheelSpeeds) {
  const DiffDrive drive(0.150);
  const auto straight = drive.to_wheels({0.5, 0.0});  // 上限ちょうど
  EXPECT_DOUBLE_EQ(straight.left_mps, 0.5);
  EXPECT_DOUBLE_EQ(straight.right_mps, 0.5);
  const auto turn = drive.to_wheels({0.1, 1.0});
  EXPECT_DOUBLE_EQ(turn.left_mps, 0.025);
  EXPECT_DOUBLE_EQ(turn.right_mps, 0.175);
}

TEST(DiffDrive, ScalesBothWheelsWhenOnlyOneIsTooFast) {
  const DiffDrive drive(0.150);
  for (const double sign : {1.0, -1.0}) {
    const auto wheels = drive.to_wheels({0.5, sign * 1.5});
    const double slow = sign > 0 ? wheels.left_mps : wheels.right_mps;
    const double fast = sign > 0 ? wheels.right_mps : wheels.left_mps;
    EXPECT_DOUBLE_EQ(fast, 0.5);
    EXPECT_DOUBLE_EQ(slow / fast, (0.5 - 0.1125) / (0.5 + 0.1125));  // 半径は同じ
  }
}

TEST(VelocityShaper, ObstacleLimitAtTheBoundaries) {
  EXPECT_EQ(VelocityShaper::obstacle_limit(0.0), 0.0);
  EXPECT_EQ(VelocityShaper::obstacle_limit(0.25), 0.0);
  EXPECT_NEAR(VelocityShaper::obstacle_limit(0.425), 0.25, 1e-9);
  EXPECT_NEAR(VelocityShaper::obstacle_limit(0.60), 0.5, 1e-9);
  EXPECT_EQ(VelocityShaper::obstacle_limit(kFar), 0.5);
}

TEST(VelocityShaper, ObstacleLimitsOnlyForward) {
  VelocityShaper shaper(default_config());
  EXPECT_NEAR(settle(shaper, {0.3, 0}, ok(), 0.32).linear_mps, 0.1, 1e-9);
  EXPECT_NEAR(settle(shaper, {-0.15, 0}, ok(), 0.1).linear_mps, -0.15, 1e-9);
}

TEST(VelocityShaper, AppliesDirectionsAndLimit) {
  VelocityShaper shaper(default_config());
  const SafetyOutput back_only{Safety::Ok, 0, {false, true, false, 0.1}};
  EXPECT_EQ(settle(shaper, {0.3, 1.0}, back_only, kFar).linear_mps, 0.0);
  const Twist back = settle(shaper, {-0.15, 1.0}, back_only, kFar);
  EXPECT_NEAR(back.linear_mps, -0.1, 1e-9);
  EXPECT_EQ(back.angular_rps, 0.0);
  const SafetyOutput front_only{Safety::Ok, 0, {true, false, false, 0.1}};
  EXPECT_NEAR(settle(shaper, {0.3, 0}, front_only, kFar).linear_mps, 0.1, 1e-9);
  EXPECT_EQ(settle(shaper, {-0.15, 0}, front_only, kFar).linear_mps, 0.0);
}

TEST(VelocityShaper, LimitsAcceleration) {
  VelocityShaper shaper(default_config());
  EXPECT_NEAR(shaper.update({0.3, 0}, ok(), kFar, kDt).linear_mps, 0.01, 1e-12);
  settle(shaper, {0.3, 0}, ok(), kFar);
  EXPECT_NEAR(shaper.update({0, 0}, ok(), kFar, kDt).linear_mps, 0.28, 1e-12);
  const SafetyOutput stop{Safety::SafeStop, Tilt, {}};
  EXPECT_NEAR(shaper.update({0.3, 0}, stop, kFar, kDt).linear_mps, 0.24, 1e-12);
  shaper.reset();
  EXPECT_EQ(shaper.update({0, 0}, ok(), kFar, kDt).linear_mps, 0.0);
}

TEST(VelocityShaper, StopsBeforeReversing) {
  VelocityShaper shaper(default_config());
  settle(shaper, {0.03, 0}, ok(), kFar);
  EXPECT_NEAR(shaper.update({-0.1, 0}, ok(), kFar, kDt).linear_mps, 0.01, 1e-12);
  EXPECT_EQ(shaper.update({-0.1, 0}, ok(), kFar, kDt).linear_mps, 0.0);
  EXPECT_NEAR(shaper.update({-0.1, 0}, ok(), kFar, kDt).linear_mps, -0.01, 1e-12);
}

TEST(WheelController, UsesFeedForwardProportionalAndIntegral) {
  WheelController wheel(default_config());
  EXPECT_NEAR(wheel.update(0.2, 0.1, kDt), 1.43 * 0.2 + 1.2 * 0.1 + 6.0 * 0.1 * kDt, 1e-12);
  wheel.reset();
  EXPECT_NEAR(wheel.update(0.2, 0.2, kDt), 1.43 * 0.2, 1e-12);
}

TEST(WheelController, IntegralStopsWhileSaturated) {
  for (const double sign : {1.0, -1.0}) {
    WheelController wheel(default_config());
    for (int i = 0; i < 1000; ++i) {
      EXPECT_LE(std::abs(wheel.update(sign * 0.5, 0.0, kDt)), 1.0);
    }
    // 積分がたまっていれば、目標に届いた後も出力が張り付く
    EXPECT_LT(std::abs(wheel.update(sign * 0.5, sign * 0.5, kDt)), 1.0);
  }
}

TEST(WheelController, OutputsNothingWhenStopped) {
  WheelController wheel(default_config());
  wheel.update(0.3, 0.0, kDt);
  EXPECT_NE(wheel.update(0.0, 0.02, kDt), 0.0);
  EXPECT_EQ(wheel.update(0.0, 0.0199, kDt), 0.0);
  EXPECT_NEAR(wheel.update(0.2, 0.2, kDt), 1.43 * 0.2, 1e-12);  // 積分も 0
}

TEST(WheelSpeedMeter, AveragesThreeCyclesAndKeepsTheLatest) {
  WheelSpeedMeter meter(default_config());
  const double per_edge = 3.14159265358979 * 0.065 / 1200;
  const std::array<std::int64_t, 5> edges{0, 10, 20, 30, 60};
  for (std::size_t i = 0; i < edges.size(); ++i) {
    meter.update(edges[i], kStart + milliseconds(20) * i);
    if (i == 0) {
      EXPECT_EQ(meter.average_mps(), 0.0);
    }
  }
  EXPECT_NEAR(meter.latest_mps(), 30 * per_edge / 0.02, 1e-9);
  EXPECT_NEAR(meter.average_mps(), 50 * per_edge / 0.06, 1e-9);
  // 同じ時刻の計測値は、数えない
  meter.update(99, kStart + milliseconds(80));
  EXPECT_NEAR(meter.latest_mps(), 30 * per_edge / 0.02, 1e-9);
}

TEST(TiltEstimator, FollowsTheGyroAndIsCorrectedByGravity) {
  TiltEstimator tilt;
  const TiltEstimator::Vector level{0, 0, 9.8};
  tilt.reset(level, {1, 1, 1});
  EXPECT_NEAR(tilt.tilt_deg(), 0.0, 1e-9);
  tilt.update(level, {1.5, 1, 1});
  EXPECT_NEAR(tilt.tilt_deg(), 0.98 * 0.5 * 180 / 3.14159265, 1e-6);
  for (int i = 0; i < 1000; ++i) {
    tilt.update(level, {1.5, 1, 1});
  }
  EXPECT_NEAR(tilt.tilt_deg(), 0.0, 1e-3);
  // 進む向きの傾きと、裏返し
  tilt.reset({-9.8 * std::sin(0.6), 0, 9.8 * std::cos(0.6)}, {0, 0, 0});
  EXPECT_NEAR(tilt.tilt_deg(), 0.6 * 180 / 3.14159265, 1e-6);
  tilt.reset({0, 0, -9.8}, {0, 0, 0});
  EXPECT_NEAR(tilt.tilt_deg(), 180.0, 1e-6);
}

// 真後ろで角度の符号が変わる。ここで折り返しを誤ると、重力での補正が逆に働く
TEST(TiltEstimator, KeepsTheAngleThroughAWholeTurn) {
  constexpr double kDegrees = 180 / 3.14159265358979;
  TiltEstimator tilt;
  tilt.reset({0, 0, 9.8}, {0, 0, 0});
  for (int i = 1; i <= 130; ++i) {
    const double angle = 0.05 * i;
    tilt.update({0, 9.8 * std::sin(angle), 9.8 * std::cos(angle)}, {angle, 0, 0});
    const double expected = std::abs(std::remainder(angle * kDegrees, 360.0));
    ASSERT_NEAR(tilt.tilt_deg(), expected, 1e-3) << angle;
  }
}

TEST(StallDetector, DetectsAfterTheTimeOnly) {
  StallDetector stall;
  EXPECT_FALSE(stall.update(0.31, 0.0, kStart));
  EXPECT_FALSE(stall.update(-0.31, 0.0199, kStart + milliseconds(499)));
  EXPECT_TRUE(stall.update(0.31, 0.0, kStart + milliseconds(500)));
  EXPECT_FALSE(stall.update(0.30, 0.0, kStart + milliseconds(520)));  // 30%ちょうどは含めない
  EXPECT_FALSE(stall.update(1.0, 0.0, kStart + milliseconds(540)));
  EXPECT_FALSE(stall.update(1.0, 0.02, kStart + milliseconds(1100)));  // 回っている
}

TEST(BatteryAverage, AveragesOneSecond) {
  BatteryAverage battery;
  EXPECT_EQ(battery.volts(), 0.0);
  battery.update(8.0, kStart);
  battery.update(1.0, kStart + milliseconds(50));  // 間隔が短すぎる値は数えない
  EXPECT_DOUBLE_EQ(battery.volts(), 8.0);
  for (int i = 1; i <= 5; ++i) {
    battery.update(6.0, kStart + milliseconds(100) * i);
  }
  EXPECT_NEAR(battery.volts(), (8.0 + 5 * 6.0) / 6, 1e-9);
  for (int i = 6; i <= 10; ++i) {
    battery.update(6.0, kStart + milliseconds(100) * i);
  }
  EXPECT_DOUBLE_EQ(battery.volts(), 6.0);
}

}  // namespace
}  // namespace robot_base::core
