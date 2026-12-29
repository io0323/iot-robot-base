#include "robot_base/hal/sim_hal.hpp"

#include <gtest/gtest.h>

#include <thread>

#include "client.hpp"

namespace robot_base {
namespace {

constexpr const char* kInputs =
    R"({"encoder_left":7,"encoder_right":8,
        "cliff":{"front_left":false,"front_right":false,"rear_left":false,"rear_right":false},
        "drive_power":true,"ranges_m":{"front_left":1.5,"front_right":"OUT_OF_RANGE","rear":null},
        "yaw_deg":0,"battery_v":7.8,"temp_c":24,"humid_pct":45})";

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

  hal::SimHal sim(path);
  hal::Hal& fast = sim;
  hal::SlowBus& slow = sim;
  EXPECT_TRUE(fast.read().cliff_fl);
  EXPECT_FALSE(fast.read().drive_power);
  EXPECT_FALSE(slow.read({}).read_at);

  const int world = ::accept(listener, nullptr, nullptr);
  const std::string frame = *ipc::encode_frame(kInputs);
  ASSERT_EQ(::send(world, frame.data(), frame.size(), 0), static_cast<ssize_t>(frame.size()));
  ASSERT_TRUE(until([&] { return fast.read().drive_power; }));
  EXPECT_FALSE(fast.read().cliff_rr);
  EXPECT_EQ(fast.read().encoder_right, 8);
  ASSERT_TRUE(until([&] { return slow.read({}).read_at.has_value(); }));
  const auto readings = slow.read({});
  EXPECT_EQ(readings.front_left.kind, hal::Range::Kind::Measured);
  EXPECT_EQ(readings.front_right.kind, hal::Range::Kind::OutOfRange);
  EXPECT_EQ(readings.rear.kind, hal::Range::Kind::Fault);

  ::close(world);
  EXPECT_TRUE(until([&] { return !fast.read().drive_power && fast.read().cliff_fl; }));
  EXPECT_TRUE(until([&] { return !slow.read({}).read_at; }));
  ::close(listener);
}

}  // namespace
}  // namespace robot_base
