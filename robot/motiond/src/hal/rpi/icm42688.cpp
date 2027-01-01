#include "robot_base/hal/rpi/icm42688.hpp"

#include <algorithm>
#include <limits>

#include "robot_base/core/constants.hpp"
#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base::hal::rpi {
namespace {

constexpr std::uint8_t kDeviceConfig = 0x11, kFifoConfig = 0x16, kFifoCount = 0x2E,
                       kFifoData = 0x30;
constexpr std::uint8_t kSignalPathReset = 0x4B, kPower = 0x4E, kGyroConfig = 0x4F;
constexpr std::uint8_t kAccelConfig = 0x50, kFifoConfig1 = 0x5F, kWhoAmI = 0x75;

constexpr std::uint8_t kIdentity = 0x47;
constexpr std::uint8_t kSoftReset = 0x01, kFifoFlush = 0x02, kFifoStream = 0x40, kFifoOff = 0x00;
constexpr std::uint8_t kFifoAccelAndGyro = 0x03, kBothLowNoise = 0x0F;
constexpr std::uint8_t kGyro500Dps200Hz = 0x47, kAccel4G200Hz = 0x47;
// 空、加速度あり、角速度あり、20ビットの印
constexpr std::uint8_t kHeaderMask = 0xF0, kHeaderBoth = 0x60;

constexpr double kSampleS = 1.0 / 200.0;
constexpr double kRadPerLsb = 500.0 / 32768.0 * 3.14159265358979323846 / 180.0;
constexpr double kMps2PerLsb = 4.0 / 32768.0 * 9.80665;
constexpr std::int16_t kInvalid = std::numeric_limits<std::int16_t>::min();

constexpr std::chrono::milliseconds kResetWait{2};
// 角速度が落ち着くまでの時間（Linux のドライバーと同じ値）
constexpr std::chrono::milliseconds kStartWait{60};
constexpr std::chrono::milliseconds kStale{core::constants::safety::kImuStaleMs};
// 雑音があるので、6つの値が全部同じまま 100 ms 続くことはない
constexpr int kFrozenSamples = 20;

}  // namespace

Icm42688::Icm42688(I2c& bus, const RpiConfig& config)
    : registers_(bus, pins::kIcm42688), axes_(config.imu_axes) {}

bool Icm42688::configure() {
  std::uint8_t identity = 0;
  return registers_.read(kWhoAmI, &identity, 1) && identity == kIdentity &&
         registers_.write(kFifoConfig, kFifoOff) &&
         registers_.write(kGyroConfig, kGyro500Dps200Hz) &&
         registers_.write(kAccelConfig, kAccel4G200Hz) &&
         registers_.write(kFifoConfig1, kFifoAccelAndGyro) &&
         registers_.write(kPower, kBothLowNoise);
}

Step Icm42688::step(Clock::time_point now, SlowReadings& readings) {
  if (now < next_at_ && state_ != State::Start) {
    return Step::Waiting;
  }
  switch (state_) {
    case State::Start: {
      std::uint8_t identity = 0;
      // 別の部品に、初期化の値を書かない
      if (!registers_.read(kWhoAmI, &identity, 1) || identity != kIdentity ||
          !registers_.write(kDeviceConfig, kSoftReset)) {
        return Step::Failed;
      }
      next_at_ = now + kResetWait;
      state_ = State::Resetting;
      return Step::Waiting;
    }
    case State::Resetting:
      if (!configure()) {
        return Step::Failed;
      }
      next_at_ = now + kStartWait;
      state_ = State::Starting;
      return Step::Waiting;
    case State::Starting:
      if (!registers_.write(kSignalPathReset, kFifoFlush) ||
          !registers_.write(kFifoConfig, kFifoStream)) {
        return Step::Failed;
      }
      measured_at_ = now;
      state_ = State::Running;
      return Step::Waiting;
    case State::Running:
      return read_fifo(now, readings);
  }
  return Step::Failed;
}

Step Icm42688::read_fifo(Clock::time_point now, SlowReadings& readings) {
  std::array<std::uint8_t, 2> size{};
  if (!registers_.read(kFifoCount, size.data(), size.size())) {
    return Step::Failed;
  }
  const std::size_t bytes = static_cast<std::size_t>((size[0] << 8u) | size[1]);
  // 読む周期が乱れて残っていれば、次の周で続きを読む。値は1つも捨てない
  const std::size_t packets = std::min(bytes / kPacketSize, kMaxPackets);
  if (packets == 0) {
    return now - measured_at_ <= kStale ? Step::Waiting : Step::Failed;
  }
  if (!registers_.read(kFifoData, buffer_.data(), packets * kPacketSize)) {
    return Step::Failed;
  }
  for (std::size_t i = 0; i < packets; ++i) {
    const std::uint8_t* packet = &buffer_[i * kPacketSize];
    Raw raw{};
    for (std::size_t axis = 0; axis < raw.size(); ++axis) {
      raw[axis] = static_cast<std::int16_t>((packet[1 + 2 * axis] << 8u) | packet[2 + 2 * axis]);
    }
    if ((packet[0] & kHeaderMask) != kHeaderBoth ||
        std::find(raw.begin(), raw.end(), kInvalid) != raw.end()) {
      return Step::Failed;
    }
    add(raw, readings);
  }
  if (same_ >= kFrozenSamples) {
    return now - measured_at_ <= kStale ? Step::Waiting : Step::Failed;
  }
  if (bytes / kPacketSize > packets) {
    // まだ古い値の途中。追いつくまで、新しい時刻を付けない。
    // 初期化し直すと、残りの角度を捨ててしまうので、故障にはしない
    return Step::Waiting;
  }
  readings.imu_at = measured_at_ = now;
  return Step::Done;
}

void Icm42688::add(const Raw& raw, SlowReadings& readings) {
  same_ = raw == last_ ? std::min(same_ + 1, kFrozenSamples) : 0;
  last_ = raw;
  for (std::size_t axis = 0; axis < axes_.size(); ++axis) {
    const Axis& from = axes_[axis];
    readings.imu.accel_mps2[axis] = from.sign * raw[from.index] * kMps2PerLsb;
    readings.imu.angle_integral_rad[axis] +=
        from.sign * raw[from.index + 3] * kRadPerLsb * kSampleS;
  }
}

}  // namespace robot_base::hal::rpi
