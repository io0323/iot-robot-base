#include "robot_base/hal/rpi/sht31.hpp"

#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base::hal::rpi {
namespace {

// 1回だけ、高い精度で測る。線を引き延ばして待たせない方の命令
constexpr std::array<std::uint8_t, 2> kMeasure{0x24, 0x00};
constexpr std::chrono::milliseconds kConversion{20}, kPeriod{1000};

}  // namespace

Sht31::Sht31(I2c& bus) : registers_(bus, pins::kSht31) {}

std::uint8_t Sht31::crc(const std::uint8_t* data, std::size_t size) {
  unsigned value = 0xFF;
  for (std::size_t i = 0; i < size; ++i) {
    value ^= data[i];
    for (int bit = 0; bit < 8; ++bit) {
      value = (value & 0x80u) != 0 ? (value << 1u) ^ 0x31u : value << 1u;
    }
    value &= 0xFFu;
  }
  return static_cast<std::uint8_t>(value);
}

Step Sht31::step(Clock::time_point now, SlowReadings& readings) {
  if (now < next_at_) {
    return Step::Waiting;
  }
  if (!measuring_) {
    if (!registers_.send(kMeasure.data(), kMeasure.size())) {
      return Step::Failed;
    }
    measuring_ = true;
    next_at_ = now + kConversion;
    return Step::Waiting;
  }
  measuring_ = false;
  std::array<std::uint8_t, 6> raw{};
  // 測り終えていなければ応答しない。1度読むと値は消えるので、同じ値を2度使うことはない
  if (!registers_.receive(raw.data(), raw.size()) || crc(&raw[0], 2) != raw[2] ||
      crc(&raw[3], 2) != raw[5]) {
    return Step::Failed;
  }
  readings.temp_c = -45.0 + 175.0 * ((raw[0] << 8u) | raw[1]) / 65535.0;
  readings.humid_pct = 100.0 * ((raw[3] << 8u) | raw[4]) / 65535.0;
  readings.env_at = now;
  next_at_ = now + kPeriod;
  return Step::Done;
}

}  // namespace robot_base::hal::rpi
