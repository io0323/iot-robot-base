#include "robot_base/hal/rpi/pca9685.hpp"

#include <cmath>

#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base::hal::rpi {
namespace {

constexpr std::uint8_t kMode1 = 0x00, kMode2 = 0x01, kLed0 = 0x06, kAllLed = 0xFA, kPrescale = 0xFE;
constexpr std::uint8_t kAutoIncrement = 0x20, kSleep = 0x10;
constexpr std::uint8_t kTotemPole = 0x04;
// 出力の上位バイトの、常に High と常に Low。Low の方が優先される
constexpr std::uint8_t kFull = 0x10;
// 内蔵の 25 MHz を 4096 × 50 Hz で割り、1 を引いた値
constexpr std::uint8_t kPrescale50Hz = 121;
constexpr double kTickUs = (kPrescale50Hz + 1) / 25.0;
constexpr double kPulseMinUs = 500.0, kPulseMaxUs = 2500.0;
// 発振が落ち着くまでは 500 us
constexpr std::chrono::milliseconds kWakeWait{1}, kCheckEvery{100};

// 首の2つのチャンネルが隣り合っていれば、1回の書き込みで同時に変えられる
static_assert(pins::kPanChannel == 0 && pins::kTiltChannel == 1);

}  // namespace

Pca9685::Pca9685(I2c& bus, const RpiConfig& config)
    : registers_(bus, pins::kPca9685), config_(config) {}

void Pca9685::restart() { state_ = State::Start; }

Step Pca9685::step(Clock::time_point now, SlowReadings& /*readings*/) {
  if (state_ == State::Start) {
    // 前のプロセスの首の信号が残っているので、最初に全部を止める。同時に、一斉呼び出しも無効にする
    const std::array<std::uint8_t, 5> all_off{kAllLed, 0, 0, 0, kFull};
    if (!registers_.write(kMode1, kAutoIncrement) ||
        !registers_.send(all_off.data(), all_off.size()) ||
        // 周期は、発振を止めている間だけ変えられる
        !registers_.write(kMode1, kAutoIncrement | kSleep) ||
        !registers_.write(kPrescale, kPrescale50Hz) || !registers_.write(kMode2, kTotemPole) ||
        !registers_.write(kMode1, kAutoIncrement)) {
      return Step::Failed;
    }
    ++generation_;
    next_at_ = now + kWakeWait;
    state_ = State::Waking;
    return Step::Waiting;
  }
  if (now < next_at_) {
    return Step::Waiting;
  }
  // 電源が一瞬落ちると、初期値に戻って XSHUT が Low になる。書いた値のままかを確かめ続ける
  std::uint8_t mode1 = 0, prescale = 0;
  if (!registers_.read(kMode1, &mode1, 1) || !registers_.read(kPrescale, &prescale, 1) ||
      mode1 != kAutoIncrement || prescale != kPrescale50Hz) {
    return Step::Failed;
  }
  state_ = State::Running;
  next_at_ = now + kCheckEvery;
  return Step::Done;
}

bool Pca9685::write_servo(double pan_deg, double tilt_deg) {
  const double pan_us = config_.pan_center_us +
                        pan_deg * (config_.pan_inverted ? -config_.us_per_deg : config_.us_per_deg);
  const double tilt_us =
      config_.tilt_center_us +
      tilt_deg * (config_.tilt_inverted ? -config_.us_per_deg : config_.us_per_deg);
  const auto valid = [](double us) { return us >= kPulseMinUs && us <= kPulseMaxUs; };
  if (!ready() || !valid(pan_us) || !valid(tilt_us)) {
    return false;
  }
  const auto pan = static_cast<unsigned>(std::lround(pan_us / kTickUs));
  const auto tilt = static_cast<unsigned>(std::lround(tilt_us / kTickUs));
  const std::array<std::uint8_t, 9> data{kLed0,
                                         0,
                                         0,
                                         static_cast<std::uint8_t>(pan & 0xFFu),
                                         static_cast<std::uint8_t>(pan >> 8u),
                                         0,
                                         0,
                                         static_cast<std::uint8_t>(tilt & 0xFFu),
                                         static_cast<std::uint8_t>(tilt >> 8u)};
  return registers_.send(data.data(), data.size());
}

bool Pca9685::release_servo() {
  if (!ready()) {
    // 初期化で全部の出力を止めてから Running になるので、まだ止まったとは言えない
    return false;
  }
  const std::array<std::uint8_t, 9> data{kLed0, 0, 0, 0, kFull, 0, 0, 0, kFull};
  return registers_.send(data.data(), data.size());
}

bool Pca9685::set_xshut(unsigned channel, bool high) {
  const auto reg = static_cast<std::uint8_t>(kLed0 + 4 * channel);
  const std::array<std::uint8_t, 5> data{reg, 0, high ? kFull : std::uint8_t{0}, 0,
                                         high ? std::uint8_t{0} : kFull};
  return ready() && registers_.send(data.data(), data.size());
}

}  // namespace robot_base::hal::rpi
