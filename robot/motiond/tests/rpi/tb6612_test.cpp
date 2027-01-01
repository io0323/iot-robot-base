#include "robot_base/hal/rpi/tb6612.hpp"

#include <gtest/gtest.h>

#include <limits>

#include "fake_os.hpp"

namespace robot_base {
namespace {

namespace rpi = hal::rpi;

using Log = std::vector<std::string>;

class Tb6612Test : public ::testing::Test {
 protected:
  explicit Tb6612Test(const rpi::RpiConfig& config = test::rpi_config())
      : driver(std::make_unique<rpi::Tb6612>(
            os.open_pwm(), os.open_outputs(std::array<unsigned, 4>{5, 6, 16, 26}.data(), 4),
            config)) {
    board.log.clear();
  }
  [[nodiscard]] std::array<bool, 4> direction() {
    return {board.lines[5], board.lines[6], board.lines[16], board.lines[26]};
  }

  test::Board board;
  test::FakeOs os{board};
  std::unique_ptr<rpi::Tb6612> driver;
};

TEST_F(Tb6612Test, ForwardAndBackwardFollowTheTruthTable) {
  EXPECT_TRUE(driver->write({0.4, -0.3, false}));
  EXPECT_EQ(direction(), (std::array{true, false, false, true}));
  EXPECT_EQ(board.duty, (std::array{0.4, 0.3}));
}

TEST_F(Tb6612Test, ThePwmIsZeroWhileTheDirectionChanges) {
  EXPECT_TRUE(driver->write({0.4, 0.3, false}));
  board.log.clear();
  // 左だけの向きを変える。右の出力は途切れさせない
  EXPECT_TRUE(driver->write({-0.4, 0.3, false}));
  EXPECT_EQ(board.log, (Log{"pwm0=0", "direction", "pwm0=on", "pwm1=on"}));
  board.log.clear();
  EXPECT_TRUE(driver->write({-0.5, 0.2, false}));
  EXPECT_EQ(board.log, (Log{"pwm0=on", "pwm1=on"}));
}

TEST_F(Tb6612Test, BrakeShortsBothSidesWithoutPwm) {
  EXPECT_TRUE(driver->write({0.4, 0.3, false}));
  EXPECT_TRUE(driver->write({0.4, 0.3, true}));
  EXPECT_EQ(direction(), (std::array{true, true, true, true}));
  EXPECT_EQ(board.duty, (std::array{0.0, 0.0}));
}

TEST_F(Tb6612Test, ZeroKeepsTheDirection) {
  EXPECT_TRUE(driver->write({-0.4, 0.3, false}));
  board.log.clear();
  EXPECT_TRUE(driver->write({0.0, 0.0, false}));
  EXPECT_EQ(direction(), (std::array{false, true, true, false}));
  EXPECT_EQ(board.log, (Log{"pwm0=0", "pwm1=0"}));
}

TEST_F(Tb6612Test, ValuesOutOfRangeStopInsteadOfBeingClamped) {
  EXPECT_TRUE(driver->write({0.4, 0.3, false}));
  EXPECT_FALSE(driver->write({1.01, 0.3, false}));
  EXPECT_EQ(board.duty, (std::array{0.0, 0.0}));
  EXPECT_TRUE(driver->write({0.4, 0.3, false}));
  EXPECT_FALSE(driver->write({std::numeric_limits<double>::quiet_NaN(), 0.3, false}));
  EXPECT_EQ(board.duty, (std::array{0.0, 0.0}));
}

TEST_F(Tb6612Test, AFailedWriteStopsAndStartsOver) {
  EXPECT_TRUE(driver->write({0.4, 0.3, false}));
  for (const char* step : {"pwm0=0", "direction", "pwm0=on", "pwm1=on"}) {
    board.fail_next = step;
    EXPECT_FALSE(driver->write({-0.4, 0.3, false})) << step;
    EXPECT_EQ(board.duty, (std::array{0.0, 0.0})) << step;
    board.log.clear();
    // 出力が分からないので、両方を 0 にしてから、方向も書き直す
    EXPECT_TRUE(driver->write({0.4, 0.3, false}));
    EXPECT_EQ(board.log, (Log{"pwm0=0", "pwm1=0", "direction", "pwm0=on", "pwm1=on"})) << step;
  }
}

TEST_F(Tb6612Test, ClosingZeroesThePwmBeforeTheDirection) {
  EXPECT_TRUE(driver->write({0.4, 0.3, false}));
  board.log.clear();
  driver.reset();
  EXPECT_EQ(board.log, (Log{"pwm0=0", "pwm1=0", "direction"}));
  EXPECT_EQ(direction(), (std::array{false, false, false, false}));
}

class InvertedTb6612Test : public Tb6612Test {
 protected:
  InvertedTb6612Test() : Tb6612Test(config()) {}
  static rpi::RpiConfig config() {
    rpi::RpiConfig value = test::rpi_config();
    value.motor_right_inverted = true;
    return value;
  }
};

TEST_F(InvertedTb6612Test, OnlyTheInvertedSideIsSwapped) {
  EXPECT_TRUE(driver->write({0.4, 0.3, false}));
  EXPECT_EQ(direction(), (std::array{true, false, false, true}));
}

}  // namespace
}  // namespace robot_base
