#pragma once

#include <array>
#include <cstdint>

// GPIO の番号と I2C のアドレスの正。hardware/wiring.md と違うと、tools/check_wiring.py
// が不合格にする
namespace robot_base::hal::rpi::pins {

constexpr unsigned kPwmLeft = 12, kPwmRight = 13;
constexpr unsigned kAin1 = 5, kAin2 = 6;
constexpr unsigned kBin1 = 16, kBin2 = 26;
constexpr unsigned kEncoderLeftA = 17, kEncoderLeftB = 27;
constexpr unsigned kEncoderRightA = 22, kEncoderRightB = 23;
constexpr unsigned kCliffFrontLeft = 24, kCliffFrontRight = 25;
constexpr unsigned kCliffRearLeft = 9, kCliffRearRight = 8;
constexpr unsigned kDrivePower = 7;
constexpr unsigned kHeartbeat = 4;

constexpr std::uint8_t kPca9685 = 0x40;
constexpr std::uint8_t kIna219 = 0x41;
constexpr std::uint8_t kSht31 = 0x44;
constexpr std::uint8_t kIcm42688 = 0x68;
constexpr std::uint8_t kRangeDefault = 0x29;
constexpr std::uint8_t kRangeFrontLeft = 0x30, kRangeFrontRight = 0x31, kRangeRear = 0x32;

// PCA9685 のチャンネル
constexpr unsigned kPanChannel = 0, kTiltChannel = 1;
constexpr unsigned kXshutFrontLeft = 4, kXshutFrontRight = 5, kXshutRear = 6;

}  // namespace robot_base::hal::rpi::pins
