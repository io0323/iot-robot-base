#include "robot_base/hal/rpi/encoder.hpp"

#include <gtest/gtest.h>

#include "fake_os.hpp"

namespace robot_base {
namespace {

namespace rpi = hal::rpi;
namespace pins = hal::rpi::pins;

constexpr std::array<unsigned, 4> kLines{pins::kEncoderLeftA, pins::kEncoderLeftB,
                                         pins::kEncoderRightA, pins::kEncoderRightB};

class EncoderTest : public ::testing::Test {
 protected:
  void open(const rpi::RpiConfig& config = test::rpi_config()) {
    const std::array<rpi::Pull, 4> pulls{};
    counter = std::make_unique<rpi::EncoderCounter>(
        os, os.open_inputs(kLines.data(), pulls.data(), kLines.size(), true), config);
  }
  // 片方の車輪を、エッジの数だけ回す。A相が先なら正。lost 番目は届かない
  void turn(std::size_t side, int edges, int lost = -1) {
    const std::lock_guard lock(board.edges_mutex);
    for (int i = 0; i < std::abs(edges); ++i) {
      phase[side] += edges > 0 ? 1 : 3;
      // 00 → 10 → 11 → 01 → 00。変わった方の線だけがエッジになる
      const int state = phase[side] % 4;
      const bool a = state == 1 || state == 2, b = state == 2 || state == 3;
      const bool a_changed = edges > 0 ? state % 2 == 1 : state % 2 == 0;
      ++sequence;
      if (i != lost) {
        board.edges.push_back(
            {kLines[2 * side + (a_changed ? 0 : 1)], a_changed ? a : b, sequence});
      }
    }
  }
  void drain() {
    for (int i = 0; i < 5000; ++i) {
      {
        const std::lock_guard lock(board.edges_mutex);
        if (board.edges.empty()) {
          break;
        }
      }
      std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    // 取り出した分を、数え終えるまで待つ。番号の飛びを待つ時間も過ぎさせる
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
    board.clock.advance(std::chrono::milliseconds(10));
    std::this_thread::sleep_for(std::chrono::milliseconds(20));
  }
  [[nodiscard]] bool ok() const { return counter->ok(board.clock.now()); }

  test::Board board;
  test::FakeOs os{board};
  std::array<int, 2> phase{};
  std::uint32_t sequence{0};
  std::unique_ptr<rpi::EncoderCounter> counter;
};

TEST_F(EncoderTest, CountsEveryEdgeInBothDirections) {
  open();
  turn(0, 1204);
  turn(1, -300);
  turn(0, -4);
  drain();
  EXPECT_EQ(counter->left(), 1200);
  EXPECT_EQ(counter->right(), -300);
  EXPECT_EQ(counter->errors(), 0u);
  EXPECT_TRUE(ok());
}

TEST_F(EncoderTest, TheDirectionCanBeInverted) {
  rpi::RpiConfig config = test::rpi_config();
  config.encoder_right_inverted = true;
  open(config);
  turn(0, 10);
  turn(1, 10);
  drain();
  EXPECT_EQ(counter->left(), 10);
  EXPECT_EQ(counter->right(), -10);
}

TEST_F(EncoderTest, OneLostEdgeIsCountedButDoesNotStop) {
  open();
  turn(0, 10, 4);
  drain();
  EXPECT_GE(counter->errors(), 1u);
  // 失った1つと、次に A 相が来るまでの向きの誤り（1つで2つ分）と、合わせ直す1つ
  EXPECT_NEAR(static_cast<double>(counter->left()), 10.0, 4.0);
  EXPECT_TRUE(ok());
}

// 線ごとのスレッドが積む順番は、割り込みの順番と違うことがある（gpio-sim で見つけた）
TEST_F(EncoderTest, SwappedDeliveryIsPutBackInOrder) {
  open();
  {
    const std::lock_guard lock(board.edges_mutex);
    std::vector<rpi::EdgeEvent> edges;
    for (std::uint32_t i = 0; i < 400; ++i) {
      const bool rising = i % 4 < 2;
      edges.push_back({kLines[i % 2], rising, ++sequence});
    }
    // 隣どうし、3つ離れた所、まとめて読む境目をまたぐ所
    for (std::size_t i = 0; i + 8 < edges.size(); i += 8) {
      std::swap(edges[i], edges[i + 1]);
      std::swap(edges[i + 3], edges[i + 6]);
    }
    std::swap(edges[63], edges[64]);
    board.edges.assign(edges.begin(), edges.end());
  }
  drain();
  EXPECT_EQ(counter->left(), 400);
  EXPECT_EQ(counter->errors(), 0u);
  EXPECT_TRUE(ok());
}

TEST(EdgeSorter, WaitsBrieflyThenCountsTheLoss) {
  rpi::EdgeSorter sorter;
  const rpi::Clock::time_point start{std::chrono::seconds(1)};
  rpi::EdgeEvent event;
  std::uint32_t lost = 0;
  // 最初の番号が来ていなければ、最初の取りこぼしとして待つ
  EXPECT_TRUE(sorter.push({17, true, 2}, start));
  EXPECT_FALSE(sorter.take(start, event, lost));
  EXPECT_TRUE(sorter.push({27, true, 1}, start));
  EXPECT_TRUE(sorter.take(start, event, lost));
  EXPECT_EQ(event.sequence, 1u);
  EXPECT_TRUE(sorter.take(start, event, lost));
  EXPECT_EQ(lost, 0u);
  EXPECT_TRUE(sorter.push({17, false, 5}, start));
  EXPECT_FALSE(sorter.take(start + std::chrono::milliseconds(4), event, lost));
  EXPECT_TRUE(sorter.take(start + std::chrono::milliseconds(5), event, lost));
  EXPECT_EQ(lost, 2u);
  // 後から届いた分を、二重に数えない
  EXPECT_TRUE(sorter.push({17, false, 4}, start));
  EXPECT_FALSE(sorter.take(start, event, lost));
  // いっぱいになったら、待たずに進める
  for (std::uint32_t i = 0; i < 16; ++i) {
    EXPECT_TRUE(sorter.push({17, true, 8 + i}, start));
  }
  EXPECT_FALSE(sorter.push({17, true, 24}, start));
  EXPECT_TRUE(sorter.take(start, event, lost));
  EXPECT_EQ(event.sequence, 8u);
  EXPECT_EQ(lost, 4u);
}

TEST_F(EncoderTest, RepeatedErrorsAreAFaultUntilTheyStop) {
  open();
  turn(0, 4);
  sequence += 100;  // カーネルの待ち行列があふれた
  turn(0, 4);
  drain();
  EXPECT_FALSE(ok());
  for (int i = 0; i < 10; ++i) {
    board.clock.advance(std::chrono::milliseconds(50));
    turn(0, 4);
    drain();
  }
  EXPECT_TRUE(ok());
}

TEST_F(EncoderTest, RepeatingTheSameEdgeIsAFault) {
  open();
  {
    const std::lock_guard lock(board.edges_mutex);
    for (std::uint32_t i = 1; i <= 20; ++i) {
      board.edges.push_back({pins::kEncoderLeftA, true, i});
    }
  }
  drain();
  EXPECT_EQ(counter->left(), 1);
  EXPECT_FALSE(ok());
}

TEST_F(EncoderTest, AReadErrorStaysAFault) {
  open();
  drain();
  EXPECT_TRUE(ok());
  board.edges_fail = true;
  drain();
  EXPECT_FALSE(ok());
  board.edges_fail = false;
  drain();
  EXPECT_FALSE(ok());
}

TEST_F(EncoderTest, AStoppedThreadIsAFault) {
  open();
  drain();
  board.edges_fail = true;  // スレッドを終わらせ、最後に動いた時刻だけを残す
  drain();
  board.clock.advance(std::chrono::milliseconds(200));
  EXPECT_FALSE(ok());
}

// 左右の合計で毎秒 6,000 件。開発機の値なので、Pi 4 で足りる根拠にはしない
TEST_F(EncoderTest, KeepsUpWithSixThousandEdgesPerSecond) {
  open();
  const auto start = std::chrono::steady_clock::now();
  for (int i = 0; i < 300; ++i) {
    std::this_thread::sleep_until(start + std::chrono::milliseconds(10 * i));
    turn(0, 30);
    turn(1, 30);
  }
  drain();
  EXPECT_EQ(counter->left(), 9000);
  EXPECT_EQ(counter->right(), 9000);
  EXPECT_EQ(counter->errors(), 0u);
}

}  // namespace
}  // namespace robot_base
