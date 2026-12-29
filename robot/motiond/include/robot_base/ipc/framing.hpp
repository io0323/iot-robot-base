#pragma once

#include <cstddef>
#include <optional>
#include <string>
#include <string_view>

namespace robot_base::ipc {

// 4バイトのビッグエンディアンの長さを付ける。1 MB を超えたら空を返す
std::optional<std::string> encode_frame(std::string_view body);

class FrameDecoder {
 public:
  void feed(const char* data, std::size_t size);
  // 1件分そろっていなければ空を返す
  std::optional<std::string> next();
  // 上限を超えた長さを受け取った。以後の内容は信用できない
  [[nodiscard]] bool broken() const { return broken_; }

 private:
  std::string buffer_;
  bool broken_{false};
};

}  // namespace robot_base::ipc
