#pragma once

#include <array>
#include <memory>
#include <thread>

#include "robot_base/hal/hal.hpp"
#include "robot_base/hal/rpi/encoder.hpp"
#include "robot_base/hal/rpi/icm42688.hpp"
#include "robot_base/hal/rpi/ina219.hpp"
#include "robot_base/hal/rpi/os.hpp"
#include "robot_base/hal/rpi/pca9685.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"
#include "robot_base/hal/rpi/sht31.hpp"
#include "robot_base/hal/rpi/tb6612.hpp"
#include "robot_base/hal/rpi/vl53l1x.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::hal::rpi {

// 実機の下位層。作っただけでは、モーターも首も動かない
class RpiHal : public Hal, public SlowBus {
 public:
  RpiHal(Os& os, const RpiConfig& config);
  // 心拍の線を持ったまま、先に PWM を 0 にする
  ~RpiHal() override;

  FastInputs read() override;
  bool write_motors(const MotorOutput& output) override;
  bool toggle_heartbeat() override;

  SlowReadings read_slow() override;
  bool write_servo(double pan_deg, double tilt_deg) override;
  bool release_servo() override;

  // 開けなかったものの名前。全部開けていれば nullptr
  [[nodiscard]] const char* open_failure() const { return open_failure_; }
  // 優先度を上げるためのもの。開けていなければ nullptr
  std::thread* encoder_thread();

 private:
  // I2C の部品をまとめたもの。PCA9685 を先に作り、先に読む
  struct Bus;

  Os& os_;
  const char* open_failure_{nullptr};
  std::unique_ptr<Outputs> heartbeat_;
  std::unique_ptr<Tb6612> motors_;
  std::unique_ptr<Inputs> inputs_;
  std::unique_ptr<EncoderCounter> encoders_;
  std::unique_ptr<Bus> bus_;
  bool heartbeat_high_{false};
};

}  // namespace robot_base::hal::rpi
