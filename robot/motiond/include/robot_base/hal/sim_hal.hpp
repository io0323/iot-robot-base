#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <optional>
#include <string>
#include <thread>

#include "robot_base/hal/hal.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::hal {

// 仮想の部屋とソケットで通信する下位層。つながっていない間は、危険側の値を返す
class SimHal : public Hal, public SlowBus {
 public:
  explicit SimHal(std::string socket_path);
  // 最後の出力を部屋へ送ってから終わる
  ~SimHal() override;

  // 制御スレッドから呼ばれるため、待たない
  FastInputs read() override;
  bool write_motors(const MotorOutput& output) override;
  bool toggle_heartbeat() override;

  SlowReadings read_slow() override;
  bool write_servo(double pan_deg, double tilt_deg) override;
  bool release_servo() override;

 private:
  void run();
  int connect() const;
  // 切れるまで、指令の送信と計測値の受信を続ける
  void exchange(int fd);
  [[nodiscard]] std::string command();
  void apply(const std::string& body);
  void reset_inputs();

  std::string socket_path_;
  std::atomic<bool> stopping_{false}, connected_{false};

  // 左右とブレーキを1つの値にまとめ、書きかけの組み合わせを送らない
  std::atomic<std::uint64_t> motors_;
  std::atomic<bool> heartbeat_{false};

  std::mutex fast_mutex_;
  FastInputs fast_;
  FastInputs last_read_;  // 制御スレッドだけが使う

  std::mutex slow_mutex_;
  SlowReadings slow_;
  std::optional<double> pan_deg_, tilt_deg_;  // 空なら、信号を出さない

  std::thread thread_;
};

}  // namespace robot_base::hal
