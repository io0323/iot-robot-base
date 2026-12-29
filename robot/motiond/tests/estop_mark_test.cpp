#include "robot_base/ipc/estop_mark.hpp"

#include <gtest/gtest.h>
#include <sys/stat.h>

#include <fstream>

#include "client.hpp"
#include "robot_base/core/safety.hpp"

namespace robot_base {
namespace {

using core::AppEstop;
using core::DrivePowerOff;

class Mark : public ::testing::Test {
 protected:
  void put(const std::string& text) const { std::ofstream(path, std::ios::trunc) << text; }

  test::TempDir dir;
  std::string path{dir.path + "/estop.json"};
  ipc::EstopMark mark{path};
};

TEST_F(Mark, OnlyAMissingFileMeansNoEstop) {
  EXPECT_EQ(mark.load(), 0u);
  for (const char* text : {"", "{", "null", "[]", "{}", R"({"reasons":[]})",
                           R"({"reasons":"APP_ESTOP"})", R"({"reasons":["UNKNOWN"]})",
                           R"({"reasons":["DRIVE_POWER_OFF","CLIFF"]})", R"({"reasons":[1]})"}) {
    put(text);
    EXPECT_EQ(mark.load(), AppEstop) << text;
  }
}

TEST_F(Mark, WrittenReasonsAreRestored) {
  for (const std::uint32_t reasons :
       {std::uint32_t{AppEstop}, std::uint32_t{DrivePowerOff}, AppEstop | DrivePowerOff}) {
    ASSERT_TRUE(mark.write(reasons));
    EXPECT_EQ(mark.load(), reasons);
    EXPECT_FALSE(std::filesystem::exists(path + ".tmp"));
  }
  EXPECT_TRUE(mark.remove());
  EXPECT_TRUE(mark.remove());
  EXPECT_EQ(mark.load(), 0u);
}

TEST_F(Mark, PartialFileMeansEstop) {
  std::ofstream(path + ".tmp") << "{";
  EXPECT_EQ(mark.load(), AppEstop);
  EXPECT_TRUE(mark.remove());
  EXPECT_EQ(mark.load(), 0u);
}

TEST_F(Mark, UnreadableOrStrangeFilesMeanEstop) {
  std::filesystem::create_directory(path);
  EXPECT_EQ(mark.load(), AppEstop);
  EXPECT_FALSE(mark.write(AppEstop));
  EXPECT_FALSE(mark.remove());
  std::filesystem::remove(path);

  std::filesystem::create_symlink("/nonexistent/target", path);
  EXPECT_EQ(mark.load(), AppEstop);
  EXPECT_TRUE(mark.remove());

  if (::geteuid() != 0) {  // root は権限を無視して読める
    ASSERT_TRUE(mark.write(DrivePowerOff));
    ASSERT_EQ(::chmod(path.c_str(), 0), 0);
    EXPECT_EQ(mark.load(), AppEstop);
  }
}

TEST(MarkDirectory, MissingDirectoryCannotBeWritten) {
  EXPECT_FALSE(ipc::EstopMark("/nonexistent/estop.json").write(AppEstop));
}

}  // namespace
}  // namespace robot_base
