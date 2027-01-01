#pragma once

#include <string_view>

namespace robot_base::ipc {

// systemd に知らせる。systemd から起動していなければ、何もしない
void notify_service(std::string_view state);

}  // namespace robot_base::ipc
