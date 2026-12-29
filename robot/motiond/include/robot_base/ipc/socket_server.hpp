#pragma once

#include <poll.h>

#include <cstdint>
#include <list>
#include <string>
#include <string_view>
#include <vector>

#include "robot_base/ipc/framing.hpp"

namespace robot_base::ipc {

// UNIX ドメインソケットの待ち受け。1つのスレッドから、待たずに少しずつ進める
class SocketServer {
 public:
  using ConnectionId = std::uint64_t;

  explicit SocketServer(std::string path);
  SocketServer(const SocketServer&) = delete;
  SocketServer& operator=(const SocketServer&) = delete;
  virtual ~SocketServer();

  void add_poll_fds(std::vector<pollfd>& fds) const;
  // 新しい接続、受信、送り残しを処理する
  void step();

 protected:
  virtual void on_message(ConnectionId connection, std::string_view body) = 0;

  void send(ConnectionId connection, std::string_view body);
  void broadcast(std::string_view body);
  [[nodiscard]] bool connected() const { return !connections_.empty(); }
  [[nodiscard]] const std::string& path() const { return path_; }

 private:
  struct Connection {
    ConnectionId id{0};
    int fd{-1};
    FrameDecoder decoder;
    std::string outgoing;
    bool closed{false};
  };

  void accept_all();
  void receive(Connection& connection);
  static void queue(Connection& connection, std::string_view body);
  static void flush(Connection& connection);

  std::string path_;
  int listen_fd_{-1};
  ConnectionId next_id_{1};
  std::list<Connection> connections_;
};

}  // namespace robot_base::ipc
