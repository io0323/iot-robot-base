#include "robot_base/ipc/process_lock.hpp"

#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

namespace robot_base::ipc {

// 読むためだけに開く。root で作った錠も、motiond の利用者が取れるようにする
ProcessLock::ProcessLock(const std::string& path)
    : fd_(::open(path.c_str(), O_RDONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW,
                 S_IRUSR | S_IWUSR | S_IRGRP | S_IROTH)) {
  if (fd_ >= 0 && ::flock(fd_, LOCK_EX | LOCK_NB) != 0) {
    ::close(fd_);
    fd_ = -1;
  }
}

ProcessLock::~ProcessLock() {
  if (fd_ >= 0) {
    ::close(fd_);
  }
}

}  // namespace robot_base::ipc
