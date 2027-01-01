#include "robot_base/hal/rpi/linux_os.hpp"

#include <fcntl.h>
#include <gpiod.h>
#include <linux/i2c-dev.h>
#include <linux/i2c.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <algorithm>
#include <filesystem>
#include <optional>
#include <utility>
#include <vector>

#include "robot_base/hal/rpi/sysfs_pwm.hpp"

namespace robot_base::hal::rpi {
namespace {

constexpr const char* kConsumer = "robot-base-motiond";
constexpr std::size_t kMaxLines = 8;
// カーネルが線の要求1つにためられる上限
constexpr std::size_t kEdgeBuffer = 1024;

template <typename T, void (*Free)(T*)>
struct Deleter {
  void operator()(T* value) const { Free(value); }
};
using Chip = std::unique_ptr<gpiod_chip, Deleter<gpiod_chip, gpiod_chip_close>>;
using ChipInfo = std::unique_ptr<gpiod_chip_info, Deleter<gpiod_chip_info, gpiod_chip_info_free>>;
using Settings =
    std::unique_ptr<gpiod_line_settings, Deleter<gpiod_line_settings, gpiod_line_settings_free>>;
using LineConfig =
    std::unique_ptr<gpiod_line_config, Deleter<gpiod_line_config, gpiod_line_config_free>>;
using RequestConfig =
    std::unique_ptr<gpiod_request_config, Deleter<gpiod_request_config, gpiod_request_config_free>>;
using Request =
    std::unique_ptr<gpiod_line_request, Deleter<gpiod_line_request, gpiod_line_request_release>>;
using EdgeBuffer = std::unique_ptr<gpiod_edge_event_buffer,
                                   Deleter<gpiod_edge_event_buffer, gpiod_edge_event_buffer_free>>;

Chip open_chip(const std::string& label) {
  std::error_code error;
  for (const auto& entry : std::filesystem::directory_iterator("/dev", error)) {
    const std::string path = entry.path().string();
    if (!gpiod_is_gpiochip_device(path.c_str())) {
      continue;
    }
    Chip chip(gpiod_chip_open(path.c_str()));
    const ChipInfo info(chip ? gpiod_chip_get_info(chip.get()) : nullptr);
    if (info && label == gpiod_chip_info_get_label(info.get())) {
      return chip;
    }
  }
  return nullptr;
}

class GpiodOutputs : public Outputs {
 public:
  GpiodOutputs(Request request, std::size_t count) : request_(std::move(request)), count_(count) {}
  bool set(const bool* high, std::size_t count) override {
    if (count != count_) {
      return false;
    }
    std::array<gpiod_line_value, kMaxLines> values{};
    std::transform(high, high + count, values.begin(), [](bool level) {
      return level ? GPIOD_LINE_VALUE_ACTIVE : GPIOD_LINE_VALUE_INACTIVE;
    });
    return gpiod_line_request_set_values(request_.get(), values.data()) == 0;
  }

 private:
  Request request_;
  std::size_t count_;
};

class GpiodInputs : public Inputs {
 public:
  GpiodInputs(Request request, std::size_t count, EdgeBuffer buffer)
      : request_(std::move(request)), count_(count), buffer_(std::move(buffer)) {}
  bool read(bool* high, std::size_t count) override {
    std::array<gpiod_line_value, kMaxLines> values{};
    if (count != count_ || gpiod_line_request_get_values(request_.get(), values.data()) != 0) {
      return false;
    }
    std::transform(values.begin(), values.begin() + static_cast<std::ptrdiff_t>(count), high,
                   [](gpiod_line_value value) { return value == GPIOD_LINE_VALUE_ACTIVE; });
    return true;
  }
  int wait_edges(EdgeEvent* events, std::size_t capacity,
                 std::chrono::milliseconds timeout) override {
    if (!buffer_) {
      return -1;
    }
    const int ready = gpiod_line_request_wait_edge_events(
        request_.get(), std::chrono::nanoseconds(timeout).count());
    if (ready <= 0) {
      return ready;
    }
    const int size = gpiod_line_request_read_edge_events(request_.get(), buffer_.get(), capacity);
    for (int i = 0; i < size; ++i) {
      gpiod_edge_event* event =
          gpiod_edge_event_buffer_get_event(buffer_.get(), static_cast<unsigned long>(i));
      events[i] = {gpiod_edge_event_get_line_offset(event),
                   gpiod_edge_event_get_event_type(event) == GPIOD_EDGE_EVENT_RISING_EDGE,
                   static_cast<std::uint32_t>(gpiod_edge_event_get_global_seqno(event))};
    }
    return size;
  }

 private:
  Request request_;
  std::size_t count_;
  EdgeBuffer buffer_;
};

class DevI2c : public I2c {
 public:
  explicit DevI2c(int fd) : fd_(fd) {}
  ~DevI2c() override { ::close(fd_); }
  bool transfer(std::uint8_t address, const std::uint8_t* out, std::size_t out_size,
                std::uint8_t* in, std::size_t in_size) override {
    std::array<i2c_msg, 2> messages{};
    std::uint32_t count = 0;
    if (out_size > 0) {
      // カーネルの型は書き込みでも const を付けないが、中身は変えない
      messages[count++] = {address, 0, static_cast<std::uint16_t>(out_size),
                           const_cast<std::uint8_t*>(out)};  // NOLINT(*-const-cast)
    }
    if (in_size > 0) {
      messages[count++] = {address, I2C_M_RD, static_cast<std::uint16_t>(in_size), in};
    }
    i2c_rdwr_ioctl_data data{messages.data(), count};
    return ::ioctl(fd_, I2C_RDWR, &data) == static_cast<int>(count);
  }

 private:
  int fd_;
};

class LinuxOs : public Os {
 public:
  explicit LinuxOs(LinuxPaths paths)
      : paths_(std::move(paths)), chip_(open_chip(paths_.gpio_label)) {}

  std::unique_ptr<Pwm> open_pwm() override {
    return open_sysfs_pwm(paths_.pwm_root, paths_.pwm_device);
  }

  std::unique_ptr<Outputs> open_outputs(const unsigned* pins, std::size_t count) override {
    const Settings settings(gpiod_line_settings_new());
    const LineConfig lines(gpiod_line_config_new());
    if (!settings || !lines ||
        gpiod_line_settings_set_direction(settings.get(), GPIOD_LINE_DIRECTION_OUTPUT) != 0 ||
        gpiod_line_settings_set_output_value(settings.get(), GPIOD_LINE_VALUE_INACTIVE) != 0 ||
        gpiod_line_config_add_line_settings(lines.get(), pins, count, settings.get()) != 0) {
      return nullptr;
    }
    Request request = open(lines, count, 0);
    return request ? std::make_unique<GpiodOutputs>(std::move(request), count) : nullptr;
  }

  std::unique_ptr<Inputs> open_inputs(const unsigned* pins, const Pull* pulls, std::size_t count,
                                      bool edges) override {
    const Settings settings(gpiod_line_settings_new());
    const LineConfig lines(gpiod_line_config_new());
    if (!settings || !lines ||
        gpiod_line_settings_set_direction(settings.get(), GPIOD_LINE_DIRECTION_INPUT) != 0 ||
        (edges &&
         gpiod_line_settings_set_edge_detection(settings.get(), GPIOD_LINE_EDGE_BOTH) != 0)) {
      return nullptr;
    }
    for (std::size_t i = 0; i < count; ++i) {
      const gpiod_line_bias bias = pulls[i] == Pull::Up     ? GPIOD_LINE_BIAS_PULL_UP
                                   : pulls[i] == Pull::Down ? GPIOD_LINE_BIAS_PULL_DOWN
                                                            : GPIOD_LINE_BIAS_DISABLED;
      if (gpiod_line_settings_set_bias(settings.get(), bias) != 0 ||
          gpiod_line_config_add_line_settings(lines.get(), &pins[i], 1, settings.get()) != 0) {
        return nullptr;
      }
    }
    EdgeBuffer buffer(edges ? gpiod_edge_event_buffer_new(kEdgeBuffer) : nullptr);
    Request request = open(lines, count, edges ? kEdgeBuffer : 0);
    if (!request || (edges && !buffer)) {
      return nullptr;
    }
    return std::make_unique<GpiodInputs>(std::move(request), count, std::move(buffer));
  }

  std::unique_ptr<I2c> open_i2c() override {
    const int fd = ::open(paths_.i2c.c_str(), O_RDWR | O_CLOEXEC);
    if (fd < 0) {
      return nullptr;
    }
    auto bus = std::make_unique<DevI2c>(fd);
    // 待つ上限は 10 ms の単位。やり直しは、部品ごとの処理が周をまたいで行う
    if (::ioctl(fd, I2C_TIMEOUT, 1UL) != 0 || ::ioctl(fd, I2C_RETRIES, 0UL) != 0) {
      return nullptr;
    }
    return bus;
  }

 private:
  Request open(const LineConfig& lines, std::size_t count, std::size_t edge_buffer) const {
    const RequestConfig config(gpiod_request_config_new());
    if (!chip_ || !config || count > kMaxLines) {
      return nullptr;
    }
    gpiod_request_config_set_consumer(config.get(), kConsumer);
    gpiod_request_config_set_event_buffer_size(config.get(), edge_buffer);
    return Request(gpiod_chip_request_lines(chip_.get(), config.get(), lines.get()));
  }

  LinuxPaths paths_;
  Chip chip_;
};

}  // namespace

std::unique_ptr<Os> make_linux_os(LinuxPaths paths) {
  return std::make_unique<LinuxOs>(std::move(paths));
}

}  // namespace robot_base::hal::rpi
