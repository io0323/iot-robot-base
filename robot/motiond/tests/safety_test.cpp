#include "robot_base/core/safety.hpp"

#include <gtest/gtest.h>

#include <array>
#include <limits>
#include <random>
#include <sstream>

namespace robot_base::core {
namespace {

using std::chrono::milliseconds;

constexpr double kNan = std::numeric_limits<double>::quiet_NaN();

SafetyInputs healthy(Clock::time_point now) {
  SafetyInputs in;
  in.now = now;
  in.behavior_beat_at = in.api_beat_at = now;
  in.range_front_left_m = in.range_front_right_m = in.range_rear_m = 2.0;
  in.cliff_fl = in.cliff_fr = in.cliff_rl = in.cliff_rr = false;
  in.battery_v = 7.8;
  in.drive_power = in.sensors_ok = in.api_connected = in.self_test_passed = true;
  in.wheels_ok = in.timing_ok = in.brake_ok = in.wheels_still = true;
  in.tilt_measured_at = now;
  in.limit_mps = 0.3;
  return in;
}

class SafetyTable : public ::testing::Test {
 protected:
  // change を加えた入力で、20 ms ごとに進める
  template <typename Change>
  SafetyOutput run(milliseconds duration, Change change) {
    for (milliseconds passed{0}; passed < duration; passed += milliseconds(20)) {
      now += milliseconds(20);
      SafetyInputs in = healthy(now);
      change(in);
      out = safety.evaluate(in);
    }
    return out;
  }
  SafetyOutput run(milliseconds duration) {
    return run(duration, [](SafetyInputs&) {});
  }
  void make_ok() {
    run(milliseconds(1100));
    ASSERT_TRUE(safety.acknowledge(Restarted));
    ASSERT_EQ(run(milliseconds(20)).state, Safety::Ok);
  }
  void expect_stopped(std::uint32_t reasons) {
    EXPECT_EQ(out.reasons, reasons);
    EXPECT_NE(out.state, Safety::Ok);
    EXPECT_FALSE(out.allow.forward || out.allow.backward || out.allow.rotate);
    EXPECT_EQ(out.allow.limit_mps, 0.0);
  }

  Clock::time_point now{std::chrono::seconds(100)};
  SafetySupervisor safety{0};
  SafetyOutput out{};
};

TEST_F(SafetyTable, DefaultInputsAreDangerous) {
  const SafetyOutput output = safety.evaluate(SafetyInputs{});
  EXPECT_EQ(output.reasons, Restarted | Cliff | LowBattery | SensorFault);
  EXPECT_EQ(safety.evaluate(SafetyInputs{}).reasons & DrivePowerOff, DrivePowerOff);
  EXPECT_FALSE(safety.acknowledge(Restarted));
}

TEST_F(SafetyTable, RestartedNeedsThePassedSelfTest) {
  run(milliseconds(1100), [](SafetyInputs& in) { in.self_test_passed = false; });
  expect_stopped(Restarted);
  EXPECT_FALSE(safety.acknowledge(Restarted));
  run(milliseconds(20));
  expect_stopped(Restarted);
  EXPECT_TRUE(safety.acknowledge(Restarted));
  EXPECT_EQ(run(milliseconds(20)).state, Safety::Ok);
}

TEST_F(SafetyTable, CommLostWithoutTheFirstCommand) {
  make_ok();
  const auto manual = [](SafetyInputs& in) { in.manual = true; };
  EXPECT_EQ(run(milliseconds(1000), manual).reasons, 0u);
  run(milliseconds(20), manual);
  expect_stopped(CommLost);
}

TEST_F(SafetyTable, CommLostWhenTheCommandExpires) {
  make_ok();
  const auto expires = now + milliseconds(100);
  const auto manual = [&](SafetyInputs& in) {
    in.manual = true;
    in.drive_expires_at = expires;
  };
  EXPECT_EQ(run(milliseconds(80), manual).reasons, 0u);
  run(milliseconds(20), manual);
  expect_stopped(CommLost);
  // 期限が切れたままなら、確認しても消えない
  EXPECT_FALSE(safety.acknowledge(CommLost));
  run(milliseconds(20), [](SafetyInputs& in) { in.api_connected = false; });
  EXPECT_FALSE(safety.acknowledge(CommLost));
  run(milliseconds(20));
  EXPECT_TRUE(safety.acknowledge(CommLost));
}

TEST_F(SafetyTable, ExpiredCommandOutsideManualIsNotCommLost) {
  make_ok();
  const auto past = now;
  EXPECT_EQ(run(milliseconds(40), [&](SafetyInputs& in) { in.drive_expires_at = past; }).reasons,
            0u);
}

TEST_F(SafetyTable, CliffLatchesOnASingleReading) {
  using Member = bool SafetyInputs::*;
  struct Row {
    Member sensor;
    bool forward, backward;
  };
  for (const Row& row :
       {Row{&SafetyInputs::cliff_fl, false, true}, Row{&SafetyInputs::cliff_fr, false, true},
        Row{&SafetyInputs::cliff_rl, true, false}, Row{&SafetyInputs::cliff_rr, true, false}}) {
    safety = SafetySupervisor(0);
    make_ok();
    const auto cliff = [&](SafetyInputs& in) { in.*row.sensor = true; };
    run(milliseconds(20), cliff);
    expect_stopped(Cliff);
    run(milliseconds(1000));
    expect_stopped(Cliff);  // なくなっただけでは消えない
    run(milliseconds(20), cliff);
    EXPECT_TRUE(safety.acknowledge(Cliff));
    run(milliseconds(200), cliff);
    EXPECT_EQ(out.state, Safety::Ok);
    EXPECT_EQ(out.allow.forward, row.forward);
    EXPECT_EQ(out.allow.backward, row.backward);
    EXPECT_FALSE(out.allow.rotate);
    EXPECT_EQ(out.allow.limit_mps, 0.08);
    // 離れたら通常に戻り、もう一度検出したら止まる
    run(milliseconds(20));
    EXPECT_TRUE(out.allow.forward && out.allow.backward && out.allow.rotate);
    EXPECT_EQ(out.allow.limit_mps, 0.3);
    run(milliseconds(20), cliff);
    expect_stopped(Cliff);
  }
}

TEST_F(SafetyTable, AnotherCliffStopsAgainAndBothSidesBlockEverything) {
  make_ok();
  run(milliseconds(20), [](SafetyInputs& in) { in.cliff_fl = true; });
  EXPECT_TRUE(safety.acknowledge(Cliff));
  const auto both = [](SafetyInputs& in) { in.cliff_fl = in.cliff_rr = true; };
  run(milliseconds(20), both);
  expect_stopped(Cliff);
  EXPECT_TRUE(safety.acknowledge(Cliff));
  run(milliseconds(20), both);
  EXPECT_EQ(out.state, Safety::Ok);
  EXPECT_FALSE(out.allow.forward || out.allow.backward || out.allow.rotate);
  EXPECT_EQ(out.allow.limit_mps, 0.0);
}

TEST_F(SafetyTable, CliffLimitNeverRaisesALowerSetting) {
  make_ok();
  const auto slow = [](SafetyInputs& in) {
    in.cliff_fl = true;
    in.limit_mps = 0.05;
  };
  run(milliseconds(20), slow);
  EXPECT_TRUE(safety.acknowledge(Cliff));
  EXPECT_EQ(run(milliseconds(20), slow).allow.limit_mps, 0.05);
}

TEST_F(SafetyTable, TiltNeedsMoreThanThirtyDegreesFor100Ms) {
  make_ok();
  EXPECT_EQ(run(milliseconds(500), [](SafetyInputs& in) { in.tilt_deg = 30; }).reasons, 0u);
  EXPECT_EQ(run(milliseconds(100), [](SafetyInputs& in) { in.tilt_deg = -30.1; }).reasons, 0u);
  EXPECT_EQ(run(milliseconds(20)).reasons, 0u);  // 途切れたら数え直す
  const auto tilted = [](SafetyInputs& in) { in.tilt_deg = 35; };
  EXPECT_EQ(run(milliseconds(100), tilted).reasons, 0u);
  run(milliseconds(20), tilted);
  expect_stopped(Tilt);
  run(milliseconds(2000), [](SafetyInputs& in) { in.tilt_deg = 10.1; });
  EXPECT_FALSE(safety.acknowledge(Tilt));
  const auto level = [](SafetyInputs& in) { in.tilt_deg = 10; };
  run(milliseconds(1000), level);
  EXPECT_FALSE(safety.acknowledge(Tilt));
  run(milliseconds(20), level);
  EXPECT_TRUE(safety.acknowledge(Tilt));
}

TEST_F(SafetyTable, TiltIsCountedFromTheMeasurement) {
  make_ok();
  const auto tilted = [](SafetyInputs& in) {
    in.tilt_deg = 35;
    in.tilt_measured_at = in.now - milliseconds(20);
  };
  EXPECT_EQ(run(milliseconds(80), tilted).reasons, 0u);
  run(milliseconds(20), tilted);
  expect_stopped(Tilt);
}

TEST_F(SafetyTable, UnknownTiltIsDangerous) {
  make_ok();
  const auto unknown = [](SafetyInputs& in) {
    in.tilt_deg = kNan;
    in.tilt_measured_at.reset();
  };
  run(milliseconds(120), unknown);
  expect_stopped(Tilt);
  run(milliseconds(2000), unknown);
  EXPECT_FALSE(safety.acknowledge(Tilt));
}

TEST_F(SafetyTable, BehaviorLostOnlyWhileMoving) {
  make_ok();
  const auto beat = now;
  const auto silent = [&](SafetyInputs& in) {
    in.moving_mode = true;
    in.behavior_beat_at = beat;
  };
  EXPECT_EQ(run(milliseconds(280), silent).reasons, 0u);
  run(milliseconds(20), silent);
  expect_stopped(BehaviorLost);
  run(milliseconds(1000));
  EXPECT_FALSE(safety.acknowledge(BehaviorLost));
  run(milliseconds(20));
  EXPECT_TRUE(safety.acknowledge(BehaviorLost));
  EXPECT_EQ(run(milliseconds(2000), [](SafetyInputs& in) { in.behavior_beat_at.reset(); }).reasons,
            0u);
  run(milliseconds(20), [](SafetyInputs& in) {
    in.moving_mode = true;
    in.behavior_beat_at.reset();
  });
  expect_stopped(BehaviorLost);
}

TEST_F(SafetyTable, ApiLostOnlyWhileMovingByItself) {
  make_ok();
  const auto beat = now;
  const auto silent = [&](SafetyInputs& in) { in.api_beat_at = beat; };
  // 操縦と待機では、心拍がなくても止めない。操縦の指令の途絶えは CommLost が見る
  EXPECT_EQ(run(milliseconds(300), silent).reasons, 0u);
  const auto alone = [&](SafetyInputs& in) {
    silent(in);
    in.moving_mode = in.autonomous = true;
  };
  EXPECT_EQ(run(milliseconds(180), alone).reasons, 0u);
  run(milliseconds(20), alone);
  expect_stopped(ApiLost);
  EXPECT_FALSE(safety.acknowledge(ApiLost));
  run(milliseconds(1000));
  EXPECT_FALSE(safety.acknowledge(ApiLost));
  run(milliseconds(20));
  expect_stopped(ApiLost);  // 心拍が戻っただけでは消えない
  EXPECT_TRUE(safety.acknowledge(ApiLost));
  EXPECT_EQ(run(milliseconds(20)).state, Safety::Ok);
}

TEST_F(SafetyTable, ApiLostAtOnceWhenDisconnected) {
  make_ok();
  run(milliseconds(2000), [](SafetyInputs& in) {
    in.api_connected = false;
    in.api_beat_at.reset();
  });
  EXPECT_EQ(out.reasons, 0u);  // 待機中は、確認が必要な状態にしない
  run(milliseconds(1100));
  run(milliseconds(20), [](SafetyInputs& in) {
    in.autonomous = true;
    in.api_connected = false;  // 最後の心拍は新しい
  });
  expect_stopped(ApiLost);
  run(milliseconds(1100));
  EXPECT_TRUE(safety.acknowledge(ApiLost));
  // つながっていても、心拍を一度も受け取っていなければ動かさない
  run(milliseconds(20), [](SafetyInputs& in) {
    in.autonomous = true;
    in.api_beat_at.reset();
  });
  expect_stopped(ApiLost);
}

TEST_F(SafetyTable, LowBatteryCannotBeCleared) {
  make_ok();
  EXPECT_EQ(run(milliseconds(20), [](SafetyInputs& in) { in.battery_v = 6.8; }).reasons, 0u);
  run(milliseconds(20), [](SafetyInputs& in) { in.battery_v = 6.79; });
  expect_stopped(LowBattery);
  run(milliseconds(5000));
  EXPECT_FALSE(safety.acknowledge(LowBattery));
  run(milliseconds(20));
  expect_stopped(LowBattery);
}

TEST_F(SafetyTable, UnknownBatteryIsLow) {
  make_ok();
  run(milliseconds(20), [](SafetyInputs& in) { in.battery_v = kNan; });
  expect_stopped(LowBattery);
}

TEST_F(SafetyTable, SensorFaultNeedsOneHealthySecond) {
  for (const auto member : {&SafetyInputs::sensors_ok, &SafetyInputs::wheels_ok,
                            &SafetyInputs::timing_ok, &SafetyInputs::brake_ok}) {
    safety = SafetySupervisor(0);
    make_ok();
    run(milliseconds(20), [&](SafetyInputs& in) { in.*member = false; });
    expect_stopped(SensorFault);
    run(milliseconds(1000));
    EXPECT_FALSE(safety.acknowledge(SensorFault));
    run(milliseconds(20));
    expect_stopped(SensorFault);
    EXPECT_TRUE(safety.acknowledge(SensorFault));
  }
}

TEST_F(SafetyTable, TurningWheelsBlockTheAcknowledgeButAreNotAFault) {
  const auto turning = [](SafetyInputs& in) { in.wheels_still = false; };
  make_ok();
  EXPECT_EQ(run(milliseconds(3000), turning).state, Safety::Ok);
  run(milliseconds(20), [](SafetyInputs& in) { in.sensors_ok = false; });
  run(milliseconds(3000), turning);
  EXPECT_FALSE(safety.acknowledge(SensorFault));
  run(milliseconds(1000));
  EXPECT_FALSE(safety.acknowledge(SensorFault));
  run(milliseconds(20));
  EXPECT_TRUE(safety.acknowledge(SensorFault));
}

TEST_F(SafetyTable, AppEstopIsClearedOnlyByRelease) {
  make_ok();
  safety.request_estop();
  run(milliseconds(20));
  expect_stopped(AppEstop);
  EXPECT_EQ(out.state, Safety::EStop);
  EXPECT_FALSE(safety.acknowledge(AppEstop));
  run(milliseconds(20));
  expect_stopped(AppEstop);
  EXPECT_TRUE(safety.release());
  EXPECT_FALSE(safety.release());
  EXPECT_EQ(run(milliseconds(20)).state, Safety::Ok);
}

TEST_F(SafetyTable, DrivePowerOffNeedsTwoCyclesAndHalfASecondToRelease) {
  make_ok();
  const auto cut = [](SafetyInputs& in) { in.drive_power = false; };
  EXPECT_EQ(run(milliseconds(20), cut).reasons, 0u);
  EXPECT_EQ(run(milliseconds(20)).reasons, 0u);
  run(milliseconds(40), cut);
  expect_stopped(DrivePowerOff);
  EXPECT_EQ(out.state, Safety::EStop);
  EXPECT_FALSE(safety.release());
  run(milliseconds(500));
  EXPECT_FALSE(safety.releasable());
  EXPECT_FALSE(safety.release());
  run(milliseconds(20));
  expect_stopped(DrivePowerOff);
  EXPECT_FALSE(safety.acknowledge(DrivePowerOff));
  EXPECT_TRUE(safety.release());
}

TEST_F(SafetyTable, ReleaseNeedsEveryEstopReasonAndKeepsTheOthers) {
  run(milliseconds(1100));
  safety.request_estop();
  run(milliseconds(40), [](SafetyInputs& in) { in.drive_power = false; });
  EXPECT_FALSE(safety.release());
  expect_stopped(Restarted | AppEstop | DrivePowerOff);
  run(milliseconds(520));
  EXPECT_TRUE(safety.release());
  run(milliseconds(20));
  expect_stopped(Restarted);
  EXPECT_EQ(out.state, Safety::SafeStop);
}

TEST_F(SafetyTable, AcknowledgeClearsWhatItCanAndReportsTheRest) {
  make_ok();
  run(milliseconds(20), [](SafetyInputs& in) {
    in.cliff_fl = true;
    in.battery_v = 6.0;
  });
  EXPECT_FALSE(safety.acknowledge(Cliff | LowBattery));
  run(milliseconds(20));
  expect_stopped(LowBattery);
}

TEST_F(SafetyTable, RestoredReasonsStartInEstopAndOthersAreIgnored) {
  safety = SafetySupervisor(AppEstop | Tilt);
  EXPECT_EQ(safety.stopped().reasons, Restarted | AppEstop);
  EXPECT_EQ(safety.stopped().state, Safety::EStop);
  EXPECT_FALSE(safety.releasable());  // まだ1度も調べていない
  safety = SafetySupervisor(0);
  safety.report_self_test_failure();
  EXPECT_EQ(safety.stopped().reasons, Restarted | SensorFault);
}

TEST_F(SafetyTable, ObstaclesBlockOnlyTheirDirection) {
  make_ok();
  using Member = std::optional<double> SafetyInputs::*;
  for (const Member range : {&SafetyInputs::range_front_left_m, &SafetyInputs::range_front_right_m,
                             &SafetyInputs::range_rear_m}) {
    const bool rear = range == &SafetyInputs::range_rear_m;
    for (const std::optional<double>& distance : {std::optional<double>(0.25), {}, {kNan}}) {
      run(milliseconds(20), [&](SafetyInputs& in) { in.*range = distance; });
      EXPECT_EQ(out.state, Safety::Ok);
      EXPECT_EQ(out.allow.forward, rear);
      EXPECT_EQ(out.allow.backward, !rear);
      EXPECT_TRUE(out.allow.rotate);
      EXPECT_EQ(out.allow.limit_mps, 0.3);
    }
    // 離れたと分かるまでは、許可を戻さない（OQ-19）
    run(milliseconds(20), [&](SafetyInputs& in) { in.*range = 0.3199; });
    EXPECT_EQ(out.allow.forward, rear);
    EXPECT_EQ(out.allow.backward, !rear);
    run(milliseconds(20), [&](SafetyInputs& in) { in.*range = 0.32; });
    EXPECT_TRUE(out.allow.forward && out.allow.backward);
  }
}

TEST_F(SafetyTable, ObstacleStopsAndResumesAtDifferentDistances) {
  make_ok();
  const auto front = [&](std::optional<double> left, std::optional<double> right) {
    return run(milliseconds(20),
               [&](SafetyInputs& in) {
                 in.range_front_left_m = left;
                 in.range_front_right_m = right;
               })
        .allow.forward;
  };
  // 上限が 0.02 m/s になるのは 0.264 m
  EXPECT_TRUE(front(0.2641, 2.0));
  EXPECT_FALSE(front(0.2639, 2.0));
  EXPECT_FALSE(front(0.2641, 2.0));
  EXPECT_FALSE(front(0.3199, 0.3199));
  // 片方だけが離れても解かない
  EXPECT_FALSE(front(2.0, 0.3199));
  EXPECT_FALSE(front(0.3199, 2.0));
  EXPECT_TRUE(front(0.32, 0.32));
  // 近い方の側が入れ替わっても止める
  EXPECT_FALSE(front(2.0, 0.2639));
  EXPECT_FALSE(front(2.0, {}));
  EXPECT_FALSE(front(2.0, 0.3199));
  EXPECT_TRUE(front(2.0, 0.32));

  const auto rear = [&](double distance_m) {
    return run(milliseconds(20), [&](SafetyInputs& in) { in.range_rear_m = distance_m; })
        .allow.backward;
  };
  EXPECT_TRUE(rear(0.2501));
  EXPECT_FALSE(rear(0.25));
  EXPECT_FALSE(rear(0.3199));
  EXPECT_TRUE(rear(0.32));
}

TEST_F(SafetyTable, StartsBlockedUntilThePathIsClear) {
  const auto near = [](SafetyInputs& in) {
    in.range_front_left_m = in.range_front_right_m = in.range_rear_m = 0.3199;
  };
  run(milliseconds(1100), near);
  ASSERT_TRUE(safety.acknowledge(Restarted));
  ASSERT_EQ(run(milliseconds(20), near).state, Safety::Ok);
  EXPECT_FALSE(out.allow.forward || out.allow.backward);
  EXPECT_TRUE(out.allow.rotate);
  run(milliseconds(20));
  EXPECT_TRUE(out.allow.forward && out.allow.backward);
}

TEST_F(SafetyTable, ObstacleIsRememberedWhileStopped) {
  make_ok();
  run(milliseconds(20), [](SafetyInputs& in) { in.range_front_left_m = 0.2; });
  safety.request_estop();
  const auto near = [](SafetyInputs& in) { in.range_front_left_m = 0.3; };
  run(milliseconds(20), near);
  ASSERT_TRUE(safety.release());
  EXPECT_EQ(run(milliseconds(20), near).state, Safety::Ok);
  EXPECT_FALSE(out.allow.forward);
}

std::string describe(const SafetyInputs& in) {
  const auto age = [&](const std::optional<Clock::time_point>& at) {
    return at ? std::to_string((in.now - *at).count() / 1000000) + "ms" : std::string("none");
  };
  std::ostringstream text;
  text << "manual=" << in.manual << " moving=" << in.moving_mode
       << " expired=" << age(in.drive_expires_at) << " beat=" << age(in.behavior_beat_at)
       << " fl=" << in.range_front_left_m.value_or(-1)
       << " fr=" << in.range_front_right_m.value_or(-1) << " rear=" << in.range_rear_m.value_or(-1)
       << " cliff=" << in.cliff_fl << in.cliff_fr << in.cliff_rl << in.cliff_rr
       << " tilt=" << in.tilt_deg << " battery=" << in.battery_v << " power=" << in.drive_power
       << " sensors=" << in.sensors_ok << " wheels=" << in.wheels_ok << " timing=" << in.timing_ok
       << " brake=" << in.brake_ok << " still=" << in.wheels_still << " api=" << in.api_connected
       << " self_test=" << in.self_test_passed;
  return text.str();
}

TEST(SafetyProperties, HoldForRandomInputs) {
  std::mt19937 random(20261229);  // NOLINT(cert-msc51-cpp) 再現できるように固定する
  const auto chance = [&](double p) { return std::bernoulli_distribution(p)(random); };
  const auto between = [&](double a, double b) {
    return std::uniform_real_distribution<double>(a, b)(random);
  };
  int ok_cycles = 0;
  int cliff_cycles = 0;
  for (int run = 0; run < 100; ++run) {
    SafetySupervisor safety(chance(0.2) ? AppEstop : 0u);
    Clock::time_point now{std::chrono::seconds(100)};
    // 正常な時間が続かないと確認できる状態にならないため、故障の多さを回ごとに変える
    const double p = run % 2 == 0 ? 0.002 : 0.1;
    std::uint32_t before = safety.stopped().reasons;
    bool cleared = false;
    std::array<bool, 4> cliffs{};
    for (int cycle = 0; cycle < 500; ++cycle) {
      now += milliseconds(20);
      SafetyInputs in = healthy(now);
      in.manual = in.moving_mode = chance(0.5);
      in.drive_expires_at = now + milliseconds(chance(p) ? -1 : 100);
      if (chance(p)) in.behavior_beat_at = now - milliseconds(400);
      if (chance(0.1)) in.range_front_left_m = between(0, 0.5);
      if (chance(0.1)) in.range_front_right_m.reset();
      if (chance(0.1)) in.range_rear_m = between(0, 0.5);
      for (bool& cliff : cliffs) {
        // 確認した後も段差が残る場面を通すため、しばらく続ける
        cliff = cliff ? !chance(0.05) : chance(p);
      }
      in.cliff_fl = cliffs[0];
      in.cliff_fr = cliffs[1];
      in.cliff_rl = cliffs[2];
      in.cliff_rr = cliffs[3];
      if (chance(p)) in.tilt_deg = between(-90, 90);
      if (chance(p / 50)) in.battery_v = between(6, 7);
      in.drive_power = !chance(p);
      in.sensors_ok = !chance(p);
      in.wheels_ok = !chance(p);
      in.timing_ok = !chance(p);
      in.brake_ok = !chance(p);
      in.wheels_still = !chance(p);
      in.api_connected = !chance(p);
      SCOPED_TRACE("run " + std::to_string(run) + " cycle " + std::to_string(cycle) + ": " +
                   describe(in));
      const SafetyOutput out = safety.evaluate(in);

      if (out.reasons != 0) {
        ASSERT_NE(out.state, Safety::Ok);
        ASSERT_FALSE(out.allow.forward || out.allow.backward || out.allow.rotate);
        ASSERT_EQ(out.allow.limit_mps, 0.0);
      } else {
        ASSERT_EQ(out.state, Safety::Ok);
        ++ok_cycles;
      }
      ASSERT_EQ(out.state == Safety::EStop, (out.reasons & kEstopReasons) != 0);
      if (!cleared) {
        ASSERT_EQ(before & ~out.reasons, 0u);
      }
      const bool front = in.cliff_fl || in.cliff_fr;
      const bool rear = in.cliff_rl || in.cliff_rr;
      if (front || rear) {
        cliff_cycles += out.state == Safety::Ok ? 1 : 0;
        ASSERT_FALSE(out.allow.rotate);
        ASSERT_FALSE(front && out.allow.forward);
        ASSERT_FALSE(rear && out.allow.backward);
        ASSERT_LE(out.allow.limit_mps, 0.08);
      }
      before = out.reasons;
      cleared = false;
      if (chance(0.05)) {
        safety.request_estop();
        before |= AppEstop;
      }
      if (chance(0.5)) {
        safety.acknowledge(before);
        ASSERT_EQ(safety.stopped().reasons & kEstopReasons, before & kEstopReasons);
        cleared = true;
      }
      if (chance(0.3)) {
        safety.release();
        ASSERT_EQ(safety.stopped().reasons & ~kEstopReasons & ~before, 0u);
        cleared = true;
      }
    }
  }
  // 走れる状態を十分に通っていなければ、上の確認に意味がない
  EXPECT_GT(ok_cycles, 1000);
  EXPECT_GT(cliff_cycles, 100);
}

}  // namespace
}  // namespace robot_base::core
