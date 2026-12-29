#include "robot_base/ipc/estop_mark.hpp"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <array>
#include <cerrno>
#include <cstdio>
#include <string_view>

#include "robot_base/core/safety.hpp"
#include "robot_base/ipc/messages.hpp"

namespace robot_base::ipc {
namespace {

constexpr std::size_t kMaxBytes = 1024;

bool exists(const std::string& path) {
  struct stat status{};
  return ::lstat(path.c_str(), &status) == 0 || errno != ENOENT;
}

bool unlink_if_exists(const std::string& path) {
  return ::unlink(path.c_str()) == 0 || errno == ENOENT;
}

}  // namespace

std::uint32_t EstopMark::load() const {
  // 書きかけが残っていれば、書いている途中で落ちている
  if (!exists(path_) && !exists(partial_)) {
    return 0;
  }
  const int fd = ::open(path_.c_str(), O_RDONLY | O_CLOEXEC | O_NONBLOCK);
  if (fd < 0) {
    return core::AppEstop;
  }
  std::array<char, kMaxBytes> buffer{};
  const ssize_t size = ::read(fd, buffer.data(), buffer.size());
  ::close(fd);
  if (size <= 0) {
    return core::AppEstop;
  }
  return parse_mark({buffer.data(), static_cast<std::size_t>(size)}).value_or(core::AppEstop);
}

bool EstopMark::write(std::uint32_t reasons) const {
  const std::string text = encode_mark(reasons);
  const int fd =
      ::open(partial_.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, S_IRUSR | S_IWUSR);
  if (fd < 0) {
    return false;
  }
  const bool written = ::write(fd, text.data(), text.size()) == static_cast<ssize_t>(text.size());
  const bool closed = ::close(fd) == 0;
  return written && closed && std::rename(partial_.c_str(), path_.c_str()) == 0;
}

bool EstopMark::remove() const { return unlink_if_exists(partial_) && unlink_if_exists(path_); }

}  // namespace robot_base::ipc
