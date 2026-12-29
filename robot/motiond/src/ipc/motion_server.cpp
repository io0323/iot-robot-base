#include "robot_base/ipc/motion_server.hpp"

#include <utility>

#include "robot_base/core/constants.hpp"
#include "robot_base/ipc/log.hpp"
#include "robot_base/ipc/messages.hpp"

namespace robot_base::ipc {

MotionServer::MotionServer(std::string path, SharedState& shared)
    : SocketServer(std::move(path)), shared_(shared) {}

void MotionServer::publish(core::Clock::time_point now) {
  if (now < next_) {
    return;
  }
  next_ = now + std::chrono::milliseconds(1000 / core::constants::ipc::kTelemetryHz);
  // 車輪の速度の計算は P2 で足す。それまでは「値がない」と伝える
  broadcast(encode(Telemetry{shared_.loop().safety, std::nullopt, shared_.readings()}));
}

void MotionServer::on_message(ConnectionId /*connection*/, std::string_view body) {
  const auto message = parse_motion(body);
  if (!message) {
    log_event("WARNING", "motion.invalid_message");
    return;
  }
  if (std::holds_alternative<BootAck>(*message)) {
    // P1 では RESTARTED を消さない
    log_event("INFO", "motion.boot_ack");
  }
}

}  // namespace robot_base::ipc
