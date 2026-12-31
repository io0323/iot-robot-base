#pragma once

#include "robot_base/hal/rpi/part.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"

namespace robot_base::hal::rpi {

// 6軸 IMU。部品の中にためた全部の値を読み、角速度を積分する
class Icm42688 : public Part {
 public:
  Icm42688(I2c& bus, const RpiConfig& config);
  Step step(Clock::time_point now, SlowReadings& readings) override;
  void restart() override { state_ = State::Start; }

  static constexpr std::size_t kPacketSize = 16;

 private:
  enum class State { Start, Resetting, Starting, Running };
  using Raw = std::array<std::int16_t, 6>;
  static constexpr std::size_t kMaxPackets = 16;

  bool configure();
  Step read_fifo(Clock::time_point now, SlowReadings& readings);
  void add(const Raw& raw, SlowReadings& readings);

  Registers registers_;
  std::array<Axis, 3> axes_;
  State state_{State::Start};
  Clock::time_point next_at_{}, measured_at_{};
  Raw last_{};
  int same_{0};
  std::array<std::uint8_t, kMaxPackets * kPacketSize> buffer_{};
};

}  // namespace robot_base::hal::rpi
