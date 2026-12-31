#pragma once

#include <optional>

namespace robot_base::core {

// 首の目標。人が始めた操作、巡回、アクションから届く
struct HeadTarget {
  double pan_deg{0.0}, tilt_deg{0.0}, max_dps{0.0};
};

// 首の角度を、決めた速さで目標へ近づける。
// サーボは今の角度を教えないので、最初の指令で中央の信号を出し、落ち着くまでは角度を「不明」とする
class HeadMover {
 public:
  enum class Output { None, Write, Release };

  // target は、動かしてよい間に届いた指令だけを渡す。なければ動かさない
  Output step(const std::optional<HeadTarget>& target, bool powered, double dt_s);
  // 直前の Output を書けたか。書けなければ次の周で書き直し、続いたら角度を「不明」に戻す
  void written(bool ok);

  // 部品が壊れ、信号が止まった。直っても、次の指令までは動かさない
  void drop();
  // 部品が答えなくなり、信号を止めた。前の目標を使って、また動き出さないように捨てる
  [[nodiscard]] bool lost() const { return !released_ && state_ == State::Unknown; }
  // 角度が分かっているか。分からない間の値を、認識の計算に使わない
  [[nodiscard]] bool known() const { return state_ == State::Known; }
  [[nodiscard]] double pan_deg() const { return pan_deg_; }
  [[nodiscard]] double tilt_deg() const { return tilt_deg_; }

 private:
  enum class State { Unknown, Settling, Known };

  State state_{State::Unknown};
  // 起動したときは、前のプロセスの信号が残っていることがある
  bool released_{false};
  bool write_again_{false};
  int failures_{0};
  double settled_s_{0.0};
  double pan_deg_{0.0}, tilt_deg_{0.0};
};

}  // namespace robot_base::core
