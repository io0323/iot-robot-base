#include "robot_base/hal/rpi/linux_os.hpp"

#include <gtest/gtest.h>

#include <array>
#include <atomic>
#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <string>
#include <thread>

#include "robot_base/hal/rpi/encoder.hpp"
#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base {
namespace {

namespace rpi = hal::rpi;
namespace pins = hal::rpi::pins;
using std::chrono::milliseconds;

TEST(LinuxOs, MissingHardwareIsAnErrorNotADefault) {
  rpi::LinuxPaths paths;
  paths.gpio_label = "no-such-chip";
  paths.pwm_root = "/nonexistent/pwm";
  paths.i2c = "/nonexistent/i2c";
  const auto os = rpi::make_linux_os(paths);
  const unsigned pin = pins::kHeartbeat;
  const rpi::Pull pull = rpi::Pull::Up;
  EXPECT_EQ(os->open_pwm(), nullptr);
  EXPECT_EQ(os->open_outputs(&pin, 1), nullptr);
  EXPECT_EQ(os->open_inputs(&pin, &pull, 1, false), nullptr);
  EXPECT_EQ(os->open_i2c(), nullptr);
}

// カーネルの gpio-sim で、本物の libgpiod を通す。tools/gpio_sim.sh が用意する
class GpioSimTest : public ::testing::Test {
 protected:
  void SetUp() override {
    const char* root = std::getenv("ROBOT_BASE_GPIO_SIM");
    if (root == nullptr) {
      GTEST_SKIP() << "gpio-sim がない";
    }
    root_ = root;
  }
  void drive(unsigned pin, bool high) const {
    std::ofstream(file(pin, "pull")) << (high ? "pull-up" : "pull-down") << std::flush;
  }
  [[nodiscard]] std::string value(unsigned pin) const {
    std::string text;
    std::ifstream(file(pin, "value")) >> text;
    return text;
  }
  [[nodiscard]] std::string file(unsigned pin, const char* name) const {
    return root_ + "/sim_gpio" + std::to_string(pin) + "/" + name;
  }

  std::string root_;
  std::unique_ptr<rpi::Os> os = rpi::make_linux_os({});
};

TEST_F(GpioSimTest, OutputsStartLowAndCannotBeTakenTwice) {
  const std::array<unsigned, 4> lines{pins::kAin1, pins::kAin2, pins::kBin1, pins::kBin2};
  const auto outputs = os->open_outputs(lines.data(), lines.size());
  ASSERT_NE(outputs, nullptr);
  for (const unsigned line : lines) {
    EXPECT_EQ(value(line), "0");
  }
  const std::array<bool, 4> levels{true, false, false, true};
  EXPECT_TRUE(outputs->set(levels.data(), levels.size()));
  for (std::size_t i = 0; i < lines.size(); ++i) {
    EXPECT_EQ(value(lines.at(i)), levels.at(i) ? "1" : "0");
  }
  EXPECT_EQ(os->open_outputs(&lines[0], 1), nullptr);
}

TEST_F(GpioSimTest, InputsKeepTheirOrder) {
  const std::array<unsigned, 3> lines{pins::kCliffFrontLeft, pins::kCliffRearRight,
                                      pins::kDrivePower};
  const std::array<rpi::Pull, 3> pulls{};
  const auto inputs = os->open_inputs(lines.data(), pulls.data(), lines.size(), false);
  ASSERT_NE(inputs, nullptr);
  for (std::size_t high = 0; high < lines.size(); ++high) {
    for (std::size_t i = 0; i < lines.size(); ++i) {
      drive(lines.at(i), i == high);
    }
    std::array<bool, 3> levels{};
    ASSERT_TRUE(inputs->read(levels.data(), levels.size()));
    for (std::size_t i = 0; i < lines.size(); ++i) {
      EXPECT_EQ(levels.at(i), i == high) << i;
    }
  }
}

// 失敗した理由を残す
class Recording : public rpi::Inputs {
 public:
  Recording(std::unique_ptr<rpi::Inputs> inputs, std::atomic<int>& error)
      : inputs_(std::move(inputs)), error_(error) {}
  bool read(bool* high, std::size_t count) override { return inputs_->read(high, count); }
  int wait_edges(rpi::EdgeEvent* events, std::size_t capacity, milliseconds timeout) override {
    errno = 0;
    const int size = inputs_->wait_edges(events, capacity, timeout);
    if (size < 0) {
      error_ = errno;
    }
    return size;
  }

 private:
  std::unique_ptr<rpi::Inputs> inputs_;
  std::atomic<int>& error_;
};

TEST_F(GpioSimTest, TheEncoderCountsRealEvents) {
  const std::array<unsigned, 4> lines{pins::kEncoderLeftA, pins::kEncoderLeftB,
                                      pins::kEncoderRightA, pins::kEncoderRightB};
  for (const unsigned line : lines) {
    drive(line, false);
  }
  const std::array<rpi::Pull, 4> pulls{};
  auto edges = os->open_inputs(lines.data(), pulls.data(), lines.size(), true);
  ASSERT_NE(edges, nullptr);
  std::atomic<int> error{0};
  rpi::EncoderCounter counter(*os, std::make_unique<Recording>(std::move(edges), error), {});
  // 設計の上限（左右の合計で毎秒 6,000 件）で、実物の車輪と同じく等間隔に入れる。
  // まとめて入れると、同じ線の2件をカーネルが1件にまとめる。遅れても、間隔は詰めない。
  // CI の仮想マシンは、カーネルのスレッドだけが数 ms 止まることがある。その間に同じ線へ
  // 入れないように、数え終わっていないものが2件（別の線）を超えたら待つ
  auto last = std::chrono::steady_clock::now();
  std::int64_t driven = 0;
  int held = 0;
  const auto behind = [&] { return driven - counter.left() + counter.right() > 1; };
  const auto drive_in_turn = [&](unsigned line, bool high) {
    while (std::chrono::steady_clock::now() - last < std::chrono::microseconds(167)) {
    }
    held += behind() ? 1 : 0;
    while (behind() && std::chrono::steady_clock::now() - last < std::chrono::seconds(1)) {
    }
    ++driven;
    drive(line, high);
    last = std::chrono::steady_clock::now();
  };
  for (int turn = 0; turn < 250; ++turn) {
    for (const bool high : {true, false}) {
      for (const std::size_t line : {0u, 3u, 1u, 2u}) {
        drive_in_turn(lines.at(line), high);
      }
    }
  }
  // 数えるスレッドが止まったのか、混んだ機械で遅れただけなのかを、かかった時間で見分ける
  const auto written = std::chrono::steady_clock::now();
  while (counter.right() != -1000 &&
         std::chrono::steady_clock::now() - written < std::chrono::seconds(2)) {
    std::this_thread::sleep_for(milliseconds(1));
  }
  std::cout << "held=" << held
            << " drain_ms=" << (std::chrono::steady_clock::now() - written) / milliseconds(1)
            << '\n';
  std::this_thread::sleep_for(milliseconds(30));
  EXPECT_EQ(counter.left(), 1000);
  EXPECT_EQ(counter.right(), -1000);
  EXPECT_EQ(counter.errors(), 0u);
  EXPECT_TRUE(counter.ok(os->now()));
  EXPECT_EQ(error, 0) << std::strerror(error);
}

}  // namespace
}  // namespace robot_base
