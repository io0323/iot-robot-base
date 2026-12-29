#include "robot_base/ipc/safety_server.hpp"

#include <algorithm>
#include <utility>

#include "robot_base/core/constants.hpp"
#include "robot_base/ipc/log.hpp"

namespace robot_base::ipc {
namespace {

using std::chrono::milliseconds;

constexpr std::size_t kMaxWaiting = 16;
constexpr milliseconds kMarkRetry{1000};
// 相手が待つのをやめた後で、古い確認や解除を実行しない
constexpr milliseconds kClearingExpiresAfter{core::constants::ipc::kEstopResultTimeoutMs};

}  // namespace

SafetyServer::SafetyServer(std::string path, SharedState& shared, const EstopMark& mark)
    : SocketServer(std::move(path)), shared_(shared), mark_(mark) {}

void SafetyServer::publish(core::Clock::time_point now) {
  shared_.api_connected = connected();
  const core::LoopOutput loop = shared_.loop.get();
  if (last_reasons_ != loop.safety.reasons || now >= next_) {
    next_ = now + milliseconds(1000 / core::constants::ipc::kSafetyHz);
    last_reasons_ = loop.safety.reasons;
    broadcast(encode(loop.safety));
  }
  advance_clearing(loop);
  update_mark(loop, now);
  answer_estops(loop);
}

void SafetyServer::update_mark(const core::LoopOutput& loop, core::Clock::time_point now) {
  const std::uint32_t reasons = loop.safety.reasons & core::kEstopReasons;
  // 解除を渡してから結果が出るまでは、loop の理由が古いことがあるので書かない
  if (in_loop_ || reasons == 0 || reasons == marked_ || now < mark_retry_at_) {
    return;
  }
  if (mark_.write(reasons)) {
    marked_ = reasons;
    return;
  }
  // 書けなくても E_STOP は続く
  mark_retry_at_ = now + kMarkRetry;
  log_event("ERROR", "safety.mark_not_written");
}

void SafetyServer::answer_estops(const core::LoopOutput& loop) {
  const auto applied = [&](const Stopping& item) {
    return !in_loop_ && item.estop <= loop.estops_applied && loop.output_ok;
  };
  for (const Stopping& item : stopping_) {
    if (applied(item)) {
      send(item.connection, encode(Result{item.request_id, std::nullopt}));
      log_event("WARNING", "safety.estop_applied", {{"request_id", item.request_id}});
    }
  }
  stopping_.erase(std::remove_if(stopping_.begin(), stopping_.end(), applied), stopping_.end());
}

void SafetyServer::advance_clearing(const core::LoopOutput& loop) {
  if (in_loop_) {
    if (loop.request_handled != in_loop_->request.id) {
      return;
    }
    std::optional<std::string> code;
    if (loop.request_result == core::RequestResult::InvalidState) {
      code = "INVALID_STATE";
    } else if (loop.request_result == core::RequestResult::ReasonRemains) {
      code = "REASON_REMAINS";
    }
    answer(*in_loop_, code);
    in_loop_.reset();
  }
  while (!waiting_.empty() && !in_loop_) {
    Clearing item = std::move(waiting_.front());
    waiting_.pop_front();
    if (const auto code = refuse(item, loop)) {
      answer(item, code);
      continue;
    }
    item.request.id = ++last_request_;
    shared_.request.set(item.request);
    in_loop_ = std::move(item);
  }
}

std::optional<std::string> SafetyServer::refuse(Clearing& item, const core::LoopOutput& loop) {
  if (core::Clock::now() - item.received_at > kClearingExpiresAfter) {
    return "REASON_REMAINS";
  }
  if (item.request.kind == core::SafetyRequest::Kind::Acknowledge) {
    return std::nullopt;
  }
  item.request.estops_seen = shared_.estops_requested();
  if (item.request.estops_seen != loop.estops_applied) {
    return "REASON_REMAINS";  // まだ反映されていない緊急停止がある
  }
  if (loop.safety.state != core::Safety::EStop) {
    return "INVALID_STATE";
  }
  if (!loop.releasable) {
    return "REASON_REMAINS";
  }
  // 理由を消した直後に落ちても E_STOP に戻らないように、印を先に消す
  if (!mark_.remove()) {
    log_event("ERROR", "safety.mark_not_removed");
    return "BACKEND_UNAVAILABLE";
  }
  marked_ = 0;
  return std::nullopt;
}

void SafetyServer::answer(const Clearing& item, const std::optional<std::string>& code) {
  send(item.connection, encode(Result{item.request_id, code}));
  const bool release = item.request.kind == core::SafetyRequest::Kind::Release;
  log_event("WARNING", release ? "safety.release" : "safety.ack",
            {{"request_id", item.request_id}, {"code", code.value_or("OK")}});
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
  if (std::holds_alternative<ApiBeat>(*message)) {
    shared_.api_beat_at.set(core::Clock::now());
    return;
  }
  if (const auto* estop = std::get_if<Estop>(&*message)) {
    stopping_.push_back({connection, estop->request_id, shared_.request_estop()});
    return;
  }
  Clearing item{connection, "", {}, core::Clock::now()};
  if (const auto* ack = std::get_if<Ack>(&*message)) {
    item.request_id = ack->request_id;
    item.request.reasons = ack->reasons;
  } else {
    item.request_id = std::get<Release>(*message).request_id;
    item.request.kind = core::SafetyRequest::Kind::Release;
  }
  if (waiting_.size() >= kMaxWaiting) {
    answer(item, "BACKEND_UNAVAILABLE");
    return;
  }
  waiting_.push_back(std::move(item));
}

}  // namespace robot_base::ipc
