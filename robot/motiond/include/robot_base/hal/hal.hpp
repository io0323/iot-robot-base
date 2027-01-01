#pragma once

#include <chrono>
#include <cstdint>
#include <optional>

namespace robot_base::hal {

struct FastInputs {
  // 読めていなければ空。このとき、ほかの項目は危険側の値になる
  std::optional<std::chrono::steady_clock::time_point> sampled_at;
  std::int64_t encoder_left{0}, encoder_right{0};
  bool cliff_fl{true}, cliff_fr{true}, cliff_rl{true}, cliff_rr{true};
  bool drive_power{false};
  // エンコーダーを数えられているか。止まった値を、車輪が止まったと取り違えないため
  bool encoder_ok{false};
};

struct MotorOutput {
  double left{0.0}, right{0.0};  // -1〜1
  bool brake{true};              // 短絡ブレーキ。左右の出力は使わない
};

// 制御スレッドから呼ぶ。待たされる処理とメモリの確保をしない
class Hal {
 public:
  Hal() = default;
  Hal(const Hal&) = delete;
  Hal& operator=(const Hal&) = delete;
  virtual ~Hal() = default;

  virtual FastInputs read() = 0;
  virtual bool write_motors(const MotorOutput& output) = 0;
  // 制御ループの1周が正常に終わったときだけ呼ぶ
  virtual bool toggle_heartbeat() = 0;
};

}  // namespace robot_base::hal
