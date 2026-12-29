#include "robot_base/ipc/log.hpp"

#include <array>
#include <chrono>
#include <cstdio>
#include <ctime>
#include <iostream>
#include <nlohmann/json.hpp>
#include <string>

namespace robot_base::ipc {

void log_event(std::string_view level, std::string_view event,
               std::initializer_list<std::pair<std::string_view, std::string_view>> fields) {
  using std::chrono::duration_cast;
  using std::chrono::milliseconds;
  using std::chrono::system_clock;
  const auto now = system_clock::now();
  const auto ms = duration_cast<milliseconds>(now.time_since_epoch()).count() % 1000;
  const std::time_t seconds = system_clock::to_time_t(now);
  std::tm utc{};
  gmtime_r(&seconds, &utc);
  std::array<char, 32> date{};
  static_cast<void>(std::strftime(date.data(), date.size(), "%Y-%m-%dT%H:%M:%S", &utc));
  std::array<char, 8> fraction{};
  static_cast<void>(
      std::snprintf(fraction.data(), fraction.size(), ".%03dZ", static_cast<int>(ms)));

  nlohmann::ordered_json entry{{"at", std::string(date.data()) + fraction.data()},
                               {"process", "motiond"},
                               {"level", level},
                               {"event", event}};
  for (const auto& [key, value] : fields) {
    entry[std::string(key)] = value;
  }
  // 受信した文字列が UTF-8 として壊れていても、ログの出力で落ちない
  std::cout << entry.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace) << '\n'
            << std::flush;
}

}  // namespace robot_base::ipc
