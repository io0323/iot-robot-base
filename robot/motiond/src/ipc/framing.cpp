#include "robot_base/ipc/framing.hpp"

#include <cstdint>

#include "robot_base/core/constants.hpp"

namespace robot_base::ipc {
namespace {

constexpr std::size_t kHeaderBytes = 4;
constexpr auto kMaxBytes = static_cast<std::size_t>(core::constants::protocol::kIpcMaxMessageBytes);

}  // namespace

std::optional<std::string> encode_frame(std::string_view body) {
  if (body.size() > kMaxBytes) {
    return std::nullopt;
  }
  const auto size = static_cast<std::uint32_t>(body.size());
  std::string frame;
  frame.reserve(kHeaderBytes + body.size());
  for (const unsigned shift : {24u, 16u, 8u, 0u}) {
    frame.push_back(static_cast<char>((size >> shift) & 0xffu));
  }
  frame.append(body);
  return frame;
}

void FrameDecoder::feed(const char* data, std::size_t size) {
  if (!broken_) {
    buffer_.append(data, size);
  }
}

std::optional<std::string> FrameDecoder::next() {
  if (broken_ || buffer_.size() < kHeaderBytes) {
    return std::nullopt;
  }
  std::size_t size = 0;
  for (std::size_t i = 0; i < kHeaderBytes; ++i) {
    size = (size << 8u) | static_cast<unsigned char>(buffer_[i]);
  }
  if (size > kMaxBytes) {
    broken_ = true;
    buffer_.clear();
    return std::nullopt;
  }
  if (buffer_.size() < kHeaderBytes + size) {
    return std::nullopt;
  }
  std::string body = buffer_.substr(kHeaderBytes, size);
  buffer_.erase(0, kHeaderBytes + size);
  return body;
}

}  // namespace robot_base::ipc
