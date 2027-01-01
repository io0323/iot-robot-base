// tools/gen.py が protocol/constants.json から作る。手で直さない。
#pragma once

#include <cstdint>

namespace robot_base::core::constants::protocol {
inline constexpr std::int64_t kVersion = 1;
inline constexpr std::int64_t kPort = 8080;
inline constexpr std::int64_t kWsMaxMessageBytes = 65536;
inline constexpr std::int64_t kWsMaxClients = 5;
inline constexpr std::int64_t kWsMotionMaxPerS = 40;
inline constexpr std::int64_t kIpcMaxMessageBytes = 1048576;
inline constexpr std::int64_t kPingIntervalMs = 1000;
inline constexpr std::int64_t kAppDisconnectAfterMs = 3000;
inline constexpr std::int64_t kRobotDisconnectAfterMs = 5000;
inline constexpr std::int64_t kIdempotencyTtlMs = 300000;
inline constexpr std::int64_t kIdempotencyMaxEntries = 256;
inline constexpr std::int64_t kStatusHz = 5;
inline constexpr std::int64_t kWsCloseUnauthorized = 4401;
inline constexpr std::int64_t kWsCloseVersionMismatch = 4409;
inline constexpr std::int64_t kWsCloseMessageTooBig = 4413;
inline constexpr std::int64_t kVideoHeaderBytes = 16;
inline constexpr std::int64_t kWsCloseIdle = 4408;
inline constexpr std::int64_t kWsCloseTooManyClients = 4429;
inline constexpr std::int64_t kHttpMaxBodyBytes = 65536;
}  // namespace robot_base::core::constants::protocol

namespace robot_base::core::constants::ipc {
inline constexpr std::int64_t kReconnectIntervalMs = 200;
inline constexpr std::int64_t kTelemetryHz = 20;
inline constexpr std::int64_t kSafetyHz = 5;
inline constexpr std::int64_t kStateHz = 5;
inline constexpr std::int64_t kPeerTimeoutMs = 600;
inline constexpr std::int64_t kEstopResultTimeoutMs = 200;
inline constexpr std::int64_t kBehaviorResultTimeoutMs = 1500;
inline constexpr std::int64_t kStoreResultTimeoutMs = 5000;
inline constexpr std::int64_t kEventQueueMax = 100;
}  // namespace robot_base::core::constants::ipc

namespace robot_base::core::constants::drive {
inline constexpr std::int64_t kPeriodMs = 100;
inline constexpr std::int64_t kMinIntervalMs = 50;
inline constexpr std::int64_t kTtlMaxMs = 300;
inline constexpr std::int64_t kFirstCommandTimeoutMs = 1000;
inline constexpr double kForwardMaxMps = 0.5;
inline constexpr double kForwardDefaultMps = 0.3;
inline constexpr double kBackwardMaxMps = 0.15;
inline constexpr double kAngularMaxRps = 1.5;
inline constexpr double kAngularDefaultRps = 1.0;
inline constexpr double kAccelMps2 = 0.5;
inline constexpr double kDecelMps2 = 1.0;
inline constexpr double kEmergencyDecelMps2 = 2.0;
inline constexpr std::int64_t kStopWaitMs = 1000;
inline constexpr double kStopSpeedMps = 0.02;
}  // namespace robot_base::core::constants::drive

namespace robot_base::core::constants::head {
inline constexpr double kPanMinDeg = -80.0;
inline constexpr double kPanMaxDeg = 80.0;
inline constexpr double kTiltMinDeg = -20.0;
inline constexpr double kTiltMaxDeg = 45.0;
inline constexpr double kMaxDps = 120.0;
inline constexpr std::int64_t kSettleMs = 500;
}  // namespace robot_base::core::constants::head

namespace robot_base::core::constants::control_loop {
inline constexpr std::int64_t kPeriodMs = 20;
inline constexpr std::int64_t kMaxConsecutiveOverruns = 5;
inline constexpr std::int64_t kBehaviorBeatIntervalMs = 100;
inline constexpr std::int64_t kBehaviorBeatTimeoutMs = 300;
inline constexpr std::int64_t kApiBeatIntervalMs = 100;
inline constexpr std::int64_t kApiBeatTimeoutMs = 500;
}  // namespace robot_base::core::constants::control_loop

namespace robot_base::core::constants::safety {
inline constexpr double kObstacleSlowM = 0.6;
inline constexpr double kObstacleStopM = 0.25;
inline constexpr double kObstacleResumeM = 0.32;
inline constexpr double kCliffRecoveryMaxMps = 0.1;
inline constexpr double kCliffRecoveryCommandMaxMps = 0.08;
inline constexpr double kTiltStopDeg = 30.0;
inline constexpr std::int64_t kTiltStopAfterMs = 100;
inline constexpr double kTiltClearDeg = 10.0;
inline constexpr std::int64_t kClearAfterMs = 1000;
inline constexpr std::int64_t kDrivePowerRestoreMs = 500;
inline constexpr double kStallOutput = 0.3;
inline constexpr double kStallSpeedMps = 0.02;
inline constexpr std::int64_t kStallAfterMs = 500;
// wheel_ で始まる値は仮の値。P6b の実機で確かめて決め直す
inline constexpr std::int64_t kWheelFaultAfterMs = 200;
inline constexpr double kWheelReverseOutput = 0.3;
inline constexpr double kWheelReverseMps = 0.05;
inline constexpr std::int64_t kWheelStopWaitMs = 1000;
inline constexpr double kWheelStoppedMps = 0.05;
inline constexpr double kWheelExcessMps = 0.2;
inline constexpr std::int64_t kWheelBrakeFaultAfterMs = 1000;
inline constexpr std::int64_t kWheelBrakeSettledAfterMs = 100;
inline constexpr std::int64_t kRangeStaleMs = 150;
inline constexpr std::int64_t kImuStaleMs = 100;
inline constexpr std::int64_t kEnvStaleMs = 5000;
inline constexpr std::int64_t kHardwareWatchdogNominalMs = 150;
inline constexpr std::int64_t kHardwareWatchdogMaxMs = 200;
inline constexpr std::int64_t kBatteryStaleMs = 1000;
}  // namespace robot_base::core::constants::safety

namespace robot_base::core::constants::battery {
inline constexpr std::int64_t kAverageMs = 1000;
inline constexpr double kLowV = 7.0;
inline constexpr double kCriticalV = 6.8;
inline constexpr double kShutdownV = 6.4;
}  // namespace robot_base::core::constants::battery

namespace robot_base::core::constants::pairing {
inline constexpr std::int64_t kOpenMs = 600000;
inline constexpr std::int64_t kMaxFailures = 5;
}  // namespace robot_base::core::constants::pairing

namespace robot_base::core::constants::control_lease {
inline constexpr std::int64_t kReleaseAfterDisconnectMs = 10000;
}  // namespace robot_base::core::constants::control_lease

namespace robot_base::core::constants::patrol {
inline constexpr std::int64_t kMaxWaypoints = 8;
inline constexpr std::int64_t kMarkerIdMin = 0;
inline constexpr std::int64_t kMarkerIdMax = 49;
inline constexpr double kMarkerSideM = 0.1;
inline constexpr std::int64_t kSearchTimeoutMs = 30000;
inline constexpr std::int64_t kBlockedTimeoutMs = 10000;
inline constexpr std::int64_t kApproachTimeoutMs = 90000;
inline constexpr std::int64_t kMarkerLostMs = 1000;
inline constexpr std::int64_t kReturnTimeoutMs = 480000;
inline constexpr double kArriveDistanceM = 0.53;
inline constexpr double kArriveBearingDeg = 5.0;
inline constexpr std::int64_t kNameMaxChars = 20;
inline constexpr std::int64_t kRunsPageMax = 50;
}  // namespace robot_base::core::constants::patrol

namespace robot_base::core::constants::action {
inline constexpr std::int64_t kDurationMinMs = 100;
inline constexpr std::int64_t kDurationMaxMs = 30000;
inline constexpr std::int64_t kTimeStepMs = 50;
inline constexpr std::int64_t kMaxPointsPerTrack = 200;
inline constexpr std::int64_t kIdMaxChars = 64;
inline constexpr std::int64_t kNameMaxChars = 20;
inline constexpr double kLinearMaxMps = 0.2;
inline constexpr double kBackwardMaxMps = 0.15;
inline constexpr double kAngularMaxRps = 1.0;
inline constexpr double kInterpolationToleranceDeg = 0.001;
inline constexpr std::int64_t kCustomMaxCount = 20;
inline constexpr std::int64_t kControllerSilentMs = 2000;
}  // namespace robot_base::core::constants::action

namespace robot_base::core::constants::video {
inline constexpr std::int64_t kWidthPx = 640;
inline constexpr std::int64_t kHeightPx = 480;
inline constexpr std::int64_t kFps = 15;
inline constexpr std::int64_t kMaxFrameBytes = 262144;
inline constexpr std::int64_t kMaxWidthPx = 1280;
inline constexpr std::int64_t kMaxHeightPx = 960;
inline constexpr std::int64_t kStaleAfterMs = 1000;
inline constexpr std::int64_t kSendTimeoutMs = 3000;
inline constexpr std::int64_t kSendBufferBytes = 131072;
}  // namespace robot_base::core::constants::video
