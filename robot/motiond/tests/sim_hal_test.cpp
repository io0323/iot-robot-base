#include "robot_base/hal/sim_hal.hpp"

#include <gtest/gtest.h>

#include <optional>
#include <thread>

#include "client.hpp"

namespace robot_base {
namespace {

nlohmann::json inputs() {
  const auto now = std::chrono::steady_clock::now().time_since_epoch();
  const auto ns = std::chrono::duration_cast<std::chrono::nanoseconds>(now).count();
  auto message = nlohmann::json::parse(
      R"({"encoder_left":7,"encoder_right":8,
        "cliff":{"front_left":false,"front_right":false,"rear_left":false,"rear_right":false},
        "drive_power":true,"ranges_m":{"front_left":1.5,"front_right":"OUT_OF_RANGE","rear":null},
        "accel_mps2":[0,0,9.8],"angle_integral_rad":[0,0,1],
        "battery_v":7.8,"temp_c":24,"humid_pct":45})");
  for (const char* key : {"fast_ns", "imu_ns", "ranges_ns", "battery_ns", "env_ns"}) {
    message[key] = ns;
  }
  return message;
}

template <typename Condition>
bool until(Condition condition) {
  for (int i = 0; i < 400; ++i) {
    if (condition()) {
      return true;
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
  }
  return false;
}

TEST(SimHal, ReturnsDangerousValuesUnlessConnected) {
  const test::TempDir dir;
  const std::string path = dir.path + "/world.sock";
  const int listener = ::socket(AF_UNIX, SOCK_STREAM, 0);
  const sockaddr_un address = test::address_of(path);
  ASSERT_EQ(::bind(listener, reinterpret_cast<const sockaddr*>(&address), sizeof(address)), 0);
  ASSERT_EQ(::listen(listener, 1), 0);

  std::optional<hal::SimHal> sim(std::in_place, path);
  hal::Hal& fast = *sim;
  hal::SlowBus& slow = *sim;
  EXPECT_TRUE(fast.read().cliff_fl);
  EXPECT_FALSE(fast.read().drive_power);
  EXPECT_FALSE(fast.read().sampled_at);
  EXPECT_FALSE(slow.read_slow().imu_at);
  // 届かない出力を、書けたことにしない
  EXPECT_FALSE(fast.write_motors({0.5, -0.25, false}));
  EXPECT_FALSE(fast.toggle_heartbeat());
  EXPECT_FALSE(slow.write_servo(10, 20));
  EXPECT_FALSE(slow.release_servo());

  const int world = ::accept(listener, nullptr, nullptr);
  const std::string frame = *ipc::encode_frame(inputs().dump());
  ASSERT_EQ(::send(world, frame.data(), frame.size(), 0), static_cast<ssize_t>(frame.size()));
  ASSERT_TRUE(until([&] { return fast.read().drive_power; }));
  EXPECT_FALSE(fast.read().cliff_rr);
  EXPECT_EQ(fast.read().encoder_right, 8);
  EXPECT_TRUE(fast.read().sampled_at);
  ASSERT_TRUE(until([&] { return slow.read_slow().imu_at.has_value(); }));
  const auto readings = slow.read_slow();
  EXPECT_EQ(readings.imu.angle_integral_rad[2], 1.0);
  EXPECT_EQ(readings.front_left.kind, hal::Range::Kind::Measured);
  EXPECT_EQ(readings.front_right.kind, hal::Range::Kind::OutOfRange);
  EXPECT_EQ(readings.rear.kind, hal::Range::Kind::Fault);
  EXPECT_TRUE(until([&] { return fast.write_motors({0.5, -0.25, false}); }));

  // 最初の1通が送られてから、首の指令を出す
  char first_byte = 0;
  ASSERT_EQ(::recv(world, &first_byte, 1, MSG_PEEK), 1);
  EXPECT_TRUE(slow.write_servo(10, 20));

  // 終わるときは、最後の出力を送ってから切る
  fast.write_motors({0.125, 0.0, true});
  sim.reset();
  ipc::FrameDecoder decoder;
  std::array<char, 4096> buffer{};
  ssize_t size = 0;
  while ((size = ::recv(world, buffer.data(), buffer.size(), 0)) > 0) {
    decoder.feed(buffer.data(), static_cast<std::size_t>(size));
  }
  nlohmann::json last, first;
  bool drove = false;
  while (const auto body = decoder.next()) {
    last = nlohmann::json::parse(*body);
    first = first.is_null() ? last : first;
    drove = drove || (std::abs(last.at("right").get<double>() + 0.25) < 1e-6 &&
                      !last.at("brake").get<bool>());
  }
  EXPECT_TRUE(drove);
  EXPECT_NEAR(last.at("left").get<double>(), 0.125, 1e-6);
  EXPECT_EQ(last.at("brake"), true);
  EXPECT_EQ(last.at("heartbeat"), true);
  // 最初の指令までは、首の信号を出さない
  EXPECT_TRUE(first.at("pan_deg").is_null());
  EXPECT_EQ(last.at("pan_deg"), 10);
  ::close(world);
  ::close(listener);
}

TEST(SimHal, BecomesDangerousAgainWhenDisconnected) {
  const test::TempDir dir;
  const std::string path = dir.path + "/world.sock";
  const int listener = ::socket(AF_UNIX, SOCK_STREAM, 0);
  const sockaddr_un address = test::address_of(path);
  ASSERT_EQ(::bind(listener, reinterpret_cast<const sockaddr*>(&address), sizeof(address)), 0);
  ASSERT_EQ(::listen(listener, 1), 0);
  hal::SimHal sim(path);
  const int world = ::accept(listener, nullptr, nullptr);
  const std::string frame = *ipc::encode_frame(inputs().dump());
  ASSERT_EQ(::send(world, frame.data(), frame.size(), 0), static_cast<ssize_t>(frame.size()));
  ASSERT_TRUE(until([&] { return sim.read().drive_power; }));
  ::close(world);
  EXPECT_TRUE(until([&] { return !sim.read().drive_power && sim.read().cliff_fl; }));
  EXPECT_TRUE(until([&] { return !sim.read_slow().imu_at && !sim.write_motors({}); }));
  ::close(listener);
}

}  // namespace
}  // namespace robot_base
