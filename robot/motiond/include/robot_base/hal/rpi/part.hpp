#pragma once

#include <array>
#include <cstdint>

#include "robot_base/hal/rpi/os.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::hal::rpi {

// 1つのアドレスへの読み書き。レジスターの番号は8ビット
class Registers {
 public:
  Registers(I2c& bus, std::uint8_t address) : bus_(bus), address_(address) {}
  bool write(std::uint8_t reg, std::uint8_t value);
  bool write16(std::uint8_t reg, std::uint16_t value);
  bool read(std::uint8_t reg, std::uint8_t* data, std::size_t size);
  bool send(const std::uint8_t* data, std::size_t size) {
    return bus_.transfer(address_, data, size, nullptr, 0);
  }
  bool receive(std::uint8_t* data, std::size_t size) {
    return bus_.transfer(address_, nullptr, 0, data, size);
  }

 private:
  I2c& bus_;
  std::uint8_t address_;
};

// 初期化できただけや、値を待っている間は Waiting。Done
// は、新しい値か、正しい設定を確かめられたときだけ。
// 初期化だけで直ったとみなすと、値の出ない部品が、故障と復帰を繰り返して見える
enum class Step { Failed, Waiting, Done };

// I2C の部品。待つ必要があれば、待たずに戻って次の周で続ける
class Part {
 public:
  Part() = default;
  Part(const Part&) = delete;
  Part& operator=(const Part&) = delete;
  virtual ~Part() = default;
  // 通信に失敗した、部品が違う、値が更新されない、のどれかなら Failed
  virtual Step step(Clock::time_point now, SlowReadings& readings) = 0;
  // 次の step を、初期化から始める
  virtual void restart() = 0;
};

// 1つの部品の故障で、ほかの部品の計測を遅らせない
class PartRunner {
 public:
  explicit PartRunner(Part& part) : part_(part) {}
  // 故障した部品を呼ぶのは、1周に1つまで。呼んだら、retry_used を true にする
  void step(const Os& os, SlowReadings& readings, bool& retry_used);
  [[nodiscard]] bool failed() const { return failed_; }

 private:
  Part& part_;
  int failures_{0};
  bool failed_{false};
  Clock::time_point retry_at_{};
};

}  // namespace robot_base::hal::rpi
