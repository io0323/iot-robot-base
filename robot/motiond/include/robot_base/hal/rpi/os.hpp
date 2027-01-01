#pragma once

#include <array>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <memory>

namespace robot_base::hal::rpi {

using Clock = std::chrono::steady_clock;

struct EdgeEvent {
  unsigned pin{0};
  bool rising{false};
  // 線の全部を通した番号。飛んでいれば、取りこぼしている
  std::uint32_t sequence{0};
};

enum class Pull { None, Up, Down };

// 1つの要求で取った出力の線。並びは、取ったときの順番
class Outputs {
 public:
  Outputs() = default;
  Outputs(const Outputs&) = delete;
  Outputs& operator=(const Outputs&) = delete;
  virtual ~Outputs() = default;
  virtual bool set(const bool* high, std::size_t count) = 0;
};

class Inputs {
 public:
  Inputs() = default;
  Inputs(const Inputs&) = delete;
  Inputs& operator=(const Inputs&) = delete;
  virtual ~Inputs() = default;
  virtual bool read(bool* high, std::size_t count) = 0;
  // 届いた数を返す。時間切れは 0、失敗は -1
  virtual int wait_edges(EdgeEvent* events, std::size_t capacity,
                         std::chrono::milliseconds timeout) = 0;
};

// 2チャンネルの PWM。開いたときは、どちらも 0 で動いている
class Pwm {
 public:
  Pwm() = default;
  Pwm(const Pwm&) = delete;
  Pwm& operator=(const Pwm&) = delete;
  virtual ~Pwm() = default;
  virtual bool set_duty(std::size_t channel, double ratio) = 0;
};

class I2c {
 public:
  I2c() = default;
  I2c(const I2c&) = delete;
  I2c& operator=(const I2c&) = delete;
  virtual ~I2c() = default;
  // 書いてから、間を空けずに読む。どちらかの長さが 0 なら、片方だけ。待つ時間には上限がある
  virtual bool transfer(std::uint8_t address, const std::uint8_t* out, std::size_t out_size,
                        std::uint8_t* in, std::size_t in_size) = 0;
};

// OS との境目。開けなければ空を返す
class Os {
 public:
  Os() = default;
  Os(const Os&) = delete;
  Os& operator=(const Os&) = delete;
  virtual ~Os() = default;
  virtual std::unique_ptr<Pwm> open_pwm() = 0;
  // 取ったときの出力は、すべて Low
  virtual std::unique_ptr<Outputs> open_outputs(const unsigned* pins, std::size_t count) = 0;
  virtual std::unique_ptr<Inputs> open_inputs(const unsigned* pins, const Pull* pulls,
                                              std::size_t count, bool edges) = 0;
  virtual std::unique_ptr<I2c> open_i2c() = 0;
  [[nodiscard]] virtual Clock::time_point now() const { return Clock::now(); }
};

}  // namespace robot_base::hal::rpi
