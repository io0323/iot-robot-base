#include <gtest/gtest.h>

#include "fake_os.hpp"
#include "robot_base/core/constants.hpp"
#include "robot_base/hal/rpi/rpi_hal.hpp"

namespace robot_base {
namespace {

namespace rpi = hal::rpi;
namespace pins = hal::rpi::pins;

using hal::Range;
using std::chrono::milliseconds;
using test::Fault;

class PartsTest : public ::testing::Test {
 protected:
  void start(const rpi::RpiConfig& config = test::rpi_config()) {
    hal.reset();
    hal = std::make_unique<rpi::RpiHal>(os, config);
  }
  void run(milliseconds duration) {
    const auto until = board.clock.now() + duration;
    while (board.clock.now() < until) {
      board.clock.advance(milliseconds(20));
      slow = hal->read_slow();
    }
  }
  [[nodiscard]] bool fresh(const hal::SlowReadings::Time& at, std::int64_t stale_ms) const {
    return at && board.clock.now() - *at <= milliseconds(stale_ms);
  }
  [[nodiscard]] bool imu_ok() const {
    return fresh(slow.imu_at, core::constants::safety::kImuStaleMs);
  }
  [[nodiscard]] bool battery_ok() const {
    return fresh(slow.battery_at, core::constants::safety::kBatteryStaleMs);
  }
  [[nodiscard]] bool env_ok() const {
    return fresh(slow.env_at, core::constants::safety::kEnvStaleMs);
  }
  [[nodiscard]] bool ranges_fresh() const {
    return fresh(slow.ranges_at, core::constants::safety::kRangeStaleMs);
  }
  [[nodiscard]] static bool measured(const Range& range) {
    return range.kind == Range::Kind::Measured;
  }

  test::Board board;
  test::FakeOs os{board};
  std::unique_ptr<rpi::RpiHal> hal;
  hal::SlowReadings slow;
};

TEST_F(PartsTest, EverythingIsReadWithinASecond) {
  board.front_left.distance_mm = 400;
  board.front_right.distance_mm = 600;
  board.rear.distance_mm = 800;
  start();
  run(milliseconds(1000));
  EXPECT_EQ(slow.failed_parts, 0u);
  EXPECT_TRUE(imu_ok() && battery_ok() && env_ok() && ranges_fresh());
  // 左右と後ろを取り違えない
  EXPECT_DOUBLE_EQ(slow.front_left.distance_m, 0.4);
  EXPECT_DOUBLE_EQ(slow.front_right.distance_m, 0.6);
  EXPECT_DOUBLE_EQ(slow.rear.distance_m, 0.8);
  EXPECT_NEAR(slow.battery_v.value_or(0), 7.8, 0.005);
  EXPECT_NEAR(slow.motor_a.value_or(0), -0.25, 0.0005);
  EXPECT_NEAR(slow.temp_c.value_or(0), 25.0, 0.01);
  EXPECT_NEAR(slow.humid_pct.value_or(0), 50.0, 0.01);
  EXPECT_NEAR(slow.imu.accel_mps2[2], 9.80665, 1e-6);
  EXPECT_EQ(test::FakeI2c::collisions, 0);
}

// --- 部品ごとの、部品なし、途中で外れる、固まる、更新されない ---

struct Case {
  const char* name;
  std::size_t part;
  Fault fault;
  bool from_start;
};

std::vector<Case> cases() {
  std::vector<Case> all;
  for (std::size_t part = 0; part < hal::kSlowPartNames.size(); ++part) {
    all.push_back({"missing", part, Fault::Missing, true});
    all.push_back({"removed", part, Fault::Missing, false});
    all.push_back({"stuck", part, Fault::Stuck, false});
    if (part != 0) {  // PCA9685 は値を測らない
      all.push_back({"no_update", part, Fault::NoUpdate, false});
    }
  }
  return all;
}

class PartFaultTest : public PartsTest, public ::testing::WithParamInterface<Case> {};

TEST_P(PartFaultTest, OnlyTheBrokenPartStops) {
  const Case& broken = GetParam();
  test::Device& device = *board.devices.at(broken.part);
  if (broken.from_start) {
    device.fault = broken.fault;
  }
  start();
  run(milliseconds(2000));
  device.fault = broken.fault;
  run(milliseconds(6000));

  EXPECT_NE(slow.failed_parts & (1u << broken.part), 0u);
  EXPECT_EQ(slow.failed_parts & ~(1u << broken.part), 0u) << slow.failed_parts;
  // 故障した部品の値は故障か古い値になり、ほかの部品の計測は続く
  const bool ranges_have_power = broken.part != 0;
  EXPECT_EQ(measured(slow.front_left), ranges_have_power && broken.part != 1);
  EXPECT_EQ(measured(slow.front_right), ranges_have_power && broken.part != 2);
  EXPECT_EQ(measured(slow.rear), ranges_have_power && broken.part != 3);
  EXPECT_EQ(ranges_fresh(), ranges_have_power);
  EXPECT_EQ(imu_ok(), broken.part != 4);
  EXPECT_EQ(battery_ok(), broken.part != 5);
  EXPECT_EQ(env_ok(), broken.part != 6);

  // 直れば、初期化からやり直して読める
  device.fault = Fault::None;
  run(milliseconds(3000));
  EXPECT_EQ(slow.failed_parts, 0u);
  EXPECT_TRUE(imu_ok() && battery_ok() && env_ok() && ranges_fresh());
  EXPECT_TRUE(measured(slow.front_left) && measured(slow.front_right) && measured(slow.rear));
  EXPECT_EQ(test::FakeI2c::collisions, 0);
}

INSTANTIATE_TEST_SUITE_P(Parts, PartFaultTest, ::testing::ValuesIn(cases()),
                         [](const auto& test_case) {
                           return std::string(hal::kSlowPartNames.at(test_case.param.part)) + "_" +
                                  test_case.param.name;
                         });

// --- 距離 ---

TEST_F(PartsTest, RangesKeepWorkingAfterOnlyTheProcessRestarts) {
  start();
  run(milliseconds(1000));
  EXPECT_EQ(board.front_left.address, pins::kRangeFrontLeft);
  // XSHUT の線が切れていると、起こし直しても前のアドレスに残る
  board.front_right.xshut_broken = true;
  start();
  run(milliseconds(1000));
  EXPECT_EQ(slow.failed_parts, 0u);
  EXPECT_TRUE(measured(slow.front_left) && measured(slow.front_right) && measured(slow.rear));
  EXPECT_EQ(board.front_right.address, pins::kRangeFrontRight);
}

TEST_F(PartsTest, ASensorThatCannotSleepIsNotMistakenForAnother) {
  // 電源を入れたときから XSHUT が切れていると、どれが初期アドレスにいるか分からない
  board.rear.xshut_broken = true;
  board.rear.distance_mm = 300;
  start();
  run(milliseconds(2000));
  for (const Range& range : {slow.front_left, slow.front_right, slow.rear}) {
    EXPECT_EQ(range.kind, Range::Kind::Fault);
  }
}

TEST_F(PartsTest, APowerDipOfTheServoDriverRestartsTheRanges) {
  start();
  run(milliseconds(1000));
  ASSERT_TRUE(hal->write_servo(30, 0));
  board.pca.power_cycle();
  run(milliseconds(200));
  EXPECT_EQ(slow.front_left.kind, Range::Kind::Fault);
  EXPECT_NE(slow.failed_parts & hal::kServoDriverFailed, 0u);
  run(milliseconds(2000));
  EXPECT_EQ(slow.failed_parts, 0u);
  EXPECT_TRUE(measured(slow.front_left) && measured(slow.front_right) && measured(slow.rear));
  // 直っただけでは、首の信号を出さない
  EXPECT_EQ(board.pca.pulse_us(pins::kPanChannel), 0.0);
}

TEST(RangeStatus, OutOfRangeAndFaultAreDifferent) {
  Range range;
  EXPECT_TRUE(rpi::Vl53l1x::classify(9, 250, range));
  EXPECT_EQ(range.kind, Range::Kind::Measured);
  EXPECT_DOUBLE_EQ(range.distance_m, 0.25);
  EXPECT_TRUE(rpi::Vl53l1x::classify(8, 250, range));
  EXPECT_DOUBLE_EQ(range.distance_m, 0.0);
  for (const std::uint8_t status : std::initializer_list<std::uint8_t>{4, 5}) {
    EXPECT_TRUE(rpi::Vl53l1x::classify(status, 250, range));
    EXPECT_EQ(range.kind, Range::Kind::OutOfRange);
  }
  // 知らない状態を「障害物なし」にしない
  for (const std::uint8_t status :
       std::initializer_list<std::uint8_t>{0, 1, 2, 3, 10, 12, 13, 17, 18, 31}) {
    EXPECT_FALSE(rpi::Vl53l1x::classify(status, 250, range)) << static_cast<int>(status);
  }
}

TEST_F(PartsTest, AnUnknownRangeStatusBecomesAFault) {
  start();
  run(milliseconds(1000));
  board.rear.status = 17;
  run(milliseconds(200));
  EXPECT_EQ(slow.rear.kind, Range::Kind::Fault);
  EXPECT_TRUE(measured(slow.front_left));
}

TEST_F(PartsTest, AnotherChipAtTheSameAddressIsRefused) {
  board.imu.identity = 0x68;  // MPU-6050
  board.rear.model_high = 0xEE;
  start();
  run(milliseconds(1000));
  EXPECT_FALSE(slow.imu_at);
  EXPECT_FALSE(board.imu.running);
  EXPECT_EQ(slow.rear.kind, Range::Kind::Fault);
  EXPECT_EQ(slow.failed_parts, (1u << 3) | (1u << 4));
}

// --- IMU ---

TEST_F(PartsTest, TheAngleIsKeptWhenTheReadingIntervalVaries) {
  start();
  run(milliseconds(1000));
  // 90 度/秒で1秒。32768 が 500 度/秒
  board.imu.raw[5] = 5898;
  const double before = slow.imu.angle_integral_rad[2];
  for (const int interval_ms : {20, 5, 60, 95, 20, 80, 120, 100}) {
    board.clock.advance(milliseconds(interval_ms));
    slow = hal->read_slow();
  }
  run(milliseconds(500));
  board.imu.raw[5] = 0;
  run(milliseconds(100));
  EXPECT_NEAR(slow.imu.angle_integral_rad[2] - before, 1.5708, 0.02);
}

TEST_F(PartsTest, AFrozenImuIsNotFresh) {
  start();
  run(milliseconds(1000));
  board.imu.frozen = true;
  run(milliseconds(300));
  EXPECT_FALSE(imu_ok());
}

TEST_F(PartsTest, OldImuSamplesDoNotGetANewTime) {
  start();
  run(milliseconds(1000));
  board.clock.advance(milliseconds(400));
  slow = hal->read_slow();
  EXPECT_FALSE(imu_ok());
  run(milliseconds(200));
  EXPECT_TRUE(imu_ok());
}

TEST_F(PartsTest, TheImuCanBeMountedInAnotherDirection) {
  rpi::RpiConfig config = test::rpi_config();
  // 部品の y が機体の前、-x が左、z が上
  config.imu_axes = {{{1, 1.0}, {0, -1.0}, {2, 1.0}}};
  ASSERT_TRUE(rpi::valid_axes(config.imu_axes));
  board.imu.raw = {4096, 8192, 0, 0, 0, 0};
  start(config);
  run(milliseconds(500));
  EXPECT_NEAR(slow.imu.accel_mps2[0], 9.80665, 1e-6);
  EXPECT_NEAR(slow.imu.accel_mps2[1], -9.80665 / 2, 0.01);
}

TEST(ImuAxes, OverlappingAndMirroredAxesAreRefused) {
  using Axes = std::array<rpi::Axis, 3>;
  EXPECT_TRUE(rpi::valid_axes(Axes{{{1, 1}, {2, 1}, {0, 1}}}));
  EXPECT_TRUE(rpi::valid_axes(Axes{{{0, -1}, {1, -1}, {2, 1}}}));
  EXPECT_FALSE(rpi::valid_axes(Axes{{{0, 1}, {0, 1}, {2, 1}}}));
  EXPECT_FALSE(rpi::valid_axes(Axes{{{0, 1}, {1, 1}, {2, -1}}}));
  EXPECT_FALSE(rpi::valid_axes(Axes{{{1, 1}, {0, 1}, {2, 1}}}));
  EXPECT_FALSE(rpi::valid_axes(Axes{{{0, 1}, {1, 1}, {3, 1}}}));
  EXPECT_FALSE(rpi::valid_axes(Axes{}));
}

// --- そのほか ---

TEST(Sht31, TheCrcMatchesTheExampleOfTheMaker) {
  const std::array<std::uint8_t, 2> data{0xBE, 0xEF};
  EXPECT_EQ(rpi::Sht31::crc(data.data(), data.size()), 0x92);
}

TEST_F(PartsTest, ABrokenHumidityReplyIsNotUsed) {
  board.sht.corrupt = true;
  start();
  run(milliseconds(2000));
  EXPECT_FALSE(slow.temp_c || slow.humid_pct || slow.env_at);
}

// --- 首 ---

TEST_F(PartsTest, TheHeadHasNoSignalUntilTheFirstCommand) {
  // 前のプロセスの信号が残っている
  board.pca.write({0x00, 0x20});
  board.pca.write({0xFE, 121});
  board.pca.write({0x06, 0, 0, 0x33, 0x01, 0, 0, 0x33, 0x01});
  start();
  run(milliseconds(1000));
  EXPECT_EQ(board.pca.pulse_us(pins::kPanChannel), 0.0);
  EXPECT_EQ(board.pca.pulse_us(pins::kTiltChannel), 0.0);
  EXPECT_FALSE(board.pca.answers(0x70));

  EXPECT_TRUE(hal->write_servo(30, -20));
  EXPECT_NEAR(board.pca.pulse_us(pins::kPanChannel), 1800, 3);
  EXPECT_NEAR(board.pca.pulse_us(pins::kTiltChannel), 1300, 3);
  EXPECT_TRUE(hal->release_servo());
  EXPECT_EQ(board.pca.pulse_us(pins::kPanChannel), 0.0);
  EXPECT_FALSE(hal->write_servo(101, 0));
  EXPECT_EQ(board.pca.pulse_us(pins::kPanChannel), 0.0);
}

TEST_F(PartsTest, EachHeadAxisCanBeInverted) {
  rpi::RpiConfig config = test::rpi_config();
  config.tilt_inverted = true;
  start(config);
  run(milliseconds(1000));
  EXPECT_TRUE(hal->write_servo(30, -20));
  EXPECT_NEAR(board.pca.pulse_us(pins::kPanChannel), 1800, 3);
  EXPECT_NEAR(board.pca.pulse_us(pins::kTiltChannel), 1700, 3);
}

}  // namespace
}  // namespace robot_base
