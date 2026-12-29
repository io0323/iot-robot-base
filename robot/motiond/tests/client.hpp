#pragma once

#include <gtest/gtest.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <array>
#include <cstring>
#include <filesystem>
#include <nlohmann/json.hpp>
#include <optional>
#include <string>

#include "robot_base/ipc/framing.hpp"

namespace robot_base::test {

// UNIX ソケットのパスの上限に収まる、短い一時フォルダ
class TempDir {
 public:
  TempDir() {
    std::string name = "/tmp/rb-XXXXXX";
    if (::mkdtemp(name.data()) == nullptr) {
      throw std::runtime_error("mkdtemp");
    }
    path = name;
  }
  TempDir(const TempDir&) = delete;
  TempDir& operator=(const TempDir&) = delete;
  ~TempDir() { std::filesystem::remove_all(path); }

  std::string path;
};

inline sockaddr_un address_of(const std::string& path) {
  sockaddr_un address{};
  address.sun_family = AF_UNIX;
  std::memcpy(address.sun_path, path.c_str(), path.size() + 1);
  return address;
}

class Client {
 public:
  explicit Client(const std::string& path) : fd_(::socket(AF_UNIX, SOCK_STREAM, 0)) {
    const sockaddr_un address = address_of(path);
    EXPECT_EQ(::connect(fd_, reinterpret_cast<const sockaddr*>(&address), sizeof(address)), 0);
  }
  Client(const Client&) = delete;
  Client& operator=(const Client&) = delete;
  ~Client() { ::close(fd_); }

  void send_raw(const std::string& data) const {
    EXPECT_EQ(::send(fd_, data.data(), data.size(), 0), static_cast<ssize_t>(data.size()));
  }
  void send(const std::string& body) const { send_raw(*ipc::encode_frame(body)); }

  // 届いている分から、指定した種類の次の1件を返す
  std::optional<nlohmann::json> receive(const std::string& type) {
    std::array<char, 4096> buffer{};
    while (true) {
      const ssize_t size = ::recv(fd_, buffer.data(), buffer.size(), MSG_DONTWAIT);
      if (size <= 0) {
        closed = size == 0;
        break;
      }
      decoder_.feed(buffer.data(), static_cast<std::size_t>(size));
    }
    while (const auto body = decoder_.next()) {
      auto message = nlohmann::json::parse(*body);
      if (message.at("type") == type) {
        return message;
      }
    }
    return std::nullopt;
  }

  bool closed{false};

 private:
  int fd_;
  ipc::FrameDecoder decoder_;
};

}  // namespace robot_base::test
