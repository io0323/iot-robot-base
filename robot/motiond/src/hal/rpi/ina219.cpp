#include "robot_base/hal/rpi/ina219.hpp"

#include "robot_base/core/constants.hpp"
#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base::hal::rpi {
namespace {

constexpr std::uint8_t kConfig = 0x00, kShuntVoltage = 0x01, kBusVoltage = 0x02, kPower = 0x03;
// 16 V まで、シャントは ±320 mV。電圧は128回の平均（約 68 ms）、電流は1回、連続
constexpr std::uint16_t kConfigValue = 0x1FC7;
constexpr std::uint16_t kConversionReady = 0x0002;
constexpr double kBusLsbV = 0.004;
// シャントの電圧の1単位は 10 µV。基板の抵抗は 0.1 Ω
constexpr double kCurrentLsbA = 0.00001 / 0.1;
constexpr std::chrono::milliseconds kPeriod{100};
constexpr std::chrono::milliseconds kStale{core::constants::safety::kBatteryStaleMs};

}  // namespace

Ina219::Ina219(I2c& bus) : registers_(bus, pins::kIna219) {}

Step Ina219::step(Clock::time_point now, SlowReadings& readings) {
  if (now < next_at_) {
    return Step::Waiting;
  }
  std::array<std::uint8_t, 2> raw{};
  const auto word = [&raw] { return static_cast<std::uint16_t>((raw[0] << 8u) | raw[1]); };
  if (!configured_) {
    if (!registers_.write16(kConfig, kConfigValue) ||
        !registers_.read(kConfig, raw.data(), raw.size()) || word() != kConfigValue) {
      return Step::Failed;
    }
    configured_ = true;
    measured_at_ = now;
    next_at_ = now + kPeriod;
    return Step::Waiting;
  }
  if (!registers_.read(kBusVoltage, raw.data(), raw.size())) {
    return Step::Failed;
  }
  const std::uint16_t bus = word();
  if ((bus & kConversionReady) == 0) {
    // 新しい値がないのに、前の値に新しい時刻を付けない
    return now - measured_at_ <= kStale ? Step::Waiting : Step::Failed;
  }
  if (!registers_.read(kShuntVoltage, raw.data(), raw.size())) {
    return Step::Failed;
  }
  readings.motor_a = static_cast<std::int16_t>(word()) * kCurrentLsbA;
  // 電力の値を読むと、変換が終わった印が消える
  if (!registers_.read(kPower, raw.data(), raw.size())) {
    return Step::Failed;
  }
  readings.battery_v = (bus >> 3u) * kBusLsbV;
  readings.battery_at = measured_at_ = now;
  next_at_ = now + kPeriod;
  return Step::Done;
}

}  // namespace robot_base::hal::rpi
