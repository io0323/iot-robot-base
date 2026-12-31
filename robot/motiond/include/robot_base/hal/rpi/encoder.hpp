#pragma once

#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <thread>

#include "robot_base/hal/rpi/os.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"

namespace robot_base::hal::rpi {

// A相とB相の1組。1つのエッジで、位置が1つ動く
class Quadrature {
 public:
  void reset(bool a, bool b) {
    a_ = a;
    b_ = b;
  }
  // 位置の動き。同じ線で同じ向きのエッジが続く、ありえない順番なら 0
  int step(bool is_a, bool rising);

 private:
  bool a_{false}, b_{false};
};

// 続いた誤りを見つける。1回の取りこぼしは、車輪の 0.2 mm ほどなので止めない
class ErrorWindow {
 public:
  void add(std::uint32_t errors, Clock::time_point now);
  [[nodiscard]] bool failed(Clock::time_point now) const { return now < failed_until_; }

 private:
  Clock::time_point since_{}, failed_until_{};
  std::uint32_t count_{0};
};

// 通し番号の順に並べ直す。
// カーネルは、割り込みで番号を付けてから、線ごとの別のスレッドで列に積む。
// A相とB相が入れ替わって届くと、向きを逆に数え、取りこぼしとも見誤る
class EdgeSorter {
 public:
  // いっぱいなら false。take で取り出してから、もう一度渡す
  bool push(const EdgeEvent& event, Clock::time_point now);
  // 次の番号があれば取り出す。待っても来ない番号は、lost に数えて飛ばす
  bool take(Clock::time_point now, EdgeEvent& event, std::uint32_t& lost);

 private:
  static constexpr std::size_t kSize = 16;
  std::array<EdgeEvent, kSize> waiting_{};
  std::size_t size_{0};
  std::uint32_t next_{1};  // カーネルの番号は 1 から始まる
  Clock::time_point since_{};
};

// 専用のスレッドで、左右のエンコーダーのエッジを数える
class EncoderCounter {
 public:
  EncoderCounter(Os& os, std::unique_ptr<Inputs> inputs, const RpiConfig& config);
  ~EncoderCounter();
  EncoderCounter(const EncoderCounter&) = delete;
  EncoderCounter& operator=(const EncoderCounter&) = delete;

  [[nodiscard]] std::int64_t left() const { return counts_[0]; }
  [[nodiscard]] std::int64_t right() const { return counts_[1]; }
  // 数えるスレッドが止まっていないか、誤りが続いていないか
  [[nodiscard]] bool ok(Clock::time_point now) const;
  [[nodiscard]] std::uint32_t errors() const { return errors_; }
  std::thread& thread() { return thread_; }

 private:
  static constexpr std::size_t kBatch = 64;
  void run();
  std::uint32_t drain(Clock::time_point now);
  std::uint32_t count(const EdgeEvent& event);

  Os& os_;
  std::unique_ptr<Inputs> inputs_;
  std::array<int, 2> sign_;
  std::array<Quadrature, 2> phases_;
  EdgeSorter sorter_;
  std::array<EdgeEvent, kBatch> events_{};

  std::array<std::atomic<std::int64_t>, 2> counts_{};
  std::atomic<std::uint32_t> errors_{0};
  std::atomic<bool> stopping_{false}, failed_{false};
  std::atomic<Clock::rep> alive_at_{0};
  std::thread thread_;
};

}  // namespace robot_base::hal::rpi
