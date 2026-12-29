#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>

#include "robot_base/core/control_loop.hpp"
#include "robot_base/hal/slow_bus.hpp"

namespace robot_base::ipc {

// スレッドの間で渡す最新の値。固定の大きさで、ロックの中では写すだけにする
class SharedState {
 public:
  // 緊急停止の番号を返す。反映は LoopOutput::estops_applied で確かめる
  std::uint32_t request_estop() { return estops_.fetch_add(1) + 1; }
  [[nodiscard]] std::uint32_t estops_requested() const { return estops_.load(); }

  // 制御スレッドは待たない。取れなければ、次の周で渡す
  void publish_loop(const core::LoopOutput& output) {
    const std::unique_lock lock(loop_mutex_, std::try_to_lock);
    if (lock.owns_lock()) {
      loop_ = output;
    }
  }
  [[nodiscard]] core::LoopOutput loop() const {
    const std::lock_guard lock(loop_mutex_);
    return loop_;
  }

  void publish_readings(const hal::SlowReadings& readings) {
    const std::lock_guard lock(readings_mutex_);
    readings_ = readings;
  }
  [[nodiscard]] hal::SlowReadings readings() const {
    const std::lock_guard lock(readings_mutex_);
    return readings_;
  }

  std::atomic<std::uint64_t> overruns{0};

 private:
  std::atomic<std::uint32_t> estops_{0};
  mutable std::mutex loop_mutex_, readings_mutex_;
  core::LoopOutput loop_;
  hal::SlowReadings readings_;
};

}  // namespace robot_base::ipc
