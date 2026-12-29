#pragma once

#include <atomic>
#include <mutex>
#include <string>
#include <thread>

#include "robot_base/hal/hal.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::hal {

// 仮想の部屋とソケットで通信する下位層。つながっていない間は、危険側の値を返す
class SimHal : public Hal, public SlowBus {
 public:
  explicit SimHal(std::string socket_path);
  ~SimHal() override;

  // 制御スレッドから呼ばれるため、ロックを使わない
  FastInputs read() override;
  bool write_motors(const MotorOutput& output) override;
  bool toggle_heartbeat() override;

  SlowReadings read(std::chrono::steady_clock::time_point now) override;
  bool write_servo(double pan_deg, double tilt_deg) override;

 private:
  void run();
  int connect() const;
  // 切れるまで、指令の送信と計測値の受信を続ける
  void exchange(int fd);
  void apply(const std::string& body);
  void reset_inputs();

  std::string socket_path_;
  std::atomic<bool> stopping_{false};

  std::atomic<double> left_{0.0}, right_{0.0};
  std::atomic<bool> brake_{true}, heartbeat_{false};
  std::atomic<std::int64_t> encoder_left_{0}, encoder_right_{0};
  std::atomic<bool> cliff_fl_{true}, cliff_fr_{true}, cliff_rl_{true}, cliff_rr_{true};
  std::atomic<bool> drive_power_{false};

  std::mutex slow_mutex_;
  SlowReadings slow_;

  std::thread thread_;
};

}  // namespace robot_base::hal
