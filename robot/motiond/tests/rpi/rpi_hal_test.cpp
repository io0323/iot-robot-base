#include "robot_base/hal/rpi/rpi_hal.hpp"

#include <gtest/gtest.h>

#include <cmath>
#include <thread>

#include "../fake_hal.hpp"
#include "fake_os.hpp"
#include "robot_base/core/control_loop.hpp"

namespace robot_base {
namespace {

namespace rpi = hal::rpi;
namespace pins = hal::rpi::pins;

using std::chrono::milliseconds;

// 実際の制御ループを、偽の部品の上で動かす
class RpiHalTest : public ::testing::Test {
 protected:
  void start() {
    loop.reset();
    hal.reset();
    board.log.clear();
    board.edges.clear();
    sequence = 0;
    hal = std::make_unique<rpi::RpiHal>(os, test::rpi_config());
    loop = std::make_unique<core::ControlLoop>(*hal, test::default_config(), nullptr, 0);
    in = {};
    in.overran = false;
    in.api_connected = true;
  }
  void tick(bool slow = true) {
    board.clock.advance(milliseconds(20));
    in.now = board.clock.now();
    turn_wheels();
    if (slow) {
      in.slow = hal->read_slow();
    }
    in.command.beat_at = in.api_beat_at = in.now;
    in.command.expires_at = in.now + milliseconds(300);
    // 固まった部品が進めた時間を、制御の遅れに数えない
    in.now = board.clock.now();
    // 時計だけが先に進むと、数えるスレッドが止まったように見える。追いつくのを待つ
    for (int i = 0; i < 500 && !board.edges_fail && !hal->read().encoder_ok; ++i) {
      std::this_thread::sleep_for(milliseconds(1));
    }
    const auto began = std::chrono::steady_clock::now();
    out = loop->tick(in);
    control_time += std::chrono::steady_clock::now() - began;
  }
  // 出力があれば、1周に4エッジずつ回す。回らないと、部品の故障より先に失速で止まる
  void turn_wheels() {
    const std::lock_guard lock(board.edges_mutex);
    for (std::size_t side = 0; side < 2; ++side) {
      const unsigned a = side == 0 ? pins::kEncoderLeftA : pins::kEncoderRightA;
      const unsigned b = side == 0 ? pins::kEncoderLeftB : pins::kEncoderRightB;
      // 摩擦があるので、小さな出力では回らない
      if (std::abs(board.duty[side]) < 0.1) {
        continue;
      }
      const bool forward =
          (board.duty[side] > 0.0) == board.lines[side == 0 ? pins::kAin1 : pins::kBin1];
      const unsigned lead = forward ? a : b, follow = forward ? b : a;
      for (const auto& [pin, rising] :
           {std::pair{lead, true}, {follow, true}, {lead, false}, {follow, false}}) {
        board.edges.push_back({pin, rising, ++sequence});
      }
    }
  }
  void run(milliseconds duration, bool slow = true) {
    for (milliseconds passed{0}; passed < duration; passed += milliseconds(20)) {
      tick(slow);
    }
  }
  void drive() {
    run(milliseconds(3000));
    ASSERT_TRUE(out.self_test_passed) << (out.self_test_failure ? out.self_test_failure : "");
    in.request = {in.request.id + 1, core::SafetyRequest::Kind::Acknowledge, core::Restarted, 0};
    tick();
    ASSERT_EQ(out.request_result, core::RequestResult::Done);
    in.command.mode = core::Mode::Manual;
    in.command.twist = {0.1, 0.0};
    run(milliseconds(200));
    ASSERT_EQ(out.safety.state, core::Safety::Ok);
    ASSERT_GT(board.duty[0], 0.0);
  }
  [[nodiscard]] std::size_t first(const std::string& name) const {
    return static_cast<std::size_t>(std::find(board.log.begin(), board.log.end(), name) -
                                    board.log.begin());
  }

  test::Board board;
  test::FakeOs os{board};
  std::unique_ptr<rpi::RpiHal> hal;
  std::unique_ptr<core::ControlLoop> loop;
  core::LoopInputs in;
  core::LoopOutput out;
  std::chrono::steady_clock::duration control_time{};
  std::uint32_t sequence{0};
};

TEST_F(RpiHalTest, ThePwmIsClearedBeforeAnyOutputIsTaken) {
  start();
  const std::vector<std::string> expected{"open pwm",       "pwm0=0",         "pwm1=0",
                                          "open direction", "open heartbeat", "open inputs",
                                          "open encoder",   "open i2c"};
  EXPECT_EQ(board.log, expected);
  EXPECT_EQ(hal->open_failure(), nullptr);
}

TEST_F(RpiHalTest, TheHeartbeatStartsOnlyAfterTheSelfTest) {
  start();
  for (int i = 0; i < 300 && !out.self_test_passed; ++i) {
    ASSERT_EQ(first("heartbeat"), board.log.size());
    tick();
  }
  EXPECT_TRUE(out.self_test_passed);
  EXPECT_LT(first("pwm0=0"), first("heartbeat"));
  EXPECT_EQ(first("pwm0=on"), board.log.size());
}

TEST_F(RpiHalTest, ARestartAfterACrashClearsThePwmBeforeTheHeartbeat) {
  start();
  drive();
  // 異常終了では後始末が動かない。出力と方向は、最後の値のまま残る
  const auto duty = board.duty;
  loop.reset();
  hal.reset();
  board.duty = duty;
  start();
  EXPECT_EQ(board.duty, (std::array{0.0, 0.0}));
  run(milliseconds(3000));
  EXPECT_LT(first("pwm0=0"), first("open heartbeat"));
  EXPECT_LT(first("pwm1=0"), first("open heartbeat"));
  EXPECT_LT(first("open heartbeat"), first("heartbeat"));
  EXPECT_EQ(first("pwm0=on"), board.log.size());
  EXPECT_NE(out.safety.reasons & core::Restarted, 0u);
}

TEST_F(RpiHalTest, NothingIsDrivenWhenThePwmCannotBeCleared) {
  for (const auto& [broken, name] :
       {std::pair{"pwm", "pwm"}, std::pair{"direction", "motor_direction"},
        std::pair{"heartbeat", "heartbeat"}}) {
    board.fail_open = broken;
    start();
    run(milliseconds(3000));
    EXPECT_STREQ(hal->open_failure(), name);
    EXPECT_EQ(first("heartbeat"), board.log.size()) << broken;
    if (std::string(broken) == "pwm") {
      EXPECT_EQ(first("open direction"), board.log.size());
      EXPECT_EQ(first("open heartbeat"), board.log.size());
    }
    EXPECT_FALSE(out.output_ok) << broken;
  }
}

TEST_F(RpiHalTest, ClosingStopsTheMotorsWithoutAnotherHeartbeat) {
  start();
  drive();
  ASSERT_TRUE(hal->write_servo(10, 0));
  board.log.clear();
  hal.reset();
  EXPECT_EQ(board.log, (std::vector<std::string>{"pwm0=0", "pwm1=0", "direction"}));
  EXPECT_EQ(board.pca.pulse_us(pins::kPanChannel), 0.0);
}

TEST_F(RpiHalTest, AFailedWriteStopsTheHeartbeat) {
  start();
  drive();
  board.fail_next = "pwm0=on";
  const bool before = board.lines[pins::kHeartbeat];
  tick();
  EXPECT_FALSE(out.output_ok);
  EXPECT_EQ(board.lines[pins::kHeartbeat], before);
  tick();
  EXPECT_NE(out.safety.reasons & core::SensorFault, 0u);
  EXPECT_STREQ(out.faulty_part, "output");
}

TEST_F(RpiHalTest, UnreadableInputsAreDangerous) {
  start();
  // 断線したら、段差あり、電源なしになる向きに引く
  EXPECT_EQ(os.pull[pins::kCliffFrontLeft], rpi::Pull::Up);
  EXPECT_EQ(os.pull[pins::kCliffRearRight], rpi::Pull::Up);
  EXPECT_EQ(os.pull[pins::kDrivePower], rpi::Pull::Down);
  board.inputs = {false, true, false, true, true};
  const auto fast = hal->read();
  EXPECT_FALSE(fast.cliff_fl || fast.cliff_rl);
  EXPECT_TRUE(fast.cliff_fr && fast.cliff_rr && fast.drive_power && fast.encoder_ok);

  board.inputs_fail = true;
  const auto failed = hal->read();
  EXPECT_FALSE(failed.sampled_at || failed.drive_power);
  EXPECT_TRUE(failed.cliff_fl && failed.cliff_fr && failed.cliff_rl && failed.cliff_rr);
}

struct StopCase {
  const char* name;
  const char* faulty;
  void (*break_it)(test::Board&);
};

class RpiHalStopTest : public RpiHalTest, public ::testing::WithParamInterface<StopCase> {};

TEST_P(RpiHalStopTest, StopsWithTheDecidedReasonAndDoesNotRestart) {
  start();
  drive();
  const std::array<bool, 5> inputs = board.inputs;
  GetParam().break_it(board);
  for (int i = 0; i < 100 && out.safety.state == core::Safety::Ok; ++i) {
    tick();
    // 数えるスレッドが気づくまでの、実際の時間
    std::this_thread::sleep_for(milliseconds(2));
  }
  EXPECT_EQ(out.safety.state, core::Safety::SafeStop);
  EXPECT_NE(out.safety.reasons & core::SensorFault, 0u);
  EXPECT_STREQ(out.faulty_part, GetParam().faulty);
  // 直っても、人の確認なしに動き出さない
  for (test::Device* device : board.devices) {
    device->fault = test::Fault::None;
  }
  board.inputs = inputs;
  board.inputs_fail = false;
  run(milliseconds(3000));
  EXPECT_EQ(out.safety.state, core::Safety::SafeStop);
  EXPECT_EQ(board.duty, (std::array{0.0, 0.0}));
}

INSTANTIATE_TEST_SUITE_P(
    Faults, RpiHalStopTest,
    ::testing::Values(
        StopCase{"servo_driver", "range", [](auto& b) { b.pca.fault = test::Fault::Missing; }},
        StopCase{"range_missing", "range", [](auto& b) { b.rear.fault = test::Fault::Missing; }},
        StopCase{"range_stuck", "range", [](auto& b) { b.front_left.fault = test::Fault::Stuck; }},
        StopCase{"range_old", "range",
                 [](auto& b) { b.front_right.fault = test::Fault::NoUpdate; }},
        StopCase{"imu_missing", "imu", [](auto& b) { b.imu.fault = test::Fault::Missing; }},
        StopCase{"imu_stuck", "imu", [](auto& b) { b.imu.fault = test::Fault::Stuck; }},
        StopCase{"imu_old", "imu", [](auto& b) { b.imu.fault = test::Fault::NoUpdate; }},
        StopCase{"battery_missing", "battery", [](auto& b) { b.ina.fault = test::Fault::Missing; }},
        StopCase{"battery_old", "battery", [](auto& b) { b.ina.fault = test::Fault::NoUpdate; }},
        StopCase{"gpio", "gpio", [](auto& b) { b.inputs_fail = true; }},
        StopCase{"encoder", "encoder", [](auto& b) { b.edges_fail = true; }}),
    [](const auto& test_case) { return std::string(test_case.param.name); });

TEST_F(RpiHalTest, TheHumidityPartDoesNotStopDriving) {
  start();
  drive();
  board.sht.fault = test::Fault::Stuck;
  run(milliseconds(6000));
  EXPECT_EQ(out.safety.reasons & core::SensorFault, 0u);
}

// I2C が固まったまま戻らなくても、制御の1周は待たされず、緊急停止は次の周で効く
TEST_F(RpiHalTest, AHungBusDoesNotDelayControl) {
  start();
  drive();
  board.set_hang(true);
  std::thread bus([this] { static_cast<void>(hal->read_slow()); });
  {
    std::unique_lock lock(board.hang_mutex);
    ASSERT_TRUE(board.hang_changed.wait_for(lock, std::chrono::seconds(5),
                                            [this] { return board.hanging; }));
  }
  control_time = {};
  tick(false);
  EXPECT_EQ(out.safety.state, core::Safety::Ok);
  in.estops_requested = 1;
  tick(false);
  EXPECT_EQ(out.safety.state, core::Safety::EStop);
  EXPECT_EQ(out.estops_applied, 1u);
  EXPECT_EQ(board.duty, (std::array{0.0, 0.0}));
  const auto beats = std::count(board.log.begin(), board.log.end(), "heartbeat");
  run(milliseconds(400), false);
  // 計測が古くなったことは、止まる理由になる。心拍と制御は続く
  EXPECT_NE(out.safety.reasons & core::SensorFault, 0u);
  EXPECT_EQ(std::count(board.log.begin(), board.log.end(), "heartbeat"), beats + 20);
  // 22 周の合計。1周でも I2C を待てば、放すまで戻らない
  EXPECT_LT(control_time, milliseconds(200));
  board.set_hang(false);
  bus.join();
}

}  // namespace
}  // namespace robot_base
