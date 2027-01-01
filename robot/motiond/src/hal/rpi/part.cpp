#include "robot_base/hal/rpi/part.hpp"

#include <algorithm>

namespace robot_base::hal::rpi {
namespace {

// 1回の雑音で初期化し直すと、その間の計測が抜ける
constexpr int kFailuresToRestart = 3;
constexpr std::chrono::milliseconds kRetryAfter{200};

}  // namespace

bool Registers::write(std::uint8_t reg, std::uint8_t value) {
  const std::array<std::uint8_t, 2> data{reg, value};
  return send(data.data(), data.size());
}

bool Registers::write16(std::uint8_t reg, std::uint16_t value) {
  const std::array<std::uint8_t, 3> data{reg, static_cast<std::uint8_t>(value >> 8u),
                                         static_cast<std::uint8_t>(value & 0xFFu)};
  return send(data.data(), data.size());
}

bool Registers::read(std::uint8_t reg, std::uint8_t* data, std::size_t size) {
  return bus_.transfer(address_, &reg, 1, data, size);
}

void PartRunner::step(const Os& os, SlowReadings& readings, bool& retry_used) {
  const auto now = os.now();
  const bool retrying = failures_ >= kFailuresToRestart;
  if (retrying) {
    if (retry_used || now < retry_at_) {
      return;
    }
    retry_used = true;
  }
  switch (part_.step(now, readings)) {
    case Step::Done:
      failures_ = 0;
      failed_ = false;
      return;
    case Step::Waiting:
      // 続きは次の周に進める。次に失敗したら、すぐ初期化からやり直す
      failures_ = std::min(failures_, kFailuresToRestart - 1);
      return;
    case Step::Failed:
      break;
  }
  if (++failures_ >= kFailuresToRestart) {
    failures_ = kFailuresToRestart;
    failed_ = true;
    part_.restart();
    retry_at_ = os.now() + kRetryAfter;
  }
}

}  // namespace robot_base::hal::rpi
