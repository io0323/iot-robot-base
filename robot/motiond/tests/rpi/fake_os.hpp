#pragma once

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "robot_base/hal/rpi/os.hpp"
#include "robot_base/hal/rpi/pins.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"
#include "robot_base/hal/rpi/sht31.hpp"

namespace robot_base::test {

namespace rpi = hal::rpi;
namespace pins = hal::rpi::pins;
using std::chrono::milliseconds;
using Bytes = std::vector<std::uint8_t>;

inline rpi::RpiConfig rpi_config() {
  rpi::RpiConfig config;
  config.imu_axes = {{{0, 1.0}, {1, 1.0}, {2, 1.0}}};
  config.pan_center_us = config.tilt_center_us = 1500;
  config.us_per_deg = 10;
  return config;
}

// 部品の故障の種類
enum class Fault { None, Missing, Stuck, NoUpdate };

class Clock {
 public:
  [[nodiscard]] rpi::Clock::time_point now() const {
    return rpi::Clock::time_point(milliseconds(ms_.load()));
  }
  void advance(milliseconds duration) { ms_ += duration.count(); }

 private:
  std::atomic<std::int64_t> ms_{100'000};
};

// I2C の1つの部品。書かれた値を覚え、読まれたら答える
class Device {
 public:
  explicit Device(const Clock& time) : clock(time) {}
  Device(const Device&) = delete;
  Device& operator=(const Device&) = delete;
  virtual ~Device() = default;
  [[nodiscard]] virtual bool answers(std::uint8_t address) const = 0;
  virtual void write(const Bytes& data) = 0;
  virtual bool read(const Bytes& reg, Bytes& data) = 0;

  const Clock& clock;
  Fault fault{Fault::None};
};

class FakePca9685 : public Device {
 public:
  using Device::Device;
  [[nodiscard]] bool answers(std::uint8_t address) const override {
    return address == pins::kPca9685 || (address == 0x70 && (regs[0] & 1u) != 0);
  }
  void write(const Bytes& data) override {
    for (std::size_t i = 1; i < data.size(); ++i) {
      const auto reg = static_cast<std::uint8_t>(data[0] + i - 1);
      if (reg == 0xFE && (regs[0] & 0x10u) == 0) {
        continue;  // 発振中は、周期を変えられない
      }
      regs[reg] = data[i];
      if (reg >= 0xFA && reg <= 0xFD) {
        for (unsigned channel = 0; channel < 16; ++channel) {
          regs[static_cast<std::uint8_t>(6 + 4 * channel + (reg - 0xFA))] = data[i];
        }
      }
    }
  }
  bool read(const Bytes& reg, Bytes& data) override {
    for (std::size_t i = 0; i < data.size(); ++i) {
      data[i] = regs[static_cast<std::uint8_t>(reg[0] + i)];
    }
    return true;
  }
  // 電源が一瞬落ちたとき
  void power_cycle() {
    regs.fill(0);
    regs[0] = 0x11;
    for (unsigned channel = 0; channel < 16; ++channel) {
      regs[9 + 4 * channel] = 0x10;
    }
  }
  [[nodiscard]] bool high(unsigned channel) const {
    return (regs[7 + 4 * channel] & 0x10u) != 0 && (regs[9 + 4 * channel] & 0x10u) == 0;
  }
  // 信号の長さ。止まっていれば 0
  [[nodiscard]] double pulse_us(unsigned channel) const {
    const std::size_t base = 8 + 4 * channel;
    const bool stopped = (regs[base + 1] & 0x10u) != 0 || (regs[0] & 0x10u) != 0;
    return stopped ? 0.0 : (regs[base] + 256.0 * regs[base + 1]) * (regs[0xFE] + 1) / 25.0;
  }

  std::array<std::uint8_t, 256> regs{};
};

class FakeRange : public Device {
 public:
  FakeRange(const Clock& time, const FakePca9685& power, unsigned channel)
      : Device(time), power_(power), channel_(channel) {}
  [[nodiscard]] bool powered() const { return xshut_broken || power_.high(channel_); }
  [[nodiscard]] bool answers(std::uint8_t target) const override {
    if (!powered()) {
      address = pins::kRangeDefault;
      running = false;
    }
    return powered() && target == address;
  }
  void write(const Bytes& data) override {
    const unsigned reg = data[0] * 256u + data[1];
    if (reg == 0x0001 && data.size() == 3) {
      address = data[2];
    } else if (reg == 0x0087) {
      running = data[2] == 0x40;
      next_at_ = clock.now() + milliseconds(33);
    } else if (reg == 0x0086 && ready()) {
      next_at_ = clock.now() + milliseconds(33);
    }
  }
  bool read(const Bytes& reg_bytes, Bytes& data) override {
    const unsigned reg = reg_bytes[0] * 256u + reg_bytes[1];
    std::fill(data.begin(), data.end(), std::uint8_t{0});
    if (reg == 0x010F) {
      data = {model_high, 0xCC};
    } else if (reg == 0x00E5) {
      data[0] = 0x03;
    } else if (reg == 0x00DE) {
      data = {0x01, 0x40};
    } else if (reg == 0x0031) {
      data[0] = ready() ? 1 : 0;
    } else if (reg == 0x0089) {
      data[0] = status;
      data[13] = static_cast<std::uint8_t>(distance_mm >> 8u);
      data[14] = static_cast<std::uint8_t>(distance_mm & 0xFFu);
    }
    return true;
  }
  [[nodiscard]] bool ready() const {
    return running && fault != Fault::NoUpdate && clock.now() >= next_at_;
  }

  mutable std::uint8_t address{pins::kRangeDefault};
  mutable bool running{false};
  bool xshut_broken{false};
  std::uint8_t model_high{0xEA}, status{9};
  std::uint16_t distance_mm{500};

 private:
  const FakePca9685& power_;
  unsigned channel_;
  rpi::Clock::time_point next_at_{};
};

class FakeImu : public Device {
 public:
  using Device::Device;
  [[nodiscard]] bool answers(std::uint8_t address) const override {
    return address == pins::kIcm42688;
  }
  void write(const Bytes& data) override {
    regs[data[0]] = data[1];
    if (data[0] == 0x16) {
      running = data[1] == 0x40;
      read_until_ = clock.now();
    }
  }
  bool read(const Bytes& reg, Bytes& data) override {
    if (reg[0] == 0x75) {
      data[0] = identity;
    } else if (reg[0] == 0x2E) {
      const auto bytes = static_cast<std::size_t>(waiting()) * 16;
      data = {static_cast<std::uint8_t>(bytes >> 8u), static_cast<std::uint8_t>(bytes & 0xFFu)};
    } else if (reg[0] == 0x30) {
      for (std::size_t at = 0; at + 16 <= data.size(); at += 16) {
        packet(&data[at]);
        read_until_ += milliseconds(5);
      }
    }
    return true;
  }
  [[nodiscard]] std::int64_t waiting() const {
    return running && fault != Fault::NoUpdate ? (clock.now() - read_until_) / milliseconds(5) : 0;
  }

  std::array<std::uint8_t, 256> regs{};
  std::uint8_t identity{0x47};
  bool running{false}, frozen{false};
  // 部品の軸での、加速度と角速度の生の値
  std::array<std::int16_t, 6> raw{0, 0, 8192, 0, 0, 0};

 private:
  void packet(std::uint8_t* out) {
    out[0] = 0x68;
    std::array<std::int16_t, 6> values = raw;
    values[0] = static_cast<std::int16_t>(values[0] + (frozen ? 0 : ++noise_ % 2));
    for (std::size_t i = 0; i < values.size(); ++i) {
      const auto bits = static_cast<std::uint16_t>(values[i]);
      out[1 + 2 * i] = static_cast<std::uint8_t>(bits >> 8u);
      out[2 + 2 * i] = static_cast<std::uint8_t>(bits & 0xFFu);
    }
  }
  rpi::Clock::time_point read_until_{};
  int noise_{0};
};

class FakeIna219 : public Device {
 public:
  using Device::Device;
  [[nodiscard]] bool answers(std::uint8_t address) const override {
    return address == pins::kIna219;
  }
  void write(const Bytes& data) override { config = {data[1], data[2]}; }
  bool read(const Bytes& reg, Bytes& data) override {
    data = {0, 0};
    if (reg[0] == 0) {
      data = config;
    } else if (reg[0] == 2) {
      const bool ready = fault != Fault::NoUpdate && clock.now() >= next_at_;
      const unsigned value = (millivolts / 4u) * 8u + (ready ? 2u : 0u);
      data = {static_cast<std::uint8_t>(value >> 8u), static_cast<std::uint8_t>(value & 0xFFu)};
    } else if (reg[0] == 1) {
      const auto value = static_cast<std::uint16_t>(milliamps * 10);
      data = {static_cast<std::uint8_t>(value >> 8u), static_cast<std::uint8_t>(value & 0xFFu)};
    } else if (reg[0] == 3) {
      next_at_ = clock.now() + milliseconds(69);
    }
    return true;
  }
  Bytes config{0x39, 0x9F};
  unsigned millivolts{7800};
  int milliamps{-250};

 private:
  rpi::Clock::time_point next_at_{};
};

class FakeSht31 : public Device {
 public:
  using Device::Device;
  [[nodiscard]] bool answers(std::uint8_t address) const override {
    return address == pins::kSht31;
  }
  void write(const Bytes& /*data*/) override { ready_at_ = clock.now() + milliseconds(15); }
  bool read(const Bytes& /*reg*/, Bytes& data) override {
    if (fault == Fault::NoUpdate || clock.now() < ready_at_) {
      return false;
    }
    data = {0x66, 0x66, 0, 0x80, 0x00, 0};
    data[2] = rpi::Sht31::crc(&data[0], 2);
    data[5] = static_cast<std::uint8_t>(rpi::Sht31::crc(&data[3], 2) ^ (corrupt ? 1u : 0u));
    return true;
  }
  bool corrupt{false};

 private:
  rpi::Clock::time_point ready_at_{};
};

// 同じ機体の部品。プロセスが再起動しても残る
struct Board {
  Clock clock;
  FakePca9685 pca{clock};
  FakeRange front_left{clock, pca, pins::kXshutFrontLeft};
  FakeRange front_right{clock, pca, pins::kXshutFrontRight};
  FakeRange rear{clock, pca, pins::kXshutRear};
  FakeImu imu{clock};
  FakeIna219 ina{clock};
  FakeSht31 sht{clock};
  std::array<Device*, 7> devices{&pca, &front_left, &front_right, &rear, &imu, &ina, &sht};

  std::array<double, 2> duty{};
  std::map<unsigned, bool> lines;  // 出力の線の、今の値
  std::array<bool, 5> inputs{false, false, false, false, true};
  std::vector<std::string> log;
  std::string fail_open, fail_next;  // 失敗させる操作の名前
  bool inputs_fail{false};

  std::mutex edges_mutex;
  std::deque<rpi::EdgeEvent> edges;
  std::atomic<bool> edges_fail{false}, edges_hang{false};

  // I2C を、放すまで固まらせる
  std::mutex hang_mutex;
  std::condition_variable hang_changed;
  bool hang{false}, hanging{false};

  Board() { pca.power_cycle(); }
  bool act(const std::string& name) {
    log.push_back(name);
    if (fail_next == name) {
      fail_next.clear();
      return false;
    }
    return true;
  }
  void set_hang(bool value) {
    const std::lock_guard lock(hang_mutex);
    hang = value;
    hang_changed.notify_all();
  }
};

class FakePwm : public rpi::Pwm {
 public:
  explicit FakePwm(Board& board) : board_(board) {}
  bool set_duty(std::size_t channel, double ratio) override {
    const bool ok = board_.act("pwm" + std::to_string(channel) + (ratio == 0.0 ? "=0" : "=on"));
    if (ok) {
      board_.duty[channel] = ratio;
    }
    return ok;
  }

 private:
  Board& board_;
};

class FakeOutputs : public rpi::Outputs {
 public:
  FakeOutputs(Board& board, std::vector<unsigned> lines)
      : board_(board), lines_(std::move(lines)) {}
  bool set(const bool* high, std::size_t count) override {
    if (!board_.act(lines_.size() == 1 ? "heartbeat" : "direction")) {
      return false;
    }
    for (std::size_t i = 0; i < count; ++i) {
      board_.lines[lines_.at(i)] = high[i];
    }
    return count == lines_.size();
  }

 private:
  Board& board_;
  std::vector<unsigned> lines_;
};

class FakeInputs : public rpi::Inputs {
 public:
  FakeInputs(Board& board, bool edges) : board_(board), edges_(edges) {}
  bool read(bool* high, std::size_t count) override {
    if (edges_) {
      std::fill_n(high, count, false);
      return true;
    }
    std::copy_n(board_.inputs.begin(), count, high);
    return !board_.inputs_fail;
  }
  int wait_edges(rpi::EdgeEvent* events, std::size_t capacity, milliseconds timeout) override {
    if (board_.edges_fail) {
      return -1;
    }
    std::unique_lock lock(board_.edges_mutex);
    std::size_t size = 0;
    while (size < capacity && !board_.edges.empty()) {
      events[size++] = board_.edges.front();
      board_.edges.pop_front();
    }
    lock.unlock();
    if (size == 0) {
      std::this_thread::sleep_for(std::min(timeout, milliseconds(1)));
    }
    return static_cast<int>(size);
  }

 private:
  Board& board_;
  bool edges_;
};

class FakeI2c : public rpi::I2c {
 public:
  explicit FakeI2c(Board& board) : board_(board) {}
  bool transfer(std::uint8_t address, const std::uint8_t* out, std::size_t out_size,
                std::uint8_t* in, std::size_t in_size) override {
    {
      std::unique_lock lock(board_.hang_mutex);
      board_.hanging = board_.hang;
      board_.hang_changed.notify_all();
      board_.hang_changed.wait(lock, [this] { return !board_.hang; });
      board_.hanging = false;
    }
    Device* found = nullptr;
    for (Device* device : board_.devices) {
      if (device->fault == Fault::Missing || !device->answers(address)) {
        continue;
      }
      if (device->fault == Fault::Stuck) {
        board_.clock.advance(milliseconds(10));
        return false;
      }
      collisions += found != nullptr ? 1 : 0;
      found = device;
    }
    if (found == nullptr) {
      return false;
    }
    const Bytes sent(out, out + out_size);
    if (in_size == 0) {
      found->write(sent);
      return true;
    }
    Bytes data(in_size);
    if (!found->read(sent, data)) {
      return false;
    }
    std::copy(data.begin(), data.end(), in);
    return true;
  }
  static inline int collisions = 0;

 private:
  Board& board_;
};

class FakeOs : public rpi::Os {
 public:
  explicit FakeOs(Board& board) : board_(board) {}
  std::unique_ptr<rpi::Pwm> open_pwm() override {
    if (!open("pwm")) {
      return nullptr;
    }
    board_.duty = {};
    board_.log.emplace_back("pwm0=0");
    board_.log.emplace_back("pwm1=0");
    return std::make_unique<FakePwm>(board_);
  }
  std::unique_ptr<rpi::Outputs> open_outputs(const unsigned* lines, std::size_t count) override {
    if (!open(count == 1 ? "heartbeat" : "direction")) {
      return nullptr;
    }
    for (std::size_t i = 0; i < count; ++i) {
      board_.lines[lines[i]] = false;
    }
    return std::make_unique<FakeOutputs>(board_, std::vector<unsigned>(lines, lines + count));
  }
  std::unique_ptr<rpi::Inputs> open_inputs(const unsigned* lines, const rpi::Pull* pulls,
                                           std::size_t count, bool edges) override {
    for (std::size_t i = 0; i < count; ++i) {
      pull[lines[i]] = pulls[i];
    }
    return open(edges ? "encoder" : "inputs") ? std::make_unique<FakeInputs>(board_, edges)
                                              : nullptr;
  }
  std::unique_ptr<rpi::I2c> open_i2c() override {
    return open("i2c") ? std::make_unique<FakeI2c>(board_) : nullptr;
  }
  [[nodiscard]] rpi::Clock::time_point now() const override { return board_.clock.now(); }

  std::map<unsigned, rpi::Pull> pull;

 private:
  bool open(const std::string& name) {
    board_.log.push_back("open " + name);
    return board_.fail_open != name;
  }
  Board& board_;
};

}  // namespace robot_base::test
