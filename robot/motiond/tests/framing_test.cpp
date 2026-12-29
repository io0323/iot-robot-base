#include "robot_base/ipc/framing.hpp"

#include <gtest/gtest.h>

#include <string>

#include "robot_base/core/constants.hpp"

namespace robot_base::ipc {
namespace {

constexpr auto kMax = static_cast<std::size_t>(core::constants::protocol::kIpcMaxMessageBytes);

TEST(Framing, LengthIsBigEndian) {
  const auto frame = encode_frame(std::string(258, 'x'));
  ASSERT_TRUE(frame);
  EXPECT_EQ(frame->substr(0, 4), std::string("\x00\x00\x01\x02", 4));
}

TEST(Framing, ReadsSplitAndJoinedMessages) {
  const std::string stream = *encode_frame("first") + *encode_frame("") + *encode_frame("third");
  for (const std::size_t chunk : {std::size_t{1}, std::size_t{7}, stream.size()}) {
    FrameDecoder decoder;
    std::string joined;
    for (std::size_t i = 0; i < stream.size(); i += chunk) {
      const std::string part = stream.substr(i, chunk);
      decoder.feed(part.data(), part.size());
      while (const auto body = decoder.next()) {
        joined += *body + "|";
      }
    }
    EXPECT_EQ(joined, "first||third|");
  }
}

TEST(Framing, LimitIsOneMebibyte) {
  EXPECT_TRUE(encode_frame(std::string(kMax, 'x')));
  EXPECT_FALSE(encode_frame(std::string(kMax + 1, 'x')));

  FrameDecoder decoder;
  const std::string header("\x00\x10\x00\x01", 4);
  decoder.feed(header.data(), header.size());
  EXPECT_FALSE(decoder.next());
  EXPECT_TRUE(decoder.broken());
}

}  // namespace
}  // namespace robot_base::ipc
