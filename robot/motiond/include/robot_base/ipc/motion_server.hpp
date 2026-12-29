#pragma once

#include <string>

#include "robot_base/ipc/shared_state.hpp"
#include "robot_base/ipc/socket_server.hpp"

namespace robot_base::ipc {

// behavior との接続。P1 では、受け取った指令を検証するだけで使わない
class MotionServer : public SocketServer {
 public:
  MotionServer(std::string path, SharedState& shared);

  // 期限が来ていれば計測値を送る
  void publish(core::Clock::time_point now);

 private:
  void on_message(ConnectionId connection, std::string_view body) override;

  SharedState& shared_;
  core::Clock::time_point next_{};
};

}  // namespace robot_base::ipc
