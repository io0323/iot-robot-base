#pragma once

#include <string>

namespace robot_base::ipc {

// motiond と、部品を確かめる道具が、同時にモーターへ触れないための錠。
// 持ったまま落ちても、OS が外す
class ProcessLock {
 public:
  explicit ProcessLock(const std::string& path);
  ~ProcessLock();
  ProcessLock(const ProcessLock&) = delete;
  ProcessLock& operator=(const ProcessLock&) = delete;

  // ほかのプロセスが持っているか、錠を作れなければ false
  [[nodiscard]] bool held() const { return fd_ >= 0; }

 private:
  int fd_;
};

}  // namespace robot_base::ipc
