#pragma once

#include <cstdint>
#include <deque>
#include <optional>
#include <string>
#include <vector>

#include "robot_base/ipc/estop_mark.hpp"
#include "robot_base/ipc/messages.hpp"
#include "robot_base/ipc/shared_state.hpp"
#include "robot_base/ipc/socket_server.hpp"

namespace robot_base::ipc {

// robot-api との接続。緊急停止は、出力を止めて印を書いた後に成功を返す
class SafetyServer : public SocketServer {
 public:
  SafetyServer(std::string path, SharedState& shared, const EstopMark& mark);

  // 接続の有無を伝え、印と応答を進め、安全状態を 5 Hz と変化時に送る
  void publish(core::Clock::time_point now);

 private:
  struct Stopping {
    ConnectionId connection;
    std::string request_id;
    std::uint32_t estop;
  };
  struct Clearing {
    ConnectionId connection;
    std::string request_id;
    core::SafetyRequest request;
    core::Clock::time_point received_at;
  };

  void on_message(ConnectionId connection, std::string_view body) override;
  void update_mark(const core::LoopOutput& loop, core::Clock::time_point now);
  void answer_estops(const core::LoopOutput& loop);
  // 確認と解除を、1件ずつ制御ループに渡す
  void advance_clearing(const core::LoopOutput& loop);
  // 渡す前に断る理由。なければ空
  std::optional<std::string> refuse(Clearing& item, const core::LoopOutput& loop);
  void answer(const Clearing& item, const std::optional<std::string>& code);

  SharedState& shared_;
  const EstopMark& mark_;
  core::Clock::time_point next_{}, mark_retry_at_{};
  std::optional<std::uint32_t> last_reasons_;
  std::uint32_t marked_{0};
  std::uint32_t last_request_{0};
  std::vector<Stopping> stopping_;
  std::deque<Clearing> waiting_;
  std::optional<Clearing> in_loop_;
};

}  // namespace robot_base::ipc
