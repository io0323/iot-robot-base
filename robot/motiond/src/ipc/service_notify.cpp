#include "robot_base/ipc/service_notify.hpp"

#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <cstdlib>
#include <cstring>

namespace robot_base::ipc {

void notify_service(std::string_view state) {
  const char* path = std::getenv("NOTIFY_SOCKET");  // NOLINT(concurrency-mt-unsafe) 書き換えない
  sockaddr_un address{};
  if (path == nullptr || std::strlen(path) < 2 || std::strlen(path) >= sizeof(address.sun_path)) {
    return;
  }
  const std::size_t length = std::strlen(path);
  address.sun_family = AF_UNIX;
  std::memcpy(address.sun_path, path, length);
  if (path[0] == '@') {
    address.sun_path[0] = '\0';
  }
  const int fd = ::socket(AF_UNIX, SOCK_DGRAM, 0);
  if (fd < 0) {
    return;
  }
  // 送れなければ、systemd が再起動する。待って、通信スレッドを止めない
  static_cast<void>(
      ::sendto(fd, state.data(), state.size(), MSG_DONTWAIT,
               reinterpret_cast<const sockaddr*>(&address),  // NOLINT(*-reinterpret-cast)
               static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + length)));
  ::close(fd);
}

}  // namespace robot_base::ipc
