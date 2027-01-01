#pragma once

#include <atomic>

namespace robot_base::hwcheck {

// Ctrl+C、終了の要求、端末の切断で true になる。一時停止（Ctrl+Z）は、出力を残すので受け付けない
const std::atomic<bool>& install_signals();

}  // namespace robot_base::hwcheck
