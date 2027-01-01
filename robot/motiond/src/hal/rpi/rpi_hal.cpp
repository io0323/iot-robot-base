#include "robot_base/hal/rpi/rpi_hal.hpp"

#include <algorithm>
#include <utility>

#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base::hal::rpi {
namespace {

constexpr std::array<unsigned, 4> kDirectionPins{pins::kAin1, pins::kAin2, pins::kBin1,
                                                 pins::kBin2};
constexpr std::array<unsigned, 1> kHeartbeatPins{pins::kHeartbeat};
// 段差は、断線で High（段差あり）になるように上げる。電源の検知は、断線で
// Low（電源なし）になるように下げる
constexpr std::array<unsigned, 5> kInputPins{pins::kCliffFrontLeft, pins::kCliffFrontRight,
                                             pins::kCliffRearLeft, pins::kCliffRearRight,
                                             pins::kDrivePower};
constexpr std::array<Pull, 5> kInputPulls{Pull::Up, Pull::Up, Pull::Up, Pull::Up, Pull::Down};
constexpr std::array<unsigned, 4> kEncoderPins{pins::kEncoderLeftA, pins::kEncoderLeftB,
                                               pins::kEncoderRightA, pins::kEncoderRightB};
constexpr std::array<Pull, 4> kEncoderPulls{Pull::Up, Pull::Up, Pull::Up, Pull::Up};

}  // namespace

struct RpiHal::Bus {
  Bus(std::unique_ptr<I2c> opened, const RpiConfig& config)
      : i2c(std::move(opened)),
        pca9685(*i2c, config),
        front_left(*i2c, pca9685, pins::kXshutFrontLeft, pins::kRangeFrontLeft, waking,
                   readings.front_left),
        front_right(*i2c, pca9685, pins::kXshutFrontRight, pins::kRangeFrontRight, waking,
                    readings.front_right),
        rear(*i2c, pca9685, pins::kXshutRear, pins::kRangeRear, waking, readings.rear),
        imu(*i2c, config),
        ina219(*i2c),
        sht31(*i2c) {}

  void step(const Os& os) {
    bool retry_used = false;
    readings.failed_parts = 0;
    for (std::size_t i = 0; i < runners.size(); ++i) {
      runners[i].step(os, readings, retry_used);
      readings.failed_parts |= runners[i].failed() ? 1u << i : 0u;
    }
    readings.ranges_at.reset();
    for (const Vl53l1x* sensor : {&front_left, &front_right, &rear}) {
      const auto at = sensor->measured_at();
      if (at) {
        // 3個のうち、一番古い時刻
        readings.ranges_at = std::min(readings.ranges_at.value_or(*at), *at);
      }
    }
  }

  std::unique_ptr<I2c> i2c;
  SlowReadings readings;
  Vl53l1x* waking{nullptr};
  Pca9685 pca9685;
  Vl53l1x front_left, front_right, rear;
  Icm42688 imu;
  Ina219 ina219;
  Sht31 sht31;
  // kSlowPartNames の並びと同じにする
  std::array<PartRunner, kSlowPartNames.size()> runners{
      PartRunner(pca9685), PartRunner(front_left), PartRunner(front_right), PartRunner(rear),
      PartRunner(imu),     PartRunner(ina219),     PartRunner(sht31)};
};

RpiHal::RpiHal(Os& os, const RpiConfig& config) : os_(os) {
  const auto fail = [this](const char* name) {
    open_failure_ = open_failure_ == nullptr ? name : open_failure_;
  };
  // 前のプロセスが異常終了すると、PWM の出力が残る。0 にするまで、ほかの出力の線を取らない
  auto pwm = os.open_pwm();
  if (pwm) {
    auto direction = os.open_outputs(kDirectionPins.data(), kDirectionPins.size());
    if (direction) {
      motors_ = std::make_unique<Tb6612>(std::move(pwm), std::move(direction), config);
      heartbeat_ = os.open_outputs(kHeartbeatPins.data(), kHeartbeatPins.size());
    }
    if (!direction && !motors_) {
      fail("motor_direction");
    } else if (!heartbeat_) {
      fail("heartbeat");
    }
  } else {
    fail("pwm");
  }
  inputs_ = os.open_inputs(kInputPins.data(), kInputPulls.data(), kInputPins.size(), false);
  if (!inputs_) {
    fail("cliff_and_power");
  }
  auto edges = os.open_inputs(kEncoderPins.data(), kEncoderPulls.data(), kEncoderPins.size(), true);
  if (edges) {
    encoders_ = std::make_unique<EncoderCounter>(os, std::move(edges), config);
  } else {
    fail("encoder");
  }
  auto i2c = os.open_i2c();
  if (i2c) {
    bus_ = std::make_unique<Bus>(std::move(i2c), config);
  } else {
    fail("i2c");
  }
}

RpiHal::~RpiHal() {
  if (bus_ && bus_->pca9685.ready()) {
    static_cast<void>(bus_->pca9685.release_servo());
  }
  motors_.reset();
}

std::thread* RpiHal::encoder_thread() {
  return encoders_ && encoders_->thread().joinable() ? &encoders_->thread() : nullptr;
}

FastInputs RpiHal::read() {
  const auto now = os_.now();
  std::array<bool, 5> levels{};
  FastInputs fast;
  if (encoders_) {
    fast.encoder_left = encoders_->left();
    fast.encoder_right = encoders_->right();
    fast.encoder_ok = encoders_->ok(now);
  }
  if (!inputs_ || !inputs_->read(levels.data(), levels.size())) {
    return fast;
  }
  fast.cliff_fl = levels[0];
  fast.cliff_fr = levels[1];
  fast.cliff_rl = levels[2];
  fast.cliff_rr = levels[3];
  fast.drive_power = levels[4];
  fast.sampled_at = now;
  return fast;
}

bool RpiHal::write_motors(const MotorOutput& output) { return motors_ && motors_->write(output); }

bool RpiHal::toggle_heartbeat() {
  const bool next = !heartbeat_high_;
  if (!motors_ || !heartbeat_ || !heartbeat_->set(&next, 1)) {
    return false;
  }
  heartbeat_high_ = next;
  return true;
}

SlowReadings RpiHal::read_slow() {
  if (!bus_) {
    return {};
  }
  bus_->step(os_);
  return bus_->readings;
}

bool RpiHal::write_servo(double pan_deg, double tilt_deg) {
  return bus_ && bus_->pca9685.write_servo(pan_deg, tilt_deg);
}

bool RpiHal::release_servo() { return bus_ && bus_->pca9685.release_servo(); }

}  // namespace robot_base::hal::rpi
