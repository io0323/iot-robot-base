#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "robot_base/ipc/shared_state.hpp"
#include "robot_base/ipc/socket_server.hpp"

namespace robot_base::ipc {

// robot-api との接続。緊急停止は、制御ループが反映した後に成功を返す
class SafetyServer : public SocketServer {
 public:
  SafetyServer(std::string path, SharedState& shared);

  // 反映済みの緊急停止に応答し、安全状態を 5 Hz と変化時に送る
  void publish(core::Clock::time_point now);

 private:
  struct Pending {
    ConnectionId connection;
    std::string request_id;
    std::uint32_t estop;
  };

  void on_message(ConnectionId connection, std::string_view body) override;

  SharedState& shared_;
  core::Clock::time_point next_{};
  std::optional<std::uint32_t> last_reasons_;
  std::vector<Pending> pending_;
};

}  // namespace robot_base::ipc
