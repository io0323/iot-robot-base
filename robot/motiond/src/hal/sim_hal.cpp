#include "robot_base/hal/sim_hal.hpp"

#include <poll.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <array>
#include <cstring>
#include <nlohmann/json.hpp>
#include <stdexcept>
#include <utility>

#include "robot_base/core/constants.hpp"
#include "robot_base/ipc/framing.hpp"

namespace robot_base::hal {
namespace {

using nlohmann::json;

// 心拍の反転（20 ms）を取りこぼさない間隔
constexpr std::chrono::milliseconds kExchangeInterval{10};

#ifdef MSG_NOSIGNAL
constexpr int kSendFlags = MSG_NOSIGNAL;
#else
constexpr int kSendFlags = 0;
#endif

Range range_from(const json& value) {
  if (value.is_number()) {
    return {Range::Kind::Measured, value.get<double>()};
  }
  if (value == "OUT_OF_RANGE") {
    return {Range::Kind::OutOfRange, 0.0};
  }
  return {};
}

std::optional<double> optional_number(const json& value) {
  return value.is_number() ? std::optional(value.get<double>()) : std::nullopt;
}

bool send_all(int fd, const std::string& frame) {
  std::size_t sent = 0;
  while (sent < frame.size()) {
    const ssize_t size = ::send(fd, frame.data() + sent, frame.size() - sent, kSendFlags);
    if (size <= 0) {
      return false;
    }
    sent += static_cast<std::size_t>(size);
  }
  return true;
}

}  // namespace

SimHal::SimHal(std::string socket_path) : socket_path_(std::move(socket_path)) {
  if (socket_path_.size() >= sizeof(sockaddr_un::sun_path)) {
    throw std::invalid_argument("socket path is too long: " + socket_path_);
  }
  thread_ = std::thread([this] { run(); });
}

SimHal::~SimHal() {
  stopping_ = true;
  thread_.join();
}

FastInputs SimHal::read() {
  return {encoder_left_, encoder_right_, cliff_fl_, cliff_fr_, cliff_rl_, cliff_rr_, drive_power_};
}

bool SimHal::write_motors(const MotorOutput& output) {
  left_ = output.left;
  right_ = output.right;
  brake_ = output.brake;
  return true;
}

bool SimHal::toggle_heartbeat() {
  heartbeat_ = !heartbeat_;
  return true;
}

SlowReadings SimHal::read(std::chrono::steady_clock::time_point /*now*/) {
  const std::lock_guard lock(slow_mutex_);
  return slow_;
}

bool SimHal::write_servo(double pan_deg, double tilt_deg) {
  const std::lock_guard lock(slow_mutex_);
  slow_.pan_deg = pan_deg;
  slow_.tilt_deg = tilt_deg;
  return true;
}

void SimHal::run() {
  while (!stopping_) {
    const int fd = connect();
    if (fd >= 0) {
      exchange(fd);
      ::close(fd);
      reset_inputs();
    }
    std::this_thread::sleep_for(
        std::chrono::milliseconds(core::constants::ipc::kReconnectIntervalMs));
  }
}

int SimHal::connect() const {
  sockaddr_un address{};
  address.sun_family = AF_UNIX;
  std::memcpy(address.sun_path, socket_path_.c_str(), socket_path_.size() + 1);
  const int fd = ::socket(AF_UNIX, SOCK_STREAM, 0);
  if (fd >= 0 && ::connect(fd, reinterpret_cast<const sockaddr*>(&address), sizeof(address)) != 0) {
    ::close(fd);
    return -1;
  }
  return fd;
}

void SimHal::exchange(int fd) {
  ipc::FrameDecoder decoder;
  std::array<char, 4096> buffer{};
  auto next = std::chrono::steady_clock::now();
  while (!stopping_) {
    json command{{"left", left_.load()},
                 {"right", right_.load()},
                 {"brake", brake_.load()},
                 {"heartbeat", heartbeat_.load()}};
    {
      const std::lock_guard lock(slow_mutex_);
      command["pan_deg"] = slow_.pan_deg.value_or(0.0);
      command["tilt_deg"] = slow_.tilt_deg.value_or(0.0);
    }
    const auto frame = ipc::encode_frame(command.dump());
    if (!frame || !send_all(fd, *frame)) {
      return;
    }
    pollfd waiting{fd, POLLIN, 0};
    while (::poll(&waiting, 1, 0) > 0) {
      const ssize_t size = ::recv(fd, buffer.data(), buffer.size(), 0);
      if (size <= 0) {
        return;
      }
      decoder.feed(buffer.data(), static_cast<std::size_t>(size));
    }
    try {
      while (const auto body = decoder.next()) {
        apply(*body);
      }
    } catch (const json::exception&) {
      return;
    }
    if (decoder.broken()) {
      return;
    }
    next += kExchangeInterval;
    std::this_thread::sleep_until(next);
  }
}

void SimHal::apply(const std::string& body) {
  const json input = json::parse(body);
  const json& cliff = input.at("cliff");
  const json& ranges = input.at("ranges_m");
  encoder_left_ = input.at("encoder_left").get<std::int64_t>();
  encoder_right_ = input.at("encoder_right").get<std::int64_t>();
  cliff_fl_ = cliff.at("front_left").get<bool>();
  cliff_fr_ = cliff.at("front_right").get<bool>();
  cliff_rl_ = cliff.at("rear_left").get<bool>();
  cliff_rr_ = cliff.at("rear_right").get<bool>();
  drive_power_ = input.at("drive_power").get<bool>();

  const std::lock_guard lock(slow_mutex_);
  slow_.read_at = std::chrono::steady_clock::now();
  slow_.front_left = range_from(ranges.at("front_left"));
  slow_.front_right = range_from(ranges.at("front_right"));
  slow_.rear = range_from(ranges.at("rear"));
  slow_.yaw_deg = optional_number(input.at("yaw_deg"));
  slow_.battery_v = optional_number(input.at("battery_v"));
  slow_.temp_c = optional_number(input.at("temp_c"));
  slow_.humid_pct = optional_number(input.at("humid_pct"));
}

void SimHal::reset_inputs() {
  cliff_fl_ = cliff_fr_ = cliff_rl_ = cliff_rr_ = true;
  drive_power_ = false;
  const std::lock_guard lock(slow_mutex_);
  slow_ = SlowReadings{};
}

}  // namespace robot_base::hal
