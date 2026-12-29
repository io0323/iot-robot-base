#pragma once

#include <initializer_list>
#include <string_view>
#include <utility>

namespace robot_base::ipc {

// 1行1件の JSON ログ。通信スレッドだけが使い、制御スレッドからは呼ばない
void log_event(std::string_view level, std::string_view event,
               std::initializer_list<std::pair<std::string_view, std::string_view>> fields = {});

}  // namespace robot_base::ipc
