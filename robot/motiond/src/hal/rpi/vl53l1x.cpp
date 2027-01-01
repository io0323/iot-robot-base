#include "robot_base/hal/rpi/vl53l1x.hpp"

#include <algorithm>

#include "robot_base/core/constants.hpp"
#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base::hal::rpi {
namespace {

constexpr std::uint16_t kDeviceAddress = 0x0001, kVhvLoopBound = 0x0008, kVhvStart = 0x000B;
constexpr std::uint16_t kConfigStart = 0x002D, kDataReady = 0x0031, kPhaseCalTimeout = 0x004B;
constexpr std::uint16_t kTimeoutA = 0x005E, kPeriodA = 0x0060, kTimeoutB = 0x0061;
constexpr std::uint16_t kPeriodB = 0x0063, kValidPhaseHigh = 0x0069, kInterval = 0x006C;
constexpr std::uint16_t kWindow = 0x0078, kInitialPhase = 0x007A, kInterruptClear = 0x0086;
constexpr std::uint16_t kModeStart = 0x0087, kResult = 0x0089, kOscillator = 0x00DE;
constexpr std::uint16_t kSystemStatus = 0x00E5, kModelId = 0x010F;

constexpr std::array<std::uint8_t, 91> kDefaults{
#include "vl53l1x_config.inc"
};
constexpr std::uint8_t kStart = 0x40, kStop = 0x00;
constexpr std::array<std::uint8_t, 2> kModel{0xEA, 0xCC};
constexpr unsigned kPeriodMs = 33;

constexpr std::chrono::milliseconds kShutdownWait{2}, kBootWait{2}, kBootLimit{50};
constexpr std::chrono::milliseconds kCalibrationLimit{1000};
constexpr std::chrono::milliseconds kStale{core::constants::safety::kRangeStaleMs};

}  // namespace

Vl53l1x::Vl53l1x(I2c& bus, Pca9685& power, unsigned channel, std::uint8_t address, Vl53l1x*& waking,
                 Range& range)
    : bus_(bus),
      power_(power),
      channel_(channel),
      address_(address),
      waking_(waking),
      range_(range) {}

bool Vl53l1x::classify(std::uint8_t status, std::uint16_t distance_mm, Range& range) {
  switch (status & 0x1Fu) {
    case 9:  // 正しく測れた
    case 6:  // ばらつきが大きい
    case 7:  // 遠くの物が近く見えている疑い。近い方に倒す
      range = {Range::Kind::Measured, distance_mm / 1000.0};
      return true;
    case 8:  // 測れる最短より近い
      range = {Range::Kind::Measured, 0.0};
      return true;
    case 4:  // 戻る光が弱い
    case 5:  // 測れる範囲より遠い
      range = {Range::Kind::OutOfRange, 0.0};
      return true;
    default:
      return false;
  }
}

void Vl53l1x::restart() {
  // 初期アドレスを空けて、ほかの部品を起こせるようにする
  static_cast<void>(power_.set_xshut(channel_, false));
  power_down();
}

void Vl53l1x::power_down() {
  if (waking_ == this) {
    waking_ = nullptr;
  }
  state_ = State::Off;
  range_ = Range{};
  measured_at_.reset();
}

Step Vl53l1x::step(Clock::time_point now, SlowReadings& /*readings*/) {
  if (state_ != State::Off && (!power_.ready() || power_.generation() != generation_)) {
    power_down();
  }
  if (!power_.ready()) {
    // XSHUT を動かせないのは PCA9685 の故障。この部品の故障とは数えない
    return Step::Waiting;
  }
  if (measured_at_ && now - *measured_at_ > kStale) {
    // 故障した1個の古い時刻で、ほかの2個の値まで古く見せない
    range_ = Range{};
    measured_at_.reset();
  }
  if (now < next_at_) {
    return Step::Waiting;
  }
  switch (state_) {
    case State::Off:
    case State::Shutdown:
      return wake(now);
    case State::Booting:
      return find(now);
    case State::Configuring:
      return configure(now);
    case State::Calibrating:
      return calibrate(now);
    case State::Running:
      return measure(now);
  }
  return Step::Failed;
}

Step Vl53l1x::wake(Clock::time_point now) {
  if (state_ == State::Off) {
    if (waking_ != nullptr && waking_ != this) {
      return Step::Waiting;
    }
    if (!power_.set_xshut(channel_, false)) {
      return Step::Failed;
    }
    waking_ = this;
    generation_ = power_.generation();
    next_at_ = now + kShutdownWait;
    state_ = State::Shutdown;
    return Step::Waiting;
  }
  // 眠らせたはずなのに初期アドレスが答えるなら、XSHUT の線が切れている。
  // どれが答えたか分からないので、左右を取り違えないように、起こすのをやめる
  if (identified(pins::kRangeDefault) || !power_.set_xshut(channel_, true)) {
    return Step::Failed;
  }
  next_at_ = now + kBootWait;
  since_ = now;
  state_ = State::Booting;
  return Step::Waiting;
}

Step Vl53l1x::find(Clock::time_point now) {
  if (identified(pins::kRangeDefault)) {
    const std::array<std::uint8_t, 3> move{static_cast<std::uint8_t>(kDeviceAddress >> 8u),
                                           static_cast<std::uint8_t>(kDeviceAddress & 0xFFu),
                                           address_};
    if (!bus_.transfer(pins::kRangeDefault, move.data(), move.size(), nullptr, 0)) {
      return Step::Failed;
    }
  }
  // 初期アドレスにいなくても、前に変えたアドレスに残っていれば使える
  if (!identified(address_)) {
    return now - since_ <= kBootLimit ? Step::Waiting : Step::Failed;
  }
  waking_ = nullptr;
  since_ = now;
  state_ = State::Configuring;
  return Step::Waiting;
}

Step Vl53l1x::configure(Clock::time_point now) {
  std::uint8_t booted = 0;
  if (!read(address_, kSystemStatus, &booted, 1)) {
    return Step::Failed;
  }
  if ((booted & 1u) == 0) {
    return now - since_ <= kBootLimit ? Step::Waiting : Step::Failed;
  }
  if (!write(kConfigStart, kDefaults.data(), kDefaults.size()) || !write8(kInterruptClear, 1) ||
      !write8(kModeStart, kStart)) {
    return Step::Failed;
  }
  since_ = now;
  state_ = State::Calibrating;
  return Step::Waiting;
}

Step Vl53l1x::calibrate(Clock::time_point now) {
  bool ready = false;
  if (!data_ready(ready)) {
    return Step::Failed;
  }
  if (!ready) {
    return now - since_ <= kCalibrationLimit ? Step::Waiting : Step::Failed;
  }
  std::array<std::uint8_t, 2> oscillator{};
  if (!write8(kInterruptClear, 1) || !write8(kModeStart, kStop) || !write8(kVhvLoopBound, 0x09) ||
      !write8(kVhvStart, 0) ||
      // 近い距離用（約1.3 m まで）。明るい部屋に強い
      !write8(kPhaseCalTimeout, 0x14) || !write8(kPeriodA, 0x07) || !write8(kPeriodB, 0x05) ||
      !write8(kValidPhaseHigh, 0x38) || !write16(kWindow, 0x0705) ||
      !write16(kInitialPhase, 0x0606) ||
      // 1回の測定に 20 ms。間隔の 33 ms より短くする
      !write16(kTimeoutA, 0x0051) || !write16(kTimeoutB, 0x006E) ||
      !read(address_, kOscillator, oscillator.data(), oscillator.size())) {
    return Step::Failed;
  }
  const unsigned clock = ((static_cast<unsigned>(oscillator[0]) << 8u) | oscillator[1]) & 0x3FFu;
  const auto interval = static_cast<std::uint32_t>(clock * kPeriodMs * 1.075);
  const std::array<std::uint8_t, 4> period{
      static_cast<std::uint8_t>(interval >> 24u), static_cast<std::uint8_t>(interval >> 16u),
      static_cast<std::uint8_t>(interval >> 8u), static_cast<std::uint8_t>(interval)};
  if (clock == 0 || !write(kInterval, period.data(), period.size()) ||
      !write8(kInterruptClear, 1) || !write8(kModeStart, kStart)) {
    return Step::Failed;
  }
  since_ = now;
  state_ = State::Running;
  return Step::Waiting;
}

Step Vl53l1x::measure(Clock::time_point now) {
  bool ready = false;
  if (!data_ready(ready)) {
    return Step::Failed;
  }
  if (ready) {
    // 先頭が状態、13バイト目からが距離
    std::array<std::uint8_t, 15> result{};
    if (!read(address_, kResult, result.data(), result.size()) || !write8(kInterruptClear, 1)) {
      return Step::Failed;
    }
    const auto distance_mm = static_cast<std::uint16_t>((result[13] << 8u) | result[14]);
    if (classify(result[0], distance_mm, range_)) {
      measured_at_ = since_ = now;
      return Step::Done;
    }
  }
  return now - since_ <= kStale ? Step::Waiting : Step::Failed;
}

bool Vl53l1x::data_ready(bool& ready) {
  std::uint8_t status = 0;
  if (!read(address_, kDataReady, &status, 1)) {
    return false;
  }
  ready = (status & 1u) != 0;
  return true;
}

bool Vl53l1x::write(std::uint16_t reg, const std::uint8_t* data, std::size_t size) {
  std::array<std::uint8_t, 2 + kDefaults.size()> buffer{static_cast<std::uint8_t>(reg >> 8u),
                                                        static_cast<std::uint8_t>(reg & 0xFFu)};
  std::copy_n(data, size, buffer.begin() + 2);
  return bus_.transfer(address_, buffer.data(), size + 2, nullptr, 0);
}

bool Vl53l1x::write16(std::uint16_t reg, std::uint16_t value) {
  const std::array<std::uint8_t, 2> data{static_cast<std::uint8_t>(value >> 8u),
                                         static_cast<std::uint8_t>(value & 0xFFu)};
  return write(reg, data.data(), data.size());
}

bool Vl53l1x::read(std::uint8_t address, std::uint16_t reg, std::uint8_t* data, std::size_t size) {
  const std::array<std::uint8_t, 2> out{static_cast<std::uint8_t>(reg >> 8u),
                                        static_cast<std::uint8_t>(reg & 0xFFu)};
  return bus_.transfer(address, out.data(), out.size(), data, size);
}

bool Vl53l1x::identified(std::uint8_t address) {
  std::array<std::uint8_t, 2> model{};
  return read(address, kModelId, model.data(), model.size()) && model == kModel;
}

}  // namespace robot_base::hal::rpi
