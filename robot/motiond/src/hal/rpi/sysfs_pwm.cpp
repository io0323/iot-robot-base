#include "robot_base/hal/rpi/sysfs_pwm.hpp"

#include <fcntl.h>
#include <unistd.h>

#include <charconv>
#include <chrono>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <optional>
#include <thread>

namespace robot_base::hal::rpi {
namespace {

namespace fs = std::filesystem;

constexpr long kPeriodNs = 50'000;  // 20 kHz
constexpr std::size_t kChannels = 2;
// 番号を作った後、udev が権限を変え終えるまで待つ
constexpr std::chrono::milliseconds kExportWait{2000}, kExportPoll{20};

bool write_file(const fs::path& path, long value) {
  std::ofstream file(path);
  file << value << std::flush;
  return file.good();
}

std::optional<long> read_file(const fs::path& path) {
  std::ifstream file(path);
  long value = 0;
  return file >> value ? std::optional(value) : std::nullopt;
}

fs::path find_chip(const std::string& root, const std::string& device) {
  std::error_code error;
  for (const auto& entry : fs::directory_iterator(root, error)) {
    // 番号は起動のたびに変わりうる。別の PWM を動かさないように、部品の名前で選ぶ
    const fs::path target = fs::canonical(entry.path() / "device", error);
    if (!error && target.filename() == device) {
      return entry.path();
    }
  }
  return {};
}

class SysfsPwm : public Pwm {
 public:
  ~SysfsPwm() override {
    for (const int fd : duty_) {
      if (fd >= 0) {
        ::close(fd);
      }
    }
  }

  bool open(const fs::path& chip) {
    bool ok = true;
    for (std::size_t channel = 0; channel < kChannels; ++channel) {
      // 片方が失敗しても、もう片方に残った出力は必ず 0 にする
      ok = open_channel(chip, channel) && ok;
    }
    return ok;
  }

  bool set_duty(std::size_t channel, double ratio) override {
    if (channel >= kChannels || duty_[channel] < 0 || !(ratio >= 0.0 && ratio <= 1.0)) {
      return false;
    }
    std::array<char, 16> text{};
    const auto end =
        std::to_chars(text.data(), text.data() + text.size(), std::lround(ratio * kPeriodNs)).ptr;
    *end = '\n';
    const auto size = static_cast<std::size_t>(end - text.data()) + 1;
    return ::pwrite(duty_[channel], text.data(), size, 0) == static_cast<ssize_t>(size);
  }

 private:
  bool open_channel(const fs::path& chip, std::size_t channel) {
    const fs::path folder = chip / ("pwm" + std::to_string(channel));
    std::error_code error;
    if (!fs::exists(folder, error) && !write_file(chip / "export", static_cast<long>(channel))) {
      return false;
    }
    const auto deadline = std::chrono::steady_clock::now() + kExportWait;
    while ((duty_[channel] = ::open((folder / "duty_cycle").c_str(), O_WRONLY | O_CLOEXEC)) < 0) {
      if (std::chrono::steady_clock::now() >= deadline) {
        return false;
      }
      std::this_thread::sleep_for(kExportPoll);
    }
    // 作ったばかりで周期が 0 の間は、出力の時間を書けない。前から動いていれば、先に 0 にする
    const auto period = read_file(folder / "period");
    if (!period || (*period > 0 && !set_duty(channel, 0.0))) {
      return false;
    }
    return write_file(folder / "period", kPeriodNs) && set_duty(channel, 0.0) &&
           write_file(folder / "enable", 1);
  }

  std::array<int, kChannels> duty_{-1, -1};
};

}  // namespace

std::unique_ptr<Pwm> open_sysfs_pwm(const std::string& root, const std::string& device) {
  const fs::path chip = find_chip(root, device);
  auto pwm = std::make_unique<SysfsPwm>();
  if (chip.empty() || !pwm->open(chip)) {
    return nullptr;
  }
  return pwm;
}

}  // namespace robot_base::hal::rpi
