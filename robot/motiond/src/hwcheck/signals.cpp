#include "robot_base/hwcheck/signals.hpp"

#include <csignal>
#include <initializer_list>

namespace robot_base::hwcheck {
namespace {

std::atomic<bool> stopping{false};
static_assert(std::atomic<bool>::is_always_lock_free);

extern "C" void on_stop(int /*number*/) { stopping = true; }

}  // namespace

const std::atomic<bool>& install_signals() {
  struct sigaction stop{};
  stop.sa_handler = on_stop;  // SA_RESTART を付けない。入力を待っていても、すぐに抜ける
  for (const int number : {SIGINT, SIGTERM, SIGHUP, SIGQUIT}) {
    static_cast<void>(::sigaction(number, &stop, nullptr));
  }
  struct sigaction ignore{};
  ignore.sa_handler = SIG_IGN;
  // 端末がなくなった後に表を書いても、後始末の前に落ちない
  for (const int number : {SIGPIPE, SIGTSTP, SIGTTOU}) {
    static_cast<void>(::sigaction(number, &ignore, nullptr));
  }
  return stopping;
}

}  // namespace robot_base::hwcheck
