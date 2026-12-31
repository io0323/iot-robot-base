#include "robot_base/core/self_test.hpp"

#include <gtest/gtest.h>

#include "fake_hal.hpp"

namespace robot_base::core {
namespace {

using hal::Range;
using test::milliseconds;

class SelfTestBench : public ::testing::Test {
 protected:
  SelfTestBench() {
    fast = {now, 0, 0, false, false, false, false, true, true};
    slow.imu.accel_mps2 = {0, 0, 9.8};
    slow.front_left = slow.front_right = slow.rear = {Range::Kind::OutOfRange, 0};
    slow.battery_v = 7.8;
  }
  void run(milliseconds duration) {
    for (milliseconds passed{0}; passed < duration; passed += milliseconds(20)) {
      now += milliseconds(20);
      stamp();
      for (std::size_t axis = 0; axis < 3; ++axis) {
        slow.imu.angle_integral_rad[axis] += rate[axis] * 0.02;
      }
      test.update(fast, slow, now);
    }
  }
  void stamp() {
    fast.sampled_at = slow.imu_at = slow.ranges_at = slow.battery_at = slow.env_at = now;
  }

  Clock::time_point now{std::chrono::seconds(100)};
  hal::FastInputs fast;
  hal::SlowReadings slow;
  std::array<double, 3> rate{0.01, -0.02, 0.03};
  SelfTest test{nullptr};
};

TEST_F(SelfTestBench, MeasuresTheGyroBiasOverOneStillSecond) {
  run(milliseconds(1000));
  EXPECT_FALSE(test.passed());
  run(milliseconds(40));
  ASSERT_TRUE(test.passed());
  for (std::size_t axis = 0; axis < 3; ++axis) {
    EXPECT_NEAR(test.gyro_bias_rps()[axis], rate[axis], 1e-6);
  }
}

TEST_F(SelfTestBench, StartsOverWhenMoved) {
  run(milliseconds(900));
  rate[0] += 0.2;
  run(milliseconds(20));
  rate[0] -= 0.2;
  run(milliseconds(900));
  EXPECT_FALSE(test.passed());
  fast.encoder_right += 1;
  run(milliseconds(900));
  EXPECT_FALSE(test.passed());
  run(milliseconds(200));
  EXPECT_TRUE(test.passed());
}

TEST_F(SelfTestBench, ReportsMovingAfterFiveSecondsAndRecovers) {
  for (int i = 0; i < 260; ++i) {
    fast.encoder_left += 1;
    run(milliseconds(20));
  }
  EXPECT_STREQ(test.failure(), "moving");
  run(milliseconds(1100));
  EXPECT_TRUE(test.passed());
  EXPECT_EQ(test.failure(), nullptr);
}

TEST_F(SelfTestBench, RepeatedSampleIsNotCounted) {
  run(milliseconds(900));
  test.update(fast, slow, now);
  EXPECT_FALSE(test.passed());
}

TEST_F(SelfTestBench, NamesTheImplausiblePart) {
  const auto part_with = [this](auto change) {
    auto changed = slow;
    change(changed);
    changed.imu_at = changed.ranges_at = changed.battery_at = changed.env_at = now;
    SelfTest other(nullptr);
    other.update(fast, changed, now);
    // 5秒たつまでは、失敗と決めない
    EXPECT_EQ(other.failure(), nullptr);
    const auto later = now + milliseconds(5000);
    auto late_fast = fast;
    late_fast.sampled_at = later;
    changed.imu_at = changed.ranges_at = changed.battery_at = changed.env_at = later;
    change(changed);
    other.update(late_fast, changed, later);
    EXPECT_FALSE(other.passed());
    return std::string(other.failure());
  };
  using Readings = hal::SlowReadings;
  EXPECT_EQ(part_with([](Readings& r) { r.imu.accel_mps2 = {0, 0, 5}; }), "imu");
  EXPECT_EQ(part_with([](Readings& r) { r.imu.accel_mps2 = {0, 0, 13}; }), "imu");
  EXPECT_EQ(part_with([](Readings& r) { r.battery_v = 3.9; }), "battery");
  EXPECT_EQ(part_with([](Readings& r) { r.battery_v = 9.1; }), "battery");
  EXPECT_EQ(part_with([](Readings& r) { r.env_at.reset(); }), "environment");
}

TEST_F(SelfTestBench, BrokenSensorNamesStaleAndFaultyParts) {
  stamp();
  EXPECT_EQ(broken_sensor(fast, slow, now), nullptr);
  const auto check = [this](auto change) {
    auto f = fast;
    auto s = slow;
    change(f, s);
    const char* part = broken_sensor(f, s, now);
    return std::string(part == nullptr ? "" : part);
  };
  using F = hal::FastInputs;
  using S = hal::SlowReadings;
  EXPECT_EQ(check([](F& f, S&) { f.sampled_at.reset(); }), "gpio");
  EXPECT_EQ(check([](F& f, S&) { f.encoder_ok = false; }), "encoder");
  EXPECT_EQ(check([](F&, S& s) { s.imu_at.reset(); }), "imu");
  EXPECT_EQ(check([](F&, S& s) { *s.imu_at -= milliseconds(100); }), "");
  EXPECT_EQ(check([](F&, S& s) { *s.imu_at -= milliseconds(101); }), "imu");
  // 時計のずれた「未来」の値も信用しない
  EXPECT_EQ(check([](F&, S& s) { *s.imu_at += milliseconds(101); }), "imu");
  EXPECT_EQ(check([](F&, S& s) { *s.ranges_at -= milliseconds(150); }), "");
  EXPECT_EQ(check([](F&, S& s) { *s.ranges_at -= milliseconds(151); }), "range");
  EXPECT_EQ(check([](F&, S& s) { s.front_left.kind = Range::Kind::Fault; }), "range");
  EXPECT_EQ(check([](F&, S& s) { s.front_right.kind = Range::Kind::Fault; }), "range");
  EXPECT_EQ(check([](F&, S& s) { s.rear.kind = Range::Kind::Fault; }), "range");
  EXPECT_EQ(check([](F&, S& s) { s.battery_v.reset(); }), "battery");
  EXPECT_EQ(check([](F&, S& s) { *s.battery_at -= milliseconds(1001); }), "battery");
}

}  // namespace
}  // namespace robot_base::core
