#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <optional>

#include "robot_base/core/control_loop.hpp"
#include "robot_base/core/head_mover.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::ipc {

// 分からない間は空にする
struct HeadPosition {
  std::optional<double> pan_deg, tilt_deg;
};

// 制御スレッドの遅れの記録
struct LoopTiming {
  std::uint64_t cycles{0}, overruns{0};
  std::int64_t max_wake_delay_us{0}, max_work_us{0};
};

// 最新の1件を渡す。制御スレッドは待たない try_ の方だけを使う
template <typename T>
class Latest {
 public:
  void set(const T& value) {
    const std::lock_guard lock(mutex_);
    value_ = value;
  }
  [[nodiscard]] T get() const {
    const std::lock_guard lock(mutex_);
    return value_;
  }
  template <typename Change>
  void update(Change change) {
    const std::lock_guard lock(mutex_);
    change(value_);
  }
  // 取れなければ何もしない。前の値は時刻が古くなるので、続けば危険側になる
  void try_set(const T& value) {
    const std::unique_lock lock(mutex_, std::try_to_lock);
    if (lock.owns_lock()) {
      value_ = value;
    }
  }
  void try_get(T& value) const {
    const std::unique_lock lock(mutex_, std::try_to_lock);
    if (lock.owns_lock()) {
      value = value_;
    }
  }

 private:
  mutable std::mutex mutex_;
  T value_{};
};

// スレッドの間で渡す最新の値。固定の大きさで、ロックの中では写すだけにする
class SharedState {
 public:
  // 緊急停止の番号を返す。反映は LoopOutput::estops_applied で確かめる
  std::uint32_t request_estop() { return estops_.fetch_add(1) + 1; }
  [[nodiscard]] std::uint32_t estops_requested() const { return estops_.load(); }

  // 制御スレッドが1周の始めに呼ぶ
  void fill(core::LoopInputs& in) const {
    // 解除の要求より先に読む。逆にすると、解除の後に来た緊急停止と取り違える
    in.estops_requested = estops_.load();
    request.try_get(in.request);
    command.try_get(in.command);
    readings.try_get(in.slow);
    in.api_connected = api_connected.load();
    api_beat_at.try_get(in.api_beat_at);
  }

  Latest<core::LoopOutput> loop;
  Latest<core::BehaviorCommand> command;
  Latest<core::SafetyRequest> request;
  Latest<hal::SlowReadings> readings;
  // 動かしてよい間に届いた、最新の首の指令
  Latest<std::optional<core::HeadTarget>> head_target;
  Latest<HeadPosition> head;
  Latest<LoopTiming> timing;
  Latest<std::optional<core::Clock::time_point>> api_beat_at;
  std::atomic<bool> api_connected{false}, servo_ok{true};

 private:
  std::atomic<std::uint32_t> estops_{0};
};

}  // namespace robot_base::ipc
