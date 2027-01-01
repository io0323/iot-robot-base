#pragma once

#include <atomic>
#include <functional>
#include <iosfwd>
#include <optional>
#include <string>
#include <vector>

#include "robot_base/hal/rpi/os.hpp"
#include "robot_base/hal/rpi/rpi_config.hpp"

// 部品を1つずつ確かめる道具。モーターと心拍には、motiond と同じ下位層だけで触れる
namespace robot_base::hwcheck {

enum class Target { Read, WheelLeft, WheelRight, HeadPan, HeadTilt, Heartbeat };

// 動かす確認の上限。超えた指定は、丸めずに断る
constexpr double kMaxOutput = 0.3, kDefaultOutput = 0.2;
constexpr double kMaxWheelSeconds = 2.0, kMaxHeartbeatSeconds = 30.0;

struct Options {
  Target target{Target::Read};
  bool move{false};
  double output{kDefaultOutput};
  double seconds{0.0};
  bool end_high{false};  // 心拍を、High と Low のどちらで止めるか
};

// 誤りがあれば空を返し、error に理由を書く
std::optional<Options> parse(const std::vector<std::string>& arguments, std::string& error);

struct Environment {
  // 端末で聞く。端末でないか、途中で閉じられたら空
  std::function<std::optional<std::string>(const std::string&)> ask;
  // 20 ms 待つ
  std::function<void()> step;
  std::ostream& out;
  std::string date;
  const std::atomic<bool>& stopping;
};

// 終了の値。合格は 0、不合格は 1、始めなかったら 2
constexpr int kPassed = 0, kFailed = 1, kRefused = 2;

// 人の確認があれば true。動かすものは、ここを通ってから部品を開く
bool confirmed(const Options& options, const Environment& environment);

int run(const Options& options, hal::rpi::Os& os, const hal::rpi::RpiConfig& config,
        const Environment& environment);

}  // namespace robot_base::hwcheck
