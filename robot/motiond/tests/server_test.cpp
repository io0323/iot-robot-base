#include <gtest/gtest.h>

#include "client.hpp"
#include "fake_hal.hpp"
#include "robot_base/ipc/motion_server.hpp"
#include "robot_base/ipc/safety_server.hpp"

namespace robot_base {
namespace {

using std::chrono::milliseconds;

class Servers : public ::testing::Test {
 protected:
  void tick() { shared.publish_loop(loop.tick(shared.estops_requested())); }

  test::TempDir dir;
  test::FakeHal hal;
  core::ControlLoop loop{hal};
  ipc::SharedState shared;
  ipc::SafetyServer safety{dir.path + "/safety.sock", shared};
  ipc::MotionServer motion{dir.path + "/motion.sock", shared};
  core::Clock::time_point now{std::chrono::seconds(100)};
};

TEST_F(Servers, EstopIsAnsweredOnlyAfterTheLoopAppliedIt) {
  test::Client client(dir.path + "/safety.sock");
  tick();
  client.send(R"({"type":"estop","request_id":"r1"})");
  safety.step();
  safety.publish(now);
  EXPECT_FALSE(client.receive("result"));

  tick();
  safety.publish(now);
  const auto result = client.receive("result");
  ASSERT_TRUE(result);
  EXPECT_EQ(result->at("request_id"), "r1");
  EXPECT_EQ(result->at("ok"), true);
  EXPECT_EQ(shared.loop().safety.state, core::Safety::EStop);
}

TEST_F(Servers, EstopIsNotConfirmedWhileTheOutputFails) {
  test::Client client(dir.path + "/safety.sock");
  hal.write_ok = false;
  client.send(R"({"type":"estop","request_id":"r1"})");
  safety.step();
  tick();
  safety.publish(now);
  EXPECT_FALSE(client.receive("result"));
}

TEST_F(Servers, MalformedEstopStillStops) {
  test::Client client(dir.path + "/safety.sock");
  client.send(R"({"type":"estop"})");
  safety.step();
  tick();
  EXPECT_EQ(shared.loop().safety.state, core::Safety::EStop);
}

TEST_F(Servers, AckAndReleaseAreRefused) {
  test::Client client(dir.path + "/safety.sock");
  client.send(R"({"type":"ack","request_id":"a","reasons":["RESTARTED"]})");
  client.send(R"({"type":"release","request_id":"b"})");
  safety.step();
  tick();
  for (const char* id : {"a", "b"}) {
    const auto result = client.receive("result");
    ASSERT_TRUE(result);
    EXPECT_EQ(result->at("request_id"), id);
    EXPECT_EQ(result->at("code"), "INVALID_STATE");
  }
  EXPECT_EQ(shared.loop().safety.reasons, core::Restarted);
}

TEST_F(Servers, SafetyIsSentPeriodicallyAndOnChange) {
  test::Client client(dir.path + "/safety.sock");
  safety.step();
  tick();
  safety.publish(now);
  ASSERT_TRUE(client.receive("safety"));
  safety.publish(now + milliseconds(199));
  EXPECT_FALSE(client.receive("safety"));
  safety.publish(now + milliseconds(200));
  ASSERT_TRUE(client.receive("safety"));

  shared.request_estop();
  tick();
  safety.publish(now + milliseconds(201));
  const auto changed = client.receive("safety");
  ASSERT_TRUE(changed);
  EXPECT_EQ(changed->at("safety"), "E_STOP");
}

TEST_F(Servers, BootAckAndVelocityDoNotChangeAnything) {
  test::Client client(dir.path + "/motion.sock");
  client.send(R"({"type":"boot_ack"})");
  client.send(
      R"({"type":"velocity","source":"MANUAL","linear_mps":0.3,"angular_rps":0,"expires_mono_ns":1})");
  motion.step();
  tick();
  motion.publish(now);
  const auto telemetry = client.receive("telemetry");
  ASSERT_TRUE(telemetry);
  EXPECT_EQ(telemetry->at("safety"), "SAFE_STOP");
  EXPECT_EQ(telemetry->at("reasons"), nlohmann::json({"RESTARTED"}));
  EXPECT_EQ(hal.outputs.back().left, 0.0);
}

TEST_F(Servers, OversizedMessageClosesOnlyThatConnection) {
  test::Client bad(dir.path + "/motion.sock");
  test::Client good(dir.path + "/motion.sock");
  bad.send_raw("\xff\xff\xff\xff");
  motion.step();
  tick();
  motion.publish(now);
  EXPECT_FALSE(bad.receive("telemetry"));
  EXPECT_TRUE(bad.closed);
  EXPECT_TRUE(good.receive("telemetry"));
}

}  // namespace
}  // namespace robot_base
