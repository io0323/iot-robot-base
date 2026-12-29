#pragma once

#include <cstdint>
#include <string>

namespace robot_base::ipc {

// 緊急停止を、異常終了の後も覚えておくための印。通信スレッドだけが使う
class EstopMark {
 public:
  explicit EstopMark(std::string path) : path_(std::move(path)), partial_(path_ + ".tmp") {}

  // 印がないときだけ 0。読めないときや、内容が分からないときは APP_ESTOP
  [[nodiscard]] std::uint32_t load() const;
  [[nodiscard]] bool write(std::uint32_t reasons) const;
  [[nodiscard]] bool remove() const;

 private:
  std::string path_, partial_;
};

}  // namespace robot_base::ipc
