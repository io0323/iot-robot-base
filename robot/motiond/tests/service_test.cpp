#include <gtest/gtest.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <array>
#include <cstdlib>
#include <string>

#include "client.hpp"
#include "robot_base/ipc/process_lock.hpp"
#include "robot_base/ipc/service_notify.hpp"

namespace robot_base {
namespace {

TEST(ProcessLockTest, OnlyOneHolderAtATime) {
  const test::TempDir dir;
  const std::string path = dir.path + "/motiond.lock";
  {
    const ipc::ProcessLock first(path);
    EXPECT_TRUE(first.held());
    EXPECT_FALSE(ipc::ProcessLock(path).held());
  }
  EXPECT_TRUE(ipc::ProcessLock(path).held());
}

TEST(ProcessLockTest, ADeadProcessDoesNotKeepIt) {
  const test::TempDir dir;
  const std::string path = dir.path + "/motiond.lock";
  const pid_t child = ::fork();
  if (child == 0) {
    const ipc::ProcessLock lock(path);
    ::_exit(lock.held() ? 0 : 1);  // 後始末をせずに終わる
  }
  int status = 0;
  ASSERT_EQ(::waitpid(child, &status, 0), child);
  EXPECT_EQ(status, 0);
  EXPECT_TRUE(ipc::ProcessLock(path).held());
}

TEST(ProcessLockTest, AFileThatCannotBeWrittenIsEnough) {
  // root が先に作った錠を、motiond の利用者が取れる
  const test::TempDir dir;
  const std::string path = dir.path + "/motiond.lock";
  ASSERT_TRUE(ipc::ProcessLock(path).held());
  ASSERT_EQ(::chmod(path.c_str(), S_IRUSR), 0);
  EXPECT_TRUE(ipc::ProcessLock(path).held());
}

TEST(ProcessLockTest, WithoutTheFolderItIsNotHeld) {
  const test::TempDir dir;
  EXPECT_FALSE(ipc::ProcessLock(dir.path + "/missing/motiond.lock").held());
}

TEST(ServiceNotifyTest, SendsTheStateToTheSocket) {
  const test::TempDir dir;
  const std::string path = dir.path + "/notify";
  const int fd = ::socket(AF_UNIX, SOCK_DGRAM, 0);
  const sockaddr_un address = test::address_of(path);
  ASSERT_EQ(::bind(fd, reinterpret_cast<const sockaddr*>(&address), sizeof(address)), 0);
  ASSERT_EQ(::setenv("NOTIFY_SOCKET", path.c_str(), 1), 0);
  ipc::notify_service("READY=1\nWATCHDOG=1");
  ::unsetenv("NOTIFY_SOCKET");
  std::array<char, 64> buffer{};
  const ssize_t size = ::recv(fd, buffer.data(), buffer.size(), MSG_DONTWAIT);
  ::close(fd);
  ASSERT_GT(size, 0);
  EXPECT_EQ(std::string(buffer.data(), static_cast<std::size_t>(size)), "READY=1\nWATCHDOG=1");
}

TEST(ServiceNotifyTest, WithoutSystemdItDoesNothing) {
  ::unsetenv("NOTIFY_SOCKET");
  ipc::notify_service("READY=1");
}

}  // namespace
}  // namespace robot_base
