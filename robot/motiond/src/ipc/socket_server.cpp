#include "robot_base/ipc/socket_server.hpp"

#include <fcntl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <array>
#include <cerrno>
#include <cstring>
#include <system_error>
#include <utility>

#include "robot_base/core/constants.hpp"
#include "robot_base/ipc/log.hpp"

namespace robot_base::ipc {
namespace {

constexpr std::size_t kMaxConnections = 8;
constexpr auto kMaxOutgoing =
    static_cast<std::size_t>(core::constants::protocol::kIpcMaxMessageBytes);

#ifdef MSG_NOSIGNAL
constexpr int kSendFlags = MSG_NOSIGNAL;
#else
constexpr int kSendFlags = 0;  // main で SIGPIPE を無視する
#endif

bool would_block() { return errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR; }

void set_flags(int fd) {
  if (::fcntl(fd, F_SETFL, O_NONBLOCK) != 0 || ::fcntl(fd, F_SETFD, FD_CLOEXEC) != 0) {
    throw std::system_error(errno, std::generic_category(), "fcntl");
  }
}

}  // namespace

SocketServer::SocketServer(std::string path) : path_(std::move(path)) {
  sockaddr_un address{};
  address.sun_family = AF_UNIX;
  if (path_.size() >= sizeof(address.sun_path)) {
    throw std::invalid_argument("socket path is too long: " + path_);
  }
  std::memcpy(address.sun_path, path_.c_str(), path_.size() + 1);

  listen_fd_ = ::socket(AF_UNIX, SOCK_STREAM, 0);
  if (listen_fd_ < 0) {
    throw std::system_error(errno, std::generic_category(), "socket");
  }
  set_flags(listen_fd_);
  // 前回の異常終了で残ったファイルがあると待ち受けられない
  ::unlink(path_.c_str());
  if (::bind(listen_fd_, reinterpret_cast<const sockaddr*>(&address), sizeof(address)) != 0 ||
      ::chmod(path_.c_str(), S_IRUSR | S_IWUSR | S_IRGRP | S_IWGRP) != 0 ||
      ::listen(listen_fd_, static_cast<int>(kMaxConnections)) != 0) {
    const int error = errno;
    ::close(listen_fd_);
    throw std::system_error(error, std::generic_category(), path_);
  }
}

SocketServer::~SocketServer() {
  for (const Connection& connection : connections_) {
    ::close(connection.fd);
  }
  ::close(listen_fd_);
  ::unlink(path_.c_str());
}

void SocketServer::add_poll_fds(std::vector<pollfd>& fds) const {
  fds.push_back({listen_fd_, POLLIN, 0});
  for (const Connection& connection : connections_) {
    const int events = connection.outgoing.empty() ? POLLIN : POLLIN | POLLOUT;
    fds.push_back({connection.fd, static_cast<short>(events), 0});
  }
}

void SocketServer::step() {
  accept_all();
  for (Connection& connection : connections_) {
    receive(connection);
  }
  for (Connection& connection : connections_) {
    flush(connection);
  }
  connections_.remove_if([this](const Connection& connection) {
    if (connection.closed) {
      ::close(connection.fd);
      log_event("INFO", "ipc.disconnected", {{"socket", path_}});
    }
    return connection.closed;
  });
}

void SocketServer::accept_all() {
  while (true) {
    const int fd = ::accept(listen_fd_, nullptr, nullptr);
    if (fd < 0) {
      return;
    }
    if (connections_.size() >= kMaxConnections) {
      ::close(fd);
      log_event("WARNING", "ipc.too_many_connections", {{"socket", path_}});
      continue;
    }
    set_flags(fd);
    Connection connection;
    connection.id = next_id_++;
    connection.fd = fd;
    connections_.push_back(std::move(connection));
    log_event("INFO", "ipc.connected", {{"socket", path_}});
  }
}

void SocketServer::receive(Connection& connection) {
  std::array<char, 4096> buffer{};
  while (!connection.closed) {
    const ssize_t size = ::recv(connection.fd, buffer.data(), buffer.size(), 0);
    if (size < 0 && would_block()) {
      return;
    }
    if (size <= 0) {
      connection.closed = true;
      return;
    }
    connection.decoder.feed(buffer.data(), static_cast<std::size_t>(size));
    while (const auto body = connection.decoder.next()) {
      on_message(connection.id, *body);
    }
    if (connection.decoder.broken()) {
      log_event("WARNING", "ipc.message_too_large", {{"socket", path_}});
      connection.closed = true;
    }
  }
}

void SocketServer::send(ConnectionId connection, std::string_view body) {
  for (Connection& candidate : connections_) {
    if (candidate.id == connection) {
      queue(candidate, body);
    }
  }
}

void SocketServer::broadcast(std::string_view body) {
  for (Connection& connection : connections_) {
    queue(connection, body);
  }
}

void SocketServer::queue(Connection& connection, std::string_view body) {
  const auto frame = encode_frame(body);
  if (!frame || connection.outgoing.size() + frame->size() > kMaxOutgoing) {
    // 読まない相手のために溜め続けない。つなぎ直させる
    connection.closed = true;
    return;
  }
  connection.outgoing += *frame;
  flush(connection);
}

void SocketServer::flush(Connection& connection) {
  while (!connection.closed && !connection.outgoing.empty()) {
    const ssize_t size =
        ::send(connection.fd, connection.outgoing.data(), connection.outgoing.size(), kSendFlags);
    if (size < 0) {
      connection.closed = !would_block();
      return;
    }
    connection.outgoing.erase(0, static_cast<std::size_t>(size));
  }
}

}  // namespace robot_base::ipc
