#pragma once

namespace robot_base::core {

// 首の角度を、決めた速さで目標へ近づける
class HeadMover {
 public:
  // サーボへ書く必要があれば true。最初の1回は、位置が分からないため中央を書く
  bool step(double pan_deg, double tilt_deg, double max_dps, bool allowed, double dt_s);
  [[nodiscard]] double pan_deg() const { return pan_deg_; }
  [[nodiscard]] double tilt_deg() const { return tilt_deg_; }

 private:
  bool started_{false};
  double pan_deg_{0.0}, tilt_deg_{0.0};
};

}  // namespace robot_base::core
