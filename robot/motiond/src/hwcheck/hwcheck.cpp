#include "robot_base/hwcheck/hwcheck.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <ostream>

#include "robot_base/core/constants.hpp"
#include "robot_base/hal/rpi/rpi_hal.hpp"

namespace robot_base::hwcheck {
namespace {

using hal::rpi::RpiHal;

constexpr const char* kConfirmation = "move";
constexpr int kReadSteps = 250, kBrakeSteps = 25;
// 動かした車輪が回ったとみなす、エッジの数（車輪の 1/24 回転）
constexpr std::int64_t kMinEdges = 50;
constexpr double kHeadStepDeg = 1.0, kHeadReachDeg = 10.0;
constexpr int kSettleSteps = 50, kPartSteps = 150;
// 数えるスレッドの遅れと、故障を分ける
constexpr int kEncoderGraceSteps = 5;

// 何周で、その時間になるか
int steps_of(double seconds) {
  return static_cast<int>(std::ceil(seconds * 1000 / core::constants::control_loop::kPeriodMs));
}

const char* name(Target target) {
  constexpr std::array<const char*, 6> kNames{"読むだけ",   "左の車輪",   "右の車輪",
                                              "首（左右）", "首（上下）", "心拍"};
  return kNames.at(static_cast<std::size_t>(target));
}

std::string text(const char* format, double value) {
  std::array<char, 64> buffer{};
  // 書式は、このファイルの中の決まった文字列だけ
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wformat-nonliteral"
  static_cast<void>(std::snprintf(buffer.data(), buffer.size(), format, value));
#pragma GCC diagnostic pop
  return buffer.data();
}

class Report {
 public:
  explicit Report(const Environment& environment) : out_(environment.out), date_(environment.date) {
    out_ << "\n| 部品 | 値 | 結果 | 日時（UTC） |\n| --- | --- | --- | --- |\n";
  }
  void row(const std::string& part, const std::string& value, bool passed) {
    failed_ = failed_ || !passed;
    line(part, value, passed ? "合格" : "不合格");
  }
  // 正しいかは、人が見て決める
  void look(const std::string& part, const std::string& value) {
    line(part, value, "見て確かめる");
  }
  [[nodiscard]] int result() const { return failed_ ? kFailed : kPassed; }

 private:
  void line(const std::string& part, const std::string& value, const char* verdict) {
    out_ << "| " << part << " | " << value << " | " << verdict << " | " << date_ << " |\n";
  }
  std::ostream& out_;
  std::string date_;
  bool failed_{false};
};

std::optional<double> number(const std::string& text) {
  // macOS の古い標準ライブラリにも合わせ、小数は strtod で読む
  char* end = nullptr;
  const double value = std::strtod(text.c_str(), &end);
  return !text.empty() && end == text.c_str() + text.size() && std::isfinite(value)
             ? std::optional(value)
             : std::nullopt;
}

int read_only(RpiHal& hal, const Environment& environment) {
  const hal::FastInputs before = hal.read();
  hal::SlowReadings slow;
  for (int i = 0; i < kReadSteps && !environment.stopping; ++i) {
    slow = hal.read_slow();
    environment.step();
  }
  const hal::FastInputs after = hal.read();

  Report report(environment);
  constexpr std::array<const char*, hal::kSlowPartNames.size()> kParts{
      "PCA9685（0x40）",     "距離 前左（0x30）", "距離 前右（0x31）", "距離 後（0x32）",
      "ICM-42688-P（0x68）", "INA219（0x41）",    "SHT31（0x44）"};
  for (std::size_t i = 0; i < kParts.size(); ++i) {
    const bool ok = (slow.failed_parts & (1u << i)) == 0;
    report.row(kParts.at(i), ok ? "応答あり" : "応答なし", ok);
  }
  const auto range = [&report](const char* part, const hal::Range& value) {
    switch (value.kind) {
      case hal::Range::Kind::Measured:
        report.look(part, text("%.1f cm", value.distance_m * 100));
        return;
      case hal::Range::Kind::OutOfRange:
        report.look(part, "範囲外（物がない）");
        return;
      case hal::Range::Kind::Fault:
        report.row(part, "故障", false);
        return;
    }
  };
  range("距離の値 前左", slow.front_left);
  range("距離の値 前右", slow.front_right);
  range("距離の値 後", slow.rear);
  const auto& accel = slow.imu.accel_mps2;
  // 水平に置けば、上の軸に 9.8 がかかる。向きの設定が違うと、ほかの軸に出る
  report.row("IMU 加速度（前、左、上）",
             slow.imu_at ? text("%.1f", accel[0]) + "、" + text("%.1f", accel[1]) + "、" +
                               text("%.1f m/s²", accel[2])
                         : "なし",
             slow.imu_at && std::abs(accel[0]) < 2 && std::abs(accel[1]) < 2 &&
                 std::abs(accel[2] - 9.8) < 1);
  report.row("モーターの電源の電圧", slow.battery_v ? text("%.2f V", *slow.battery_v) : "なし",
             slow.battery_v && *slow.battery_v >= core::constants::battery::kShutdownV &&
                 *slow.battery_v <= 8.5);
  report.look("モーターの電流", slow.motor_a ? text("%.3f A", *slow.motor_a) : "なし");
  report.row("温度", slow.temp_c ? text("%.1f 度", *slow.temp_c) : "なし",
             slow.temp_c && *slow.temp_c > -10 && *slow.temp_c < 60);
  report.row("湿度", slow.humid_pct ? text("%.0f %%", *slow.humid_pct) : "なし",
             slow.humid_pct && *slow.humid_pct >= 0 && *slow.humid_pct <= 100);
  if (!after.sampled_at) {
    report.row("段差と非常停止の線", "読めない", false);
  } else {
    const auto cliff = [&report](const char* part, bool missing) {
      report.look(part, missing ? "床なし（または断線）" : "床あり");
    };
    cliff("段差 前左", after.cliff_fl);
    cliff("段差 前右", after.cliff_fr);
    cliff("段差 後左", after.cliff_rl);
    cliff("段差 後右", after.cliff_rr);
    report.look("非常停止", after.drive_power ? "押していない" : "押している（または断線）");
  }
  const auto encoder = [&](const char* part, std::int64_t edges) {
    if (after.encoder_ok) {
      report.look(part, std::to_string(edges) + "（前へ手で回すと増える）");
    } else {
      report.row(part, "数えられない", false);
    }
  };
  encoder("エンコーダー 左", after.encoder_left - before.encoder_left);
  encoder("エンコーダー 右", after.encoder_right - before.encoder_right);
  return report.result();
}

int wheel(const Options& options, RpiHal& hal, const Environment& environment) {
  const bool left = options.target == Target::WheelLeft;
  const hal::FastInputs before = hal.read();
  if (!before.sampled_at || !before.drive_power) {
    environment.out << "始めない：非常停止が押されているか、検知の線が読めません。\n";
    return kRefused;
  }
  hal::MotorOutput output{left ? options.output : 0.0, left ? 0.0 : options.output, false};
  const char* aborted = nullptr;
  int bad_encoder = 0;
  const int driving = steps_of(options.seconds);
  for (int i = 0; i < driving + kBrakeSteps; ++i) {
    output.brake = i >= driving;
    // 心拍は、出力を書けた周だけ反転する。止まれば、監視回路がドライバーを切る
    if (environment.stopping) {
      aborted = "中断した";
    } else if (!hal.write_motors(output) || !hal.toggle_heartbeat()) {
      aborted = "出力を書けない";
    }
    const hal::FastInputs now = hal.read();
    bad_encoder = now.encoder_ok ? 0 : bad_encoder + 1;
    if (aborted == nullptr && !now.drive_power) {
      aborted = "非常停止が押された";
    } else if (aborted == nullptr && bad_encoder > kEncoderGraceSteps) {
      aborted = "エンコーダーを数えられない";
    }
    if (aborted != nullptr) {
      break;
    }
    environment.step();
  }
  static_cast<void>(hal.write_motors({}));
  const hal::FastInputs after = hal.read();
  const std::int64_t left_edges = after.encoder_left - before.encoder_left;
  const std::int64_t right_edges = after.encoder_right - before.encoder_right;
  const std::int64_t moved = left ? left_edges : right_edges;
  const std::int64_t other = left ? right_edges : left_edges;
  const bool same_way = options.output > 0 ? moved >= kMinEdges : moved <= -kMinEdges;

  Report report(environment);
  const std::string label =
      std::string(name(options.target)) + text("（出力 %+.2f）", options.output);
  if (aborted != nullptr) {
    report.row(label, aborted, false);
    return report.result();
  }
  report.row(label + " 数の増減", std::to_string(moved), same_way);
  report.row("もう片方の車輪", std::to_string(other), std::abs(other) < kMinEdges);
  report.look(label + " 回った向き",
              options.output > 0 ? "前へ回るのが正しい" : "後ろへ回るのが正しい");
  return report.result();
}

int head(const Options& options, RpiHal& hal, const Environment& environment) {
  const auto pause = [&](int steps) {
    for (int i = 0; i < steps && !environment.stopping; ++i) {
      static_cast<void>(hal.read_slow());
      environment.step();
    }
  };
  // サーボ用ドライバーの初期化を待つ。終わるまでは、信号を出せない
  pause(kPartSteps);
  double angle_deg = 0.0;
  const auto write = [&] {
    const bool pan = options.target == Target::HeadPan;
    return hal.write_servo(pan ? angle_deg : 0.0, pan ? 0.0 : angle_deg);
  };
  bool ok = !environment.stopping && write();
  pause(kSettleSteps);
  for (const double goal : {kHeadReachDeg, -kHeadReachDeg, 0.0}) {
    while (ok && !environment.stopping && angle_deg != goal) {
      angle_deg += angle_deg < goal ? kHeadStepDeg : -kHeadStepDeg;
      ok = write();
      environment.step();
    }
    pause(kSettleSteps / 2);
  }
  const bool released = hal.release_servo();
  Report report(environment);
  if (environment.stopping) {
    report.row(name(options.target), "中断した", false);
  } else if (!ok || !released) {
    report.row(name(options.target), "信号を書けない", false);
  } else {
    report.look(name(options.target), options.target == Target::HeadPan
                                          ? "中央、左へ10度、右へ10度、中央の順が正しい"
                                          : "中央、上へ10度、下へ10度、中央の順が正しい");
  }
  return report.result();
}

int heartbeat(const Options& options, RpiHal& hal, const Environment& environment) {
  bool ok = true;
  bool high = false;
  const int shortest = steps_of(options.seconds);
  for (int i = 0; ok && !environment.stopping; ++i) {
    if (i >= shortest && high == options.end_high) {
      break;
    }
    // PWM は 0 のまま。モーターは駆動しない
    ok = hal.write_motors({}) && hal.toggle_heartbeat();
    high = !high;
    environment.step();
  }
  // 測り終えるまで、線を最後の高さに保つ
  for (int i = 0; ok && i < kSettleSteps && !environment.stopping; ++i) {
    environment.step();
  }
  Report report(environment);
  if (!ok || environment.stopping) {
    report.row("心拍", ok ? "中断した" : "線を書けない", false);
  } else {
    report.look("心拍", std::string(high ? "High" : "Low") +
                            " で止めた。最後の立ち上がりから STBY が Low になるまでを測る");
  }
  return report.result();
}

}  // namespace

std::optional<Options> parse(const std::vector<std::string>& arguments, std::string& error) {
  Options options;
  std::vector<std::string> words;
  std::optional<double> output, seconds;
  for (std::size_t i = 0; i < arguments.size(); ++i) {
    const std::string& argument = arguments[i];
    if (argument == "--move") {
      options.move = true;
    } else if (argument == "--end-high") {
      options.end_high = true;
    } else if (argument == "--output" || argument == "--seconds") {
      const auto value = i + 1 < arguments.size() ? number(arguments[++i]) : std::nullopt;
      if (!value) {
        error = argument + " に数値が要る";
        return std::nullopt;
      }
      (argument == "--output" ? output : seconds) = value;
    } else if (!argument.empty() && argument[0] == '-') {
      error = "知らない指定：" + argument;
      return std::nullopt;
    } else {
      words.push_back(argument);
    }
  }
  struct Command {
    std::vector<std::string> words;
    Target target;
  };
  const std::array<Command, 6> commands{{{{}, Target::Read},
                                         {{"wheel", "left"}, Target::WheelLeft},
                                         {{"wheel", "right"}, Target::WheelRight},
                                         {{"head", "pan"}, Target::HeadPan},
                                         {{"head", "tilt"}, Target::HeadTilt},
                                         {{"heartbeat"}, Target::Heartbeat}}};
  const auto found = std::find_if(commands.begin(), commands.end(),
                                  [&](const Command& command) { return command.words == words; });
  if (found == commands.end()) {
    error =
        "確かめるものは、なし、wheel left、wheel right、head pan、head tilt、heartbeat のどれか";
    return std::nullopt;
  }
  options.target = found->target;
  const bool wheels = options.target == Target::WheelLeft || options.target == Target::WheelRight;
  const bool beats = options.target == Target::Heartbeat;
  if ((output && !wheels) || (seconds && !wheels && !beats) || (options.end_high && !beats)) {
    error = "この確認では使えない指定がある";
    return std::nullopt;
  }
  options.output = output.value_or(kDefaultOutput);
  options.seconds = seconds.value_or(beats ? 5.0 : 1.0);
  const double longest = beats ? kMaxHeartbeatSeconds : kMaxWheelSeconds;
  if (options.output == 0.0 || std::abs(options.output) > kMaxOutput || options.seconds <= 0.0 ||
      options.seconds > longest) {
    error = "出力は -0.3〜0.3（0 以外）、時間は 0 より長く、車輪は 2 秒、心拍は 30 秒まで";
    return std::nullopt;
  }
  return options;
}

bool confirmed(const Options& options, const Environment& environment) {
  if (options.target == Target::Read) {
    return true;
  }
  environment.out << name(options.target) << "を動かす確認です。\n";
  if (!options.move) {
    environment.out << "何も動かしていません。動かすには --move を付けます。\n";
    return false;
  }
  const auto answer = environment.ask(
      "車輪を浮かせ、手を離し、非常停止ボタンをすぐ押せるようにしてください。\n始めるなら move と"
      "入力してください：");
  if (answer != kConfirmation || environment.stopping) {
    environment.out << "何も動かしていません。\n";
    return false;
  }
  return true;
}

int run(const Options& options, hal::rpi::Os& os, const hal::rpi::RpiConfig& config,
        const Environment& environment) {
  // 抜けるときは、例外でも、先に PWM を 0 にしてから線を放す
  RpiHal hal(os, config);
  if (hal.open_failure() != nullptr) {
    environment.out << "開けない：" << hal.open_failure() << "\n";
    return kFailed;
  }
  switch (options.target) {
    case Target::Read:
      return read_only(hal, environment);
    case Target::WheelLeft:
    case Target::WheelRight:
      return wheel(options, hal, environment);
    case Target::HeadPan:
    case Target::HeadTilt:
      return head(options, hal, environment);
    case Target::Heartbeat:
      return heartbeat(options, hal, environment);
  }
  return kRefused;
}

}  // namespace robot_base::hwcheck
