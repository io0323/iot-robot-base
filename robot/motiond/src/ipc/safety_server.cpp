#include "robot_base/ipc/safety_server.hpp"

#include <algorithm>
#include <utility>

#include "robot_base/core/constants.hpp"
#include "robot_base/ipc/log.hpp"
#include "robot_base/ipc/messages.hpp"

namespace robot_base::ipc {

SafetyServer::SafetyServer(std::string path, SharedState& shared)
    : SocketServer(std::move(path)), shared_(shared) {}

void SafetyServer::publish(core::Clock::time_point now) {
  const core::LoopOutput loop = shared_.loop();
  const bool changed = last_reasons_ != loop.safety.reasons;
  if (changed || now >= next_) {
    next_ = now + std::chrono::milliseconds(1000 / core::constants::ipc::kSafetyHz);
    last_reasons_ = loop.safety.reasons;
    broadcast(encode(loop.safety));
  }

  const auto applied = [&loop](const Pending& item) {
    return item.estop <= loop.estops_applied && loop.output_ok;
  };
  for (const Pending& item : pending_) {
    if (applied(item)) {
      send(item.connection, encode(Result{item.request_id, std::nullopt}));
      log_event("WARNING", "safety.estop_applied", {{"request_id", item.request_id}});
    }
  }
  pending_.erase(std::remove_if(pending_.begin(), pending_.end(), applied), pending_.end());
}

void SafetyServer::on_message(ConnectionId connection, std::string_view body) {
  const auto message = parse_safety(body);
  if (!message) {
    log_event("WARNING", "safety.invalid_message");
    if (looks_like_estop(body)) {
      // 書式の誤りを理由に、止める要求を捨てない
      shared_.request_estop();
    }
    return;
  }
  if (const auto* estop = std::get_if<Estop>(&*message)) {
    pending_.push_back({connection, estop->request_id, shared_.request_estop()});
    return;
  }
  // 確認と解除は P2 で作る
  const auto id = std::visit([](const auto& item) { return item.request_id; }, *message);
  send(connection, encode(Result{id, "INVALID_STATE"}));
}

}  // namespace robot_base::ipc
