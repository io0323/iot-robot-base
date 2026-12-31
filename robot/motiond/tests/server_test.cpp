#include <gtest/gtest.h>

#include "client.hpp"
#include "fake_hal.hpp"
#include "robot_base/ipc/motion_server.hpp"
#include "robot_base/ipc/safety_server.hpp"

namespace robot_base {
namespace {

using core::Clock;
using test::milliseconds;

class Servers : public ::testing::Test {
 protected:
  Servers() {
    rig.in.now = now;
    shared.readings.set(rig.in.slow);
  }

  // 制御スレッドの1周
  void tick() {
    shared.fill(rig.in);
    rig.beating = false;
    shared.loop.set(rig.tick());
    shared.readings.set(rig.in.slow);
    now = rig.in.now;
  }
  void run(milliseconds duration) {
    for (milliseconds passed{0}; passed < duration; passed += milliseconds(20)) {
      communicate();
      tick();
    }
  }
  // 通信スレッドの1周
  void communicate() {
    safety.step();
    safety.publish(now);
    motion.step();
  }
  std::optional<nlohmann::json> result(test::Client& client) {
    for (int i = 0; i < 3; ++i) {
      communicate();
      tick();
    }
    communicate();
    return client.receive("result");
  }
  [[nodiscard]] core::SafetyOutput safety_now() const { return shared.loop.get().safety; }

  test::TempDir dir;
  // サーバーは実際の時計で期限を調べるため、同じ時計から始める
  Clock::time_point now{Clock::now()};
  test::Rig rig;
  ipc::SharedState shared;
  std::string mark_path{dir.path + "/estop.json"};
  ipc::EstopMark mark{mark_path};
  ipc::SafetyServer safety{dir.path + "/safety.sock", shared, mark};
  ipc::MotionServer motion{dir.path + "/motion.sock", shared, test::default_config()};
};

class RunningServers : public Servers {
 protected:
  void SetUp() override {
    client.emplace(dir.path + "/safety.sock");
    for (int i = 0; i < 60; ++i) {
      tick();
    }
    ASSERT_TRUE(shared.loop.get().self_test_passed);
  }

  std::optional<test::Client> client;
};

constexpr const char* kEstop = R"({"type":"estop","request_id":"e"})";
constexpr const char* kRelease = R"({"type":"release","request_id":"r"})";

TEST_F(Servers, EstopIsAnsweredAfterTheLoopAppliedItAndTheMarkIsWritten) {
  test::Client client(dir.path + "/safety.sock");
  tick();
  client.send(kEstop);
  communicate();
  EXPECT_FALSE(client.receive("result"));
  EXPECT_EQ(mark.load(), 0u);

  tick();
  EXPECT_EQ(safety_now().state, core::Safety::EStop);
  communicate();
  EXPECT_EQ(mark.load(), core::AppEstop);
  const auto answer = client.receive("result");
  ASSERT_TRUE(answer);
  EXPECT_EQ(answer->at("request_id"), "e");
  EXPECT_EQ(answer->at("ok"), true);
}

TEST_F(Servers, EstopIsNotConfirmedWhileTheOutputFails) {
  test::Client client(dir.path + "/safety.sock");
  rig.hal.write_ok = false;
  client.send(kEstop);
  EXPECT_FALSE(result(client));
}

TEST_F(Servers, EstopHoldsEvenIfTheMarkCannotBeWritten) {
  std::filesystem::create_directory(mark_path);
  test::Client client(dir.path + "/safety.sock");
  client.send(kEstop);
  const auto answer = result(client);
  ASSERT_TRUE(answer);
  EXPECT_EQ(answer->at("ok"), true);
  EXPECT_EQ(safety_now().state, core::Safety::EStop);
  // 書けるようになったら、書き直す
  std::filesystem::remove(mark_path);
  now += milliseconds(1100);
  safety.publish(now);
  EXPECT_EQ(mark.load(), core::AppEstop);
}

TEST_F(Servers, MalformedEstopStillStops) {
  test::Client client(dir.path + "/safety.sock");
  client.send(R"({"type":"estop"})");
  communicate();
  tick();
  EXPECT_EQ(safety_now().state, core::Safety::EStop);
}

TEST_F(Servers, ClearingIsRefusedDuringTheSelfTest) {
  test::Client client(dir.path + "/safety.sock");
  client.send(R"({"type":"ack","request_id":"a","reasons":["RESTARTED"]})");
  EXPECT_EQ(result(client)->at("code"), "REASON_REMAINS");
  client.send(kRelease);
  EXPECT_EQ(result(client)->at("code"), "INVALID_STATE");
  EXPECT_EQ(safety_now().reasons, core::Restarted);
}

TEST_F(RunningServers, AckThenDriveThenEstopThenRelease) {
  client->send(R"({"type":"ack","request_id":"a","reasons":["RESTARTED"]})");
  EXPECT_EQ(result(*client)->at("ok"), true);
  EXPECT_EQ(safety_now().state, core::Safety::Ok);
  client->send(kEstop);
  EXPECT_EQ(result(*client)->at("ok"), true);
  client->send(kRelease);
  EXPECT_EQ(result(*client)->at("ok"), true);
  EXPECT_EQ(mark.load(), 0u);
  EXPECT_EQ(safety_now().state, core::Safety::Ok);
}

TEST_F(RunningServers, DrivePowerOffWritesTheMarkAndCannotBeReleasedAtOnce) {
  rig.hal.inputs.drive_power = false;
  run(milliseconds(60));
  communicate();
  EXPECT_EQ(mark.load(), core::DrivePowerOff);
  client->send(kRelease);
  EXPECT_EQ(result(*client)->at("code"), "REASON_REMAINS");
  EXPECT_EQ(mark.load(), core::DrivePowerOff);
}

TEST_F(RunningServers, ReleaseIsRefusedIfTheMarkCannotBeRemoved) {
  client->send(kEstop);
  ASSERT_TRUE(result(*client));
  std::filesystem::remove(mark_path);
  std::filesystem::create_directory(mark_path);
  client->send(kRelease);
  EXPECT_EQ(result(*client)->at("code"), "BACKEND_UNAVAILABLE");
  EXPECT_EQ(safety_now().state, core::Safety::EStop);
}

// 解除の後に来た緊急停止を、通信と制御のどの順番でも残す
TEST_F(RunningServers, LaterEstopSurvivesAReleaseInEveryOrder) {
  // 解除を送った後の6つの区切りで、制御の周 (1) と通信の周 (0) をすべての順番で並べる
  constexpr unsigned kSteps = 6;
  for (unsigned order = 0; order < (1u << kSteps); ++order) {
    for (unsigned estop_at = 0; estop_at <= kSteps; ++estop_at) {
      SCOPED_TRACE("order " + std::to_string(order) + ", estop at " + std::to_string(estop_at));
      client->send(R"({"type":"estop","request_id":"first"})");
      ASSERT_TRUE(result(*client));
      client->send(kRelease);
      for (unsigned step = 0; step < kSteps; ++step) {
        if (step == estop_at) {
          client->send(R"({"type":"estop","request_id":"second"})");
        }
        if ((order >> step & 1u) != 0) {
          tick();
        } else {
          communicate();
        }
      }
      if (estop_at == kSteps) {
        client->send(R"({"type":"estop","request_id":"second"})");
      }
      for (int i = 0; i < 4; ++i) {
        communicate();
        tick();
      }
      communicate();
      ASSERT_EQ(safety_now().state, core::Safety::EStop);
      ASSERT_EQ(mark.load(), core::AppEstop);
      bool answered = false;
      while (const auto answer = client->receive("result")) {
        answered = answered || answer->at("request_id") == "second";
      }
      ASSERT_TRUE(answered);
    }
  }
}

TEST_F(Servers, SafetyIsSentPeriodicallyAndOnChange) {
  test::Client client(dir.path + "/safety.sock");
  safety.step();
  tick();
  const auto start = now;
  safety.publish(start);
  ASSERT_TRUE(client.receive("safety"));
  safety.publish(start + milliseconds(199));
  EXPECT_FALSE(client.receive("safety"));
  safety.publish(start + milliseconds(200));
  ASSERT_TRUE(client.receive("safety"));

  shared.request_estop();
  tick();
  safety.publish(start + milliseconds(201));
  const auto changed = client.receive("safety");
  ASSERT_TRUE(changed);
  EXPECT_EQ(changed->at("safety"), "E_STOP");
}

TEST_F(Servers, ReportsWhetherTheApiIsConnected) {
  communicate();
  EXPECT_FALSE(shared.api_connected);
  {
    const test::Client client(dir.path + "/safety.sock");
    communicate();
    EXPECT_TRUE(shared.api_connected);
  }
  communicate();
  EXPECT_FALSE(shared.api_connected);
}

TEST_F(Servers, PassesTheApiBeatToTheLoop) {
  test::Client client(dir.path + "/safety.sock");
  communicate();
  EXPECT_FALSE(shared.api_beat_at.get());
  const auto before = Clock::now();
  client.send(R"({"type":"beat"})");
  communicate();
  ASSERT_TRUE(shared.api_beat_at.get());
  EXPECT_GE(*shared.api_beat_at.get(), before);
  core::LoopInputs inputs;
  shared.fill(inputs);
  EXPECT_EQ(inputs.api_beat_at, shared.api_beat_at.get());
}

std::string velocity(const std::string& source, double linear, double angular,
                     Clock::time_point expires) {
  return nlohmann::json{
      {"type", "velocity"},
      {"source", source},
      {"linear_mps", linear},
      {"angular_rps", angular},
      {"expires_mono_ns",
       std::chrono::duration_cast<std::chrono::nanoseconds>(expires.time_since_epoch()).count()}}
      .dump();
}

TEST_F(Servers, VelocityIsUsedOnlyInItsOwnMode) {
  test::Client client(dir.path + "/motion.sock");
  const auto expires = Clock::now() + milliseconds(200);
  const auto send = [&](const std::string& body) {
    client.send(body);
    motion.step();
    return shared.command.get();
  };
  EXPECT_FALSE(send(velocity("MANUAL", 0.3, 0, expires)).expires_at);
  EXPECT_TRUE(send(R"({"type":"beat","mode":"MANUAL"})").beat_at);
  EXPECT_FALSE(send(velocity("PATROL", 0.3, 0, expires)).expires_at);
  EXPECT_FALSE(send(velocity("ACTION", 0.3, 0, expires)).expires_at);
  // 設定の上限ちょうどは使い、超えたら丸めずに捨てる
  EXPECT_FALSE(send(velocity("MANUAL", 0.31, 0, expires)).expires_at);
  EXPECT_FALSE(send(velocity("MANUAL", -0.151, 0, expires)).expires_at);
  EXPECT_FALSE(send(velocity("MANUAL", 0, -1.01, expires)).expires_at);
  const auto command = send(velocity("MANUAL", 0.3, -1.0, expires));
  EXPECT_EQ(command.expires_at, expires);
  EXPECT_EQ(command.twist.linear_mps, 0.3);
  EXPECT_TRUE(send(R"({"type":"beat","mode":"MANUAL"})").expires_at);
  // モードが変わったら、前の指令は残さない
  EXPECT_FALSE(send(R"({"type":"beat","mode":"IDLE"})").expires_at);
  EXPECT_EQ(shared.command.get().twist.linear_mps, 0.0);
}

TEST_F(Servers, FarExpiryIsShortened) {
  test::Client client(dir.path + "/motion.sock");
  client.send(R"({"type":"beat","mode":"MANUAL"})");
  client.send(velocity("MANUAL", 0.3, 0, Clock::now() + std::chrono::hours(1)));
  motion.step();
  EXPECT_LE(*shared.command.get().expires_at, Clock::now() + milliseconds(300));
}

TEST_F(Servers, HeadIsUsedOnlyInAMovingMode) {
  test::Client client(dir.path + "/motion.sock");
  const std::string head = R"({"type":"head","pan_deg":10,"tilt_deg":5,"max_dps":60})";
  client.send(head);
  motion.step();
  EXPECT_FALSE(shared.head_target.get());
  client.send(R"({"type":"beat","mode":"MANUAL"})");
  client.send(head);
  motion.step();
  ASSERT_TRUE(shared.head_target.get());
  EXPECT_EQ(shared.head_target.get()->pan_deg, 10.0);
}

TEST_F(Servers, TelemetryHidesStaleReadings) {
  test::Client client(dir.path + "/motion.sock");
  motion.step();
  hal::SlowReadings readings;
  readings.ranges_at = readings.battery_at = readings.env_at = now;
  readings.front_left = {hal::Range::Kind::Measured, 1.0};
  readings.battery_v = 7.5;
  readings.temp_c = 20;
  shared.readings.set(readings);
  motion.publish(now);
  auto telemetry = client.receive("telemetry");
  ASSERT_TRUE(telemetry);
  EXPECT_EQ(telemetry->at("battery_v"), 7.5);
  EXPECT_EQ(telemetry->at("ranges_m").at("front_left"), 1.0);
  EXPECT_TRUE(telemetry->at("speed_mps").is_null());
  motion.publish(now + milliseconds(5001));
  telemetry = client.receive("telemetry");
  ASSERT_TRUE(telemetry);
  EXPECT_TRUE(telemetry->at("battery_v").is_null());
  EXPECT_TRUE(telemetry->at("temp_c").is_null());
  EXPECT_TRUE(telemetry->at("ranges_m").at("front_left").is_null());
}

TEST_F(Servers, OversizedMessageClosesOnlyThatConnection) {
  test::Client bad(dir.path + "/motion.sock");
  test::Client good(dir.path + "/motion.sock");
  bad.send_raw("\xff\xff\xff\xff");
  motion.step();
  motion.publish(now);
  EXPECT_FALSE(bad.receive("telemetry"));
  EXPECT_TRUE(bad.closed);
  EXPECT_TRUE(good.receive("telemetry"));
}

}  // namespace
}  // namespace robot_base
