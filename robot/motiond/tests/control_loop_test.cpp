#include "robot_base/core/control_loop.hpp"

#include <gtest/gtest.h>

#include "fake_hal.hpp"

namespace robot_base {
namespace {

TEST(ControlLoop, StartsInSafeStop) {
  test::FakeHal hal;
  core::ControlLoop loop(hal);
  const auto output = loop.tick(0);
  EXPECT_EQ(output.safety.state, core::Safety::SafeStop);
  EXPECT_EQ(output.safety.reasons, core::Restarted);
  EXPECT_FALSE(output.safety.allow.forward);
  EXPECT_FALSE(output.safety.allow.backward);
  EXPECT_FALSE(output.safety.allow.rotate);
  EXPECT_EQ(output.safety.allow.limit_mps, 0.0);
}

TEST(ControlLoop, EstopIsAppliedInTheNextCycleAndStays) {
  test::FakeHal hal;
  core::ControlLoop loop(hal);
  loop.tick(0);
  for (const std::uint32_t requested : {1u, 1u, 3u}) {
    const auto output = loop.tick(requested);
    EXPECT_EQ(output.estops_applied, requested);
    EXPECT_EQ(output.safety.state, core::Safety::EStop);
    EXPECT_EQ(output.safety.reasons, core::Restarted | core::AppEstop);
  }
}

TEST(ControlLoop, NeverDrivesMotorsNorHeartbeat) {
  test::FakeHal hal;
  // 条件がすべて安全側でも、P1 では動かさない
  hal.inputs = {0, 0, false, false, false, false, true};
  core::ControlLoop loop(hal);
  for (std::uint32_t i = 0; i < 100; ++i) {
    loop.tick(i / 50);
  }
  ASSERT_EQ(hal.outputs.size(), 100u);
  for (const auto& output : hal.outputs) {
    EXPECT_EQ(output.left, 0.0);
    EXPECT_EQ(output.right, 0.0);
    EXPECT_TRUE(output.brake);
  }
  EXPECT_EQ(hal.heartbeats, 0);
}

TEST(ControlLoop, ReportsOutputFailure) {
  test::FakeHal hal;
  hal.write_ok = false;
  core::ControlLoop loop(hal);
  EXPECT_FALSE(loop.tick(0).output_ok);
}

}  // namespace
}  // namespace robot_base
