#include "robot_base/hwcheck/hwcheck.hpp"

#include <gtest/gtest.h>
#include <sys/wait.h>
#include <unistd.h>

#include <csignal>
#include <sstream>

#include "fake_os.hpp"
#include "robot_base/hwcheck/signals.hpp"

namespace robot_base {
namespace {

namespace pins = hal::rpi::pins;

using hwcheck::Options;
using hwcheck::Target;
using std::chrono::milliseconds;
using test::Fault;

std::optional<Options> parse(const std::vector<std::string>& arguments) {
  std::string error;
  const auto options = hwcheck::parse(arguments, error);
  EXPECT_EQ(options.has_value(), error.empty());
  return options;
}

class HwcheckTest : public ::testing::Test {
 protected:
  // 駆動した周と、心拍の反転を数えながら、1周ずつ進める
  void step() {
    ++steps;
    const bool driving = board.duty[0] != 0.0 || board.duty[1] != 0.0;
    driven += driving ? 1 : 0;
    highest = std::max({highest, board.duty[0], board.duty[1]});
    const bool beat = board.lines[pins::kHeartbeat];
    beats += beat != last_beat ? 1 : 0;
    last_beat = beat;
    if (driving && turns) {
      turn(board.duty[0] != 0.0 ? 0 : 1);
    }
    if (on_step) {
      on_step();
    }
    board.clock.advance(milliseconds(20));
    // 数えるスレッドに、入れたエッジを渡す
    std::this_thread::sleep_for(milliseconds(2));
  }
  // 片方の車輪を、方向の線のとおりに、1周に5エッジずつ回す
  void turn(std::size_t side) {
    constexpr std::array<unsigned, 2> kForward{pins::kAin1, pins::kBin1};
    constexpr std::array<std::array<unsigned, 2>, 2> kPhases{
        {{pins::kEncoderLeftA, pins::kEncoderLeftB}, {pins::kEncoderRightA, pins::kEncoderRightB}}};
    const bool ahead = board.lines[kForward[side]] != reversed;
    const std::lock_guard lock(board.edges_mutex);
    for (int i = 0; i < 5; ++i) {
      phase_[side] += ahead ? 1 : 3;
      const int state = phase_[side] % 4;
      const bool a_changed = ahead ? state % 2 == 1 : state % 2 == 0;
      const bool high = a_changed ? state == 1 || state == 2 : state == 2 || state == 3;
      board.edges.push_back({kPhases[side][a_changed ? 0 : 1], high, ++sequence_});
    }
  }

  int run(const std::vector<std::string>& arguments) {
    const auto options = parse(arguments);
    // 開き直すと、カーネルの番号は 1 に戻る。線の高さの読み取りは、いつも Low と答える
    phase_ = {};
    sequence_ = 0;
    return options ? hwcheck::run(*options, os, test::rpi_config(), environment()) : -1;
  }
  hwcheck::Environment environment() {
    return {[this](const std::string&) {
              ++asked;
              return answer;
            },
            [this] { step(); }, out, "2027-01-01 00:00", stopping};
  }
  [[nodiscard]] bool printed(const std::string& text) const {
    return out.str().find(text) != std::string::npos;
  }
  void expect_stopped() {
    EXPECT_EQ(board.duty[0], 0.0);
    EXPECT_EQ(board.duty[1], 0.0);
    // 首の信号も残さない
    EXPECT_EQ(board.pca.pulse_us(pins::kPanChannel), 0.0);
    EXPECT_EQ(board.pca.pulse_us(pins::kTiltChannel), 0.0);
  }

  test::Board board;
  test::FakeOs os{board};
  std::ostringstream out;
  std::atomic<bool> stopping{false};
  std::optional<std::string> answer{"move"};
  std::function<void()> on_step;
  int steps{0}, driven{0}, beats{0}, asked{0};
  double highest{0.0};
  bool last_beat{false}, turns{true}, reversed{false};

 private:
  std::array<int, 2> phase_{};
  std::uint32_t sequence_{0};
};

TEST_F(HwcheckTest, TheLimitsAreRefusedNotRounded) {
  EXPECT_EQ(parse({})->target, Target::Read);
  EXPECT_EQ(parse({"wheel", "left"})->output, hwcheck::kDefaultOutput);
  EXPECT_EQ(parse({"wheel", "right", "--output", "-0.3", "--seconds", "2"})->output, -0.3);
  for (const std::vector<std::string>& wrong : {std::vector<std::string>{"wheel"},
                                                {"wheel", "both"},
                                                {"wheel", "left", "--output", "0.31"},
                                                {"wheel", "left", "--output", "-0.31"},
                                                {"wheel", "left", "--output", "0"},
                                                {"wheel", "left", "--output", "nan"},
                                                {"wheel", "left", "--output", "0.2x"},
                                                {"wheel", "left", "--output"},
                                                {"wheel", "left", "--seconds", "2.1"},
                                                {"wheel", "left", "--seconds", "0"},
                                                {"wheel", "left", "--end-high"},
                                                {"head", "pan", "--output", "0.1"},
                                                {"head", "pan", "--seconds", "1"},
                                                {"heartbeat", "--seconds", "31"},
                                                {"--force"},
                                                {"read", "wheel", "left"}}) {
    EXPECT_FALSE(parse(wrong));
  }
}

TEST_F(HwcheckTest, NothingMovesWithoutTheFlagAndTheAnswer) {
  EXPECT_FALSE(hwcheck::confirmed(*parse({"wheel", "left"}), environment()));
  EXPECT_EQ(asked, 0);
  for (const std::optional<std::string>& wrong :
       {std::optional<std::string>{}, std::optional<std::string>{""},
        std::optional<std::string>{"y"}, std::optional<std::string>{"MOVE"}}) {
    answer = wrong;
    EXPECT_FALSE(hwcheck::confirmed(*parse({"wheel", "left", "--move"}), environment()));
  }
  answer = "move";
  for (const char* target : {"pan", "tilt"}) {
    EXPECT_TRUE(hwcheck::confirmed(*parse({"head", target, "--move"}), environment()));
  }
  // 聞いている間に止められたら、始めない
  stopping = true;
  EXPECT_FALSE(hwcheck::confirmed(*parse({"wheel", "left", "--move"}), environment()));
  EXPECT_TRUE(board.log.empty());
}

TEST_F(HwcheckTest, ReadingNeverDrives) {
  EXPECT_EQ(run({}), hwcheck::kPassed) << out.str();
  EXPECT_EQ(driven, 0);
  EXPECT_EQ(beats, 0);
  EXPECT_TRUE(printed("| モーターの電源の電圧 | 7.80 V | 合格 | 2027-01-01 00:00 |"));
  EXPECT_TRUE(printed("| モーターの電流 | -0.250 A |"));
  expect_stopped();
}

TEST_F(HwcheckTest, AMissingPartIsNamed) {
  board.sht.fault = Fault::Missing;
  EXPECT_EQ(run({}), hwcheck::kFailed);
  EXPECT_TRUE(printed("| SHT31（0x44） | 応答なし | 不合格 |")) << out.str();
  EXPECT_TRUE(printed("| INA219（0x41） | 応答あり | 合格 |"));
  EXPECT_TRUE(printed("| 温度 | なし | 不合格 |"));
}

TEST_F(HwcheckTest, AnImuMountedTheOtherWayFails) {
  board.imu.raw = {8192, 0, 0, 0, 0, 0};
  EXPECT_EQ(run({}), hwcheck::kFailed);
  EXPECT_TRUE(printed("| ICM-42688-P（0x68） | 応答あり | 合格 |")) << out.str();
}

TEST_F(HwcheckTest, OneWheelTurnsForTheGivenTime) {
  for (const char* side : {"left", "right"}) {
    for (const char* output : {"0.3", "-0.3"}) {
      driven = beats = 0;
      EXPECT_EQ(run({"wheel", side, "--output", output, "--seconds", "1"}), hwcheck::kPassed)
          << side << output << out.str();
      EXPECT_NEAR(driven, 50, 1);
      EXPECT_DOUBLE_EQ(highest, 0.3);
      // 短絡ブレーキの 0.5 秒も、心拍が要る
      EXPECT_NEAR(beats, 75, 2);
      expect_stopped();
    }
  }
}

TEST_F(HwcheckTest, AWheelThatTurnsTheOtherWayOrNotAtAllFails) {
  reversed = true;
  EXPECT_EQ(run({"wheel", "left"}), hwcheck::kFailed);
  reversed = false;
  turns = false;
  EXPECT_EQ(run({"wheel", "left"}), hwcheck::kFailed);
  expect_stopped();
}

TEST_F(HwcheckTest, TheStopButtonKeepsItFromStarting) {
  board.inputs[4] = false;
  EXPECT_EQ(run({"wheel", "left"}), hwcheck::kRefused);
  EXPECT_EQ(driven + beats, 0);
}

// 駆動の途中で起きること。どれも、次の周までに出力と心拍が止まる
TEST_F(HwcheckTest, AnythingWrongStopsTheWheelAtOnce) {
  const std::vector<std::function<void()>> troubles{
      [this] { stopping = true; }, [this] { board.inputs[4] = false; },
      [this] { board.inputs_fail = true; }, [this] { board.fail_next = "heartbeat"; },
      [this] { board.fail_next = "pwm0=on"; }};
  for (const auto& trouble : troubles) {
    board.inputs[4] = true;
    board.inputs_fail = stopping = false;
    steps = 0;
    on_step = [this, &trouble] {
      if (steps == 10) {
        trouble();
      }
    };
    EXPECT_EQ(run({"wheel", "left", "--seconds", "2"}), hwcheck::kFailed);
    EXPECT_LE(steps, 11);
    expect_stopped();
  }
}

TEST_F(HwcheckTest, ALostEncoderStopsTheWheel) {
  on_step = [this] { board.edges_fail = steps >= 10; };
  EXPECT_EQ(run({"wheel", "left", "--seconds", "2"}), hwcheck::kFailed);
  EXPECT_LE(steps, 20);
  expect_stopped();
}

TEST_F(HwcheckTest, AnExceptionLeavesNothingRunning) {
  for (const std::vector<std::string>& target :
       {std::vector<std::string>{"wheel", "right"}, {"head", "pan"}}) {
    steps = 0;
    on_step = [this] {
      if (steps == 160 || (driven > 0 && steps == 10)) {
        throw std::runtime_error("trouble");
      }
    };
    EXPECT_THROW(run(target), std::runtime_error);
    driven = 0;
    expect_stopped();
  }
}

TEST_F(HwcheckTest, TheHeadMovesTenDegreesAtMostAndIsReleased) {
  for (const unsigned channel : {pins::kPanChannel, pins::kTiltChannel}) {
    double low = 9999, high = 0;
    on_step = [&] {
      const double pulse = board.pca.pulse_us(channel);
      low = pulse > 0 ? std::min(low, pulse) : low;
      high = std::max(high, pulse);
    };
    EXPECT_EQ(run({"head", channel == pins::kPanChannel ? "pan" : "tilt"}), hwcheck::kPassed);
    EXPECT_NEAR(low, 1400, 10);
    EXPECT_NEAR(high, 1600, 10);
    EXPECT_EQ(driven + beats, 0);
    expect_stopped();
  }
}

TEST_F(HwcheckTest, TheHeartbeatStopsAtTheChosenLevelWithoutDriving) {
  for (const bool end_high : {false, true}) {
    beats = 0;
    std::vector<std::string> arguments{"heartbeat", "--seconds", "1"};
    if (end_high) {
      arguments.emplace_back("--end-high");
    }
    EXPECT_EQ(run(arguments), hwcheck::kPassed);
    EXPECT_GE(beats, 50);
    EXPECT_EQ(last_beat, end_high);
    EXPECT_EQ(driven, 0);
  }
}

// 本物の信号で止まる。ほかの試験に影響しないように、子のプロセスで受ける
TEST_F(HwcheckTest, SignalsStopTheWheel) {
  for (const int number : {SIGINT, SIGTERM, SIGHUP, SIGQUIT}) {
    const pid_t child = ::fork();
    if (child == 0) {
      const auto& stop = hwcheck::install_signals();
      on_step = [this, number] {
        if (steps == 10) {
          static_cast<void>(::raise(number));
        }
      };
      const hwcheck::Environment real{{}, [this] { step(); }, out, "", stop};
      const int result =
          hwcheck::run(*parse({"wheel", "left", "--seconds", "2"}), os, test::rpi_config(), real);
      ::_exit(result == hwcheck::kFailed && steps == 10 && board.duty[0] == 0.0 ? 0 : 1);
    }
    int status = 0;
    ASSERT_EQ(::waitpid(child, &status, 0), child);
    EXPECT_EQ(status, 0) << number;
  }
}

}  // namespace
}  // namespace robot_base
