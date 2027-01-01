#include "robot_base/ipc/slow_bus_worker.hpp"

#include <gtest/gtest.h>

#include <vector>

namespace robot_base::ipc {
namespace {

class FakeBus : public hal::SlowBus {
 public:
  hal::SlowReadings read_slow() override { return readings; }
  bool write_servo(double pan_deg, double tilt_deg) override {
    signal = std::array{pan_deg, tilt_deg};
    written.push_back(*signal);
    return true;
  }
  bool release_servo() override {
    signal.reset();
    return true;
  }

  hal::SlowReadings readings;
  std::optional<std::array<double, 2>> signal{std::array{30.0, 0.0}};
  std::vector<std::array<double, 2>> written;
};

class SlowBusWorkerTest : public ::testing::Test {
 protected:
  void run(int cycles, core::Safety state, std::uint32_t reasons) {
    core::LoopOutput loop;
    loop.safety = {state, reasons, {}};
    shared.loop.set(loop);
    for (int i = 0; i < cycles; ++i) {
      worker.step(0.02);
    }
  }
  void command(double pan_deg) { shared.head_target.set(core::HeadTarget{pan_deg, 0, 120}); }

  FakeBus bus;
  SharedState shared;
  SlowBusWorker worker{bus, shared};
};

TEST_F(SlowBusWorkerTest, StartingAndConfirmingDoNotMoveTheHead) {
  // 異常終了の前の信号が残っていても、起動したら止める
  run(100, core::Safety::SafeStop, core::Restarted);
  EXPECT_FALSE(bus.signal);
  command(40);
  run(100, core::Safety::EStop, core::AppEstop);
  // 停止中に届いた指令は、確認した後にも使わない
  run(100, core::Safety::Ok, 0);
  EXPECT_TRUE(bus.written.empty());
  EXPECT_FALSE(shared.head.get().pan_deg);
}

TEST_F(SlowBusWorkerTest, TheFirstCommandCentersThenMovesSlowly) {
  run(1, core::Safety::Ok, 0);
  command(40);
  run(25, core::Safety::Ok, 0);
  ASSERT_EQ(bus.written.size(), 1u);
  EXPECT_EQ(bus.written[0], (std::array{0.0, 0.0}));
  EXPECT_FALSE(shared.head.get().pan_deg);
  run(100, core::Safety::Ok, 0);
  EXPECT_EQ(shared.head.get().pan_deg, 40.0);
  double before = 0.0;
  for (const auto& angles : bus.written) {
    EXPECT_LE(angles[0] - before, 120 * 0.02 + 1e-9);
    before = angles[0];
  }
}

TEST_F(SlowBusWorkerTest, RestoringThePowerDoesNotMoveTheHead) {
  run(1, core::Safety::Ok, 0);
  command(40);
  run(100, core::Safety::Ok, 0);
  // 安全停止では、その角度で止まったままにする
  run(10, core::Safety::SafeStop, core::Tilt);
  EXPECT_TRUE(bus.signal);
  EXPECT_EQ(shared.head.get().pan_deg, 40.0);

  run(1, core::Safety::EStop, core::DrivePowerOff);
  EXPECT_FALSE(bus.signal);
  EXPECT_FALSE(shared.head.get().pan_deg);
  command(40);
  run(100, core::Safety::EStop, core::DrivePowerOff);
  run(100, core::Safety::Ok, 0);
  EXPECT_FALSE(bus.signal);
  EXPECT_FALSE(shared.head.get().pan_deg);
}

TEST_F(SlowBusWorkerTest, ABrokenServoDriverForgetsTheAngle) {
  run(1, core::Safety::Ok, 0);
  command(40);
  run(100, core::Safety::Ok, 0);
  ASSERT_EQ(shared.head.get().pan_deg, 40.0);
  // 部品が初期値に戻ると、書いていないのに信号が止まる。直っても、前の指令で動き出さない
  bus.readings.failed_parts = hal::kServoDriverFailed;
  run(2, core::Safety::Ok, 0);
  EXPECT_FALSE(shared.head.get().pan_deg);
  bus.readings.failed_parts = 0;
  bus.written.clear();
  run(100, core::Safety::Ok, 0);
  EXPECT_TRUE(bus.written.empty());
}

}  // namespace
}  // namespace robot_base::ipc
