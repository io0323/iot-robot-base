#include "robot_base/hal/rpi/encoder.hpp"

#include <algorithm>
#include <utility>

#include "robot_base/core/constants.hpp"
#include "robot_base/hal/rpi/pins.hpp"

namespace robot_base::hal::rpi {
namespace {

constexpr std::chrono::milliseconds kWait{10};
// 数えるスレッドが止まったとみなす時間。ほかの毎周読む値と同じにする
constexpr std::chrono::milliseconds kDeadAfter{core::constants::safety::kImuStaleMs};
// 仮の値。実機で、走行中の誤りの数を測って決める
constexpr std::chrono::milliseconds kErrorWindow{200};
constexpr std::uint32_t kErrorLimit = 10;
// 番号が飛んだとき、遅れて届くのを待つ時間。短い入れ替わりだけを直す
constexpr std::chrono::milliseconds kReorderWait{5};

}  // namespace

int Quadrature::step(bool is_a, bool rising) {
  bool& level = is_a ? a_ : b_;
  if (level == rising) {
    return 0;
  }
  level = rising;
  // A相が先に進む向きを正とする
  return (a_ != b_) == is_a ? 1 : -1;
}

void ErrorWindow::add(std::uint32_t errors, Clock::time_point now) {
  if (errors == 0) {
    return;
  }
  if (now - since_ > kErrorWindow) {
    since_ = now;
    count_ = 0;
  }
  count_ += std::min(errors, kErrorLimit);
  if (count_ >= kErrorLimit) {
    count_ = kErrorLimit;
    failed_until_ = now + kErrorWindow;
  }
}

bool EdgeSorter::push(const EdgeEvent& event, Clock::time_point now) {
  if (size_ == waiting_.size()) {
    return false;
  }
  since_ = size_ == 0 ? now : since_;
  std::size_t at = size_++;
  for (; at > 0 && static_cast<std::int32_t>(event.sequence - waiting_[at - 1].sequence) > 0;
       --at) {
    waiting_[at] = waiting_[at - 1];
  }
  waiting_[at] = event;
  return true;
}

bool EdgeSorter::take(Clock::time_point now, EdgeEvent& event, std::uint32_t& lost) {
  // 並びは、番号の大きい順。最後が一番古い
  while (size_ > 0) {
    const EdgeEvent& oldest = waiting_[size_ - 1];
    const auto gap = static_cast<std::int32_t>(oldest.sequence - next_);
    if (gap < 0) {
      // 取りこぼしと決めた後に届いた。もう数えてあるので捨てる
      --size_;
      continue;
    }
    if (gap > 0) {
      if (size_ < waiting_.size() && now - since_ < kReorderWait) {
        return false;
      }
      lost += static_cast<std::uint32_t>(gap);
    }
    event = oldest;
    next_ = event.sequence + 1;
    --size_;
    since_ = now;
    return true;
  }
  return false;
}

EncoderCounter::EncoderCounter(Os& os, std::unique_ptr<Inputs> inputs, const RpiConfig& config)
    : os_(os),
      inputs_(std::move(inputs)),
      sign_{config.encoder_left_inverted ? -1 : 1, config.encoder_right_inverted ? -1 : 1},
      alive_at_(os.now().time_since_epoch().count()) {
  std::array<bool, 4> levels{};
  if (!inputs_->read(levels.data(), levels.size())) {
    failed_ = true;
    return;
  }
  phases_[0].reset(levels[0], levels[1]);
  phases_[1].reset(levels[2], levels[3]);
  thread_ = std::thread([this] { run(); });
}

EncoderCounter::~EncoderCounter() {
  stopping_ = true;
  if (thread_.joinable()) {
    thread_.join();
  }
}

bool EncoderCounter::ok(Clock::time_point now) const {
  const Clock::time_point alive_at{Clock::duration(alive_at_.load())};
  return !failed_ && now - alive_at <= kDeadAfter;
}

std::uint32_t EncoderCounter::count(const EdgeEvent& event) {
  const bool left = event.pin == pins::kEncoderLeftA || event.pin == pins::kEncoderLeftB;
  const bool is_a = event.pin == pins::kEncoderLeftA || event.pin == pins::kEncoderRightA;
  const std::size_t side = left ? 0 : 1;
  const int step = phases_[side].step(is_a, event.rising);
  counts_[side] += std::int64_t{step} * sign_[side];
  return step == 0 ? 1 : 0;
}

std::uint32_t EncoderCounter::drain(Clock::time_point now) {
  std::uint32_t errors = 0;
  EdgeEvent event;
  while (sorter_.take(now, event, errors)) {
    errors += count(event);
  }
  return errors;
}

void EncoderCounter::run() {
  ErrorWindow window;
  while (!stopping_) {
    const int size = inputs_->wait_edges(events_.data(), events_.size(), kWait);
    if (size < 0) {
      // 読めなくなった後の数は信用できない。直ったように見えても、再起動まで故障のままにする
      failed_ = true;
      return;
    }
    const auto now = os_.now();
    std::uint32_t errors = 0;
    for (std::size_t i = 0; i < static_cast<std::size_t>(size); ++i) {
      while (!sorter_.push(events_[i], now)) {
        errors += drain(now);
      }
    }
    errors += drain(now);
    errors_ += errors;
    window.add(errors, now);
    failed_ = window.failed(now);
    alive_at_ = now.time_since_epoch().count();
  }
}

}  // namespace robot_base::hal::rpi
