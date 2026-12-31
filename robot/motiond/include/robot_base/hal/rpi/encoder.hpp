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
  std::uint32_t count(const EdgeEvent& event);

  Os& os_;
  std::unique_ptr<Inputs> inputs_;
  std::array<int, 2> sign_;
  std::array<Quadrature, 2> phases_;
  std::uint32_t last_sequence_{0};
  bool first_{true};
  std::array<EdgeEvent, kBatch> events_{};

  std::array<std::atomic<std::int64_t>, 2> counts_{};
  std::atomic<std::uint32_t> errors_{0};
  std::atomic<bool> stopping_{false}, failed_{false};
  std::atomic<Clock::rep> alive_at_{0};
  std::thread thread_;
};

}  // namespace robot_base::hal::rpi
