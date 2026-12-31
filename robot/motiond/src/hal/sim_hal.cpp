#include "robot_base/hal/sim_hal.hpp"

#include <poll.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cmath>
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
constexpr std::chrono::milliseconds kExchangeInterval{5};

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

// 部屋は同じ機械で動き、同じ単調時計を使う
SlowReadings::Time time_from(const json& input, const char* key) {
  return std::chrono::steady_clock::time_point(
      std::chrono::nanoseconds(input.at(key).get<std::int64_t>()));
}

constexpr double kOutputScale = 1e6;
constexpr std::uint64_t kOutputMask = 0xFFFFFFu;
constexpr std::uint64_t kBrakeBit = 1ull << 48u;

std::uint64_t pack_output(double output) {
  const auto scaled = static_cast<std::int64_t>(std::llround((output + 1.0) * kOutputScale));
  return static_cast<std::uint64_t>(scaled) & kOutputMask;
}

std::uint64_t pack(const MotorOutput& output) {
  return pack_output(output.left) | (pack_output(output.right) << 24u) |
         (output.brake ? kBrakeBit : 0u);
}

MotorOutput unpack(std::uint64_t packed) {
  const auto output = [](std::uint64_t bits) {
    return static_cast<double>(bits & kOutputMask) / kOutputScale - 1.0;
  };
  return {output(packed), output(packed >> 24u), (packed & kBrakeBit) != 0};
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

SimHal::SimHal(std::string socket_path)
    : socket_path_(std::move(socket_path)), motors_(pack(MotorOutput{})) {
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
  // 取れなければ前の値を使う。続けば時刻が古くなり、故障として扱われる
  const std::unique_lock lock(fast_mutex_, std::try_to_lock);
  if (lock.owns_lock()) {
    last_read_ = fast_;
  }
  return last_read_;
}

bool SimHal::write_motors(const MotorOutput& output) {
  motors_ = pack(output);
  return connected_;
}

bool SimHal::toggle_heartbeat() {
  heartbeat_ = !heartbeat_;
  return connected_;
}

SlowReadings SimHal::read_slow() {
  const std::lock_guard lock(slow_mutex_);
  return slow_;
}

bool SimHal::write_servo(double pan_deg, double tilt_deg) {
  const std::lock_guard lock(slow_mutex_);
  // 断った指令を、つながった後に送らない
  if (!connected_) {
    return false;
  }
  pan_deg_ = pan_deg;
  tilt_deg_ = tilt_deg;
  return true;
}

bool SimHal::release_servo() {
  const std::lock_guard lock(slow_mutex_);
  pan_deg_.reset();
  tilt_deg_.reset();
  return connected_;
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

std::string SimHal::command() {
  // 心拍を先に読む。後にすると、古い出力に新しい心拍を付けて送ることがある
  const bool heartbeat = heartbeat_;
  const MotorOutput motors = unpack(motors_);
  const std::lock_guard lock(slow_mutex_);
  json command{{"left", motors.left},    {"right", motors.right}, {"brake", motors.brake},
               {"heartbeat", heartbeat}, {"pan_deg", nullptr},    {"tilt_deg", nullptr}};
  if (pan_deg_ && tilt_deg_) {
    command["pan_deg"] = *pan_deg_;
    command["tilt_deg"] = *tilt_deg_;
  }
  return command.dump();
}

void SimHal::exchange(int fd) {
  ipc::FrameDecoder decoder;
  std::array<char, 4096> buffer{};
  auto next = std::chrono::steady_clock::now();
  while (true) {
    const bool last = stopping_;
    const auto frame = ipc::encode_frame(command());
    if (!frame || !send_all(fd, *frame) || last) {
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
    next = std::max(next + kExchangeInterval, std::chrono::steady_clock::now());
    std::this_thread::sleep_until(next);
  }
}

void SimHal::apply(const std::string& body) {
  const json input = json::parse(body);
  const json& cliff = input.at("cliff");
  FastInputs fast;
  fast.sampled_at = time_from(input, "fast_ns");
  fast.encoder_left = input.at("encoder_left").get<std::int64_t>();
  fast.encoder_right = input.at("encoder_right").get<std::int64_t>();
  fast.cliff_fl = cliff.at("front_left").get<bool>();
  fast.cliff_fr = cliff.at("front_right").get<bool>();
  fast.cliff_rl = cliff.at("rear_left").get<bool>();
  fast.cliff_rr = cliff.at("rear_right").get<bool>();
  fast.drive_power = input.at("drive_power").get<bool>();
  fast.encoder_ok = true;

  const json& ranges = input.at("ranges_m");
  SlowReadings slow;
  slow.imu_at = time_from(input, "imu_ns");
  slow.ranges_at = time_from(input, "ranges_ns");
  slow.battery_at = time_from(input, "battery_ns");
  slow.env_at = time_from(input, "env_ns");
  slow.imu.accel_mps2 = input.at("accel_mps2").get<std::array<double, 3>>();
  slow.imu.angle_integral_rad = input.at("angle_integral_rad").get<std::array<double, 3>>();
  slow.front_left = range_from(ranges.at("front_left"));
  slow.front_right = range_from(ranges.at("front_right"));
  slow.rear = range_from(ranges.at("rear"));
  slow.battery_v = optional_number(input.at("battery_v"));
  slow.temp_c = optional_number(input.at("temp_c"));
  slow.humid_pct = optional_number(input.at("humid_pct"));
  {
    const std::lock_guard lock(fast_mutex_);
    fast_ = fast;
  }
  {
    const std::lock_guard lock(slow_mutex_);
    slow_ = slow;
  }
  connected_ = true;
}

void SimHal::reset_inputs() {
  connected_ = false;
  {
    const std::lock_guard lock(fast_mutex_);
    fast_ = FastInputs{};
  }
  const std::lock_guard lock(slow_mutex_);
  slow_ = SlowReadings{};
}

}  // namespace robot_base::hal
