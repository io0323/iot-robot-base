#pragma once

#include <string>

#include "robot_base/ipc/messages.hpp"
#include "robot_base/ipc/shared_state.hpp"
#include "robot_base/ipc/socket_server.hpp"

namespace robot_base::ipc {

// behavior との接続。最新の指令と心拍を、制御スレッドへ渡す
class MotionServer : public SocketServer {
 public:
  MotionServer(std::string path, SharedState& shared, const core::RobotConfig& config);

  // 期限が来ていれば計測値を送る
  void publish(core::Clock::time_point now);

 private:
  void on_message(ConnectionId connection, std::string_view body) override;
  void accept_beat(core::Mode mode, core::Clock::time_point now);
  void accept_velocity(const Velocity& velocity, core::Clock::time_point now);

  SharedState& shared_;
  core::RobotConfig config_;
  core::Clock::time_point next_{};
};

}  // namespace robot_base::ipc
