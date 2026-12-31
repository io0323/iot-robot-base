#include "robot_base/hal/rpi/sysfs_pwm.hpp"

#include <gtest/gtest.h>

#include <filesystem>
#include <fstream>

#include "../client.hpp"

namespace robot_base {
namespace {

namespace rpi = hal::rpi;

namespace fs = std::filesystem;

// カーネルの代わりの、ふつうのファイル。書いた値だけを確かめる
class SysfsPwmTest : public ::testing::Test {
 protected:
  void SetUp() override {
    for (const auto& [chip, device] :
         {std::pair{"pwmchip0", "fe20c800.pwm"}, std::pair{"pwmchip1", "fe20c000.pwm"}}) {
      fs::create_directories(root / "devices" / device);
      fs::create_directories(root / "class" / chip);
      fs::create_symlink(root / "devices" / device, root / "class" / chip / "device");
      for (const char* channel : {"pwm0", "pwm1"}) {
        const fs::path folder = root / "class" / chip / channel;
        fs::create_directories(folder);
        write(folder / "period", "50000\n");
        write(folder / "duty_cycle", "31000\n");
        write(folder / "enable", "1\n");
      }
    }
  }
  static void write(const fs::path& path, const std::string& text) { std::ofstream(path) << text; }
  [[nodiscard]] long value(const std::string& name) const {
    long number = -1;
    std::ifstream(root / "class" / name) >> number;
    return number;
  }
  [[nodiscard]] std::unique_ptr<hal::rpi::Pwm> open() const {
    return hal::rpi::open_sysfs_pwm(root / "class", "fe20c000.pwm");
  }

  test::TempDir dir;
  fs::path root{fs::canonical(dir.path)};
};

TEST_F(SysfsPwmTest, OpeningClearsTheOutputLeftByACrash) {
  const auto pwm = open();
  ASSERT_TRUE(pwm);
  for (const std::string channel : {"pwm0", "pwm1"}) {
    EXPECT_EQ(value("pwmchip1/" + channel + "/duty_cycle"), 0);
    EXPECT_EQ(value("pwmchip1/" + channel + "/period"), 50000);
    EXPECT_EQ(value("pwmchip1/" + channel + "/enable"), 1);
    // 音の出力などに使う、別の PWM には触れない
    EXPECT_EQ(value("pwmchip0/" + channel + "/duty_cycle"), 31000);
  }
}

TEST_F(SysfsPwmTest, WritesTheRatioAndRefusesOthers) {
  const auto pwm = open();
  ASSERT_TRUE(pwm);
  EXPECT_TRUE(pwm->set_duty(1, 0.5));
  EXPECT_EQ(value("pwmchip1/pwm1/duty_cycle"), 25000);
  EXPECT_TRUE(pwm->set_duty(1, 1.0));
  EXPECT_EQ(value("pwmchip1/pwm1/duty_cycle"), 50000);
  EXPECT_FALSE(pwm->set_duty(1, 1.1));
  EXPECT_FALSE(pwm->set_duty(1, -0.1));
  EXPECT_FALSE(pwm->set_duty(2, 0.1));
}

TEST_F(SysfsPwmTest, OneBrokenChannelStillClearsTheOther) {
  fs::remove(root / "class/pwmchip1/pwm0/period");
  EXPECT_FALSE(open());
  EXPECT_EQ(value("pwmchip1/pwm1/duty_cycle"), 0);
}

TEST_F(SysfsPwmTest, AMissingDeviceIsAnError) {
  EXPECT_FALSE(hal::rpi::open_sysfs_pwm(root / "class", "fe20cc00.pwm"));
  EXPECT_FALSE(hal::rpi::open_sysfs_pwm(root / "nothing", "fe20c000.pwm"));
}

}  // namespace
}  // namespace robot_base
