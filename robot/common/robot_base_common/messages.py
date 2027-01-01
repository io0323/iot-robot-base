"""受信したメッセージの検証。上限は constants.json から作った定数だけを使う。"""

from dataclasses import dataclass
from typing import Annotated, Any, Literal, Self

from pydantic import BaseModel, ConfigDict, Field, TypeAdapter, ValidationError, model_validator

from .constants import Drive, Head, Ipc, Patrol, Protocol
from .framing import Message

type ModeName = Literal["BOOT", "IDLE", "MANUAL", "PATROL", "ACTION"]
type CliffPosition = Literal["front_left", "front_right", "rear_left", "rear_right"]
type SafetyName = Literal["OK", "SAFE_STOP", "E_STOP"]
type Reason = Literal[
    "COMM_LOST",
    "CLIFF",
    "TILT",
    "BEHAVIOR_LOST",
    "LOW_BATTERY",
    "SENSOR_FAULT",
    "RESTARTED",
    "APP_ESTOP",
    "DRIVE_POWER_OFF",
    "API_LOST",
]
type ErrorCode = Literal[
    "INVALID_REQUEST",
    "UNAUTHORIZED",
    "PAIRING_CLOSED",
    "PAIRING_FAILED",
    "NOT_CONTROLLER",
    "CONTROL_BUSY",
    "INVALID_STATE",
    "REVISION_CONFLICT",
    "SAFETY_NOT_OK",
    "REASON_REMAINS",
    "ROUTE_INCOMPLETE",
    "BATTERY_LOW",
    "ACTION_INVALID",
    "BUILTIN_READONLY",
    "ACTION_LIMIT",
    "ACTIONS_TOO_LARGE",
    "ACTION_IN_USE",
    "NOT_FOUND",
    "BACKEND_UNAVAILABLE",
]

type Source = Literal["MANUAL", "PATROL", "ACTION"]
type VisitCode = Literal["reached", "unreached", "not_saved"]
type EventKind = Literal["patrol.visit", "patrol.finished", "action.finished", "power.shutdown"]
type FinishCode = Literal["completed", "cancelled", "disconnected", "safety_stop", "blocked"]
type RunResult = Literal["completed", "return_failed", "cancelled", "safety_stop"]


@dataclass(frozen=True)
class Reply:
    """要求の結果。code がなければ成功。"""

    code: ErrorCode | None = None
    message: str | None = None
    path: str | None = None
    body: Message | None = None


RequestId = Annotated[str, Field(min_length=1)]
LinearMps = Annotated[float, Field(ge=-Drive.BACKWARD_MAX_MPS, le=Drive.FORWARD_MAX_MPS)]
AngularRps = Annotated[float, Field(ge=-Drive.ANGULAR_MAX_RPS, le=Drive.ANGULAR_MAX_RPS)]
PanDeg = Annotated[float, Field(ge=Head.PAN_MIN_DEG, le=Head.PAN_MAX_DEG)]
TiltDeg = Annotated[float, Field(ge=Head.TILT_MIN_DEG, le=Head.TILT_MAX_DEG)]
Seq = Annotated[int, Field(ge=1)]
TtlMs = Annotated[int, Field(ge=1, le=Drive.TTL_MAX_MS)]


class Model(BaseModel):
    # strict にしないと "0.3" や true が数値として通る
    model_config = ConfigDict(strict=True, extra="ignore", allow_inf_nan=False, frozen=True)


# --- アプリから本体へ（WebSocket） ---


class ClientModel(Model):
    v: Annotated[int, Field(ge=Protocol.VERSION, le=Protocol.VERSION)] = Protocol.VERSION


class DriveMessage(ClientModel):
    type: Literal["drive"]
    seq: Seq
    linear_mps: LinearMps
    angular_rps: AngularRps
    ttl_ms: TtlMs


class HeadMessage(ClientModel):
    type: Literal["head"]
    seq: Seq
    pan_deg: PanDeg
    tilt_deg: TiltDeg


class SimpleRequest(ClientModel):
    type: Literal[
        "control.acquire", "control.release", "mode.stop", "safety.estop", "safety.release"
    ]
    request_id: RequestId


class ModeStart(ClientModel):
    type: Literal["mode.start"]
    request_id: RequestId
    mode: Literal["MANUAL", "PATROL", "ACTION"]
    action_id: Annotated[str, Field(min_length=1)] | None = None
    # 画面に出ているルートの版。違うルートで走らせないため、PATROL では省けない
    route_revision: Annotated[int, Field(ge=0)] | None = None

    @model_validator(mode="after")
    def _needs_what_to_run(self) -> Self:
        if self.mode == "ACTION" and self.action_id is None:
            raise ValueError("action_id is required for ACTION")
        if self.mode == "PATROL" and self.route_revision is None:
            raise ValueError("route_revision is required for PATROL")
        return self


class SafetyAck(ClientModel):
    type: Literal["safety.ack"]
    request_id: RequestId
    reasons: Annotated[list[Reason], Field(min_length=1)]


class Ping(ClientModel):
    type: Literal["ping"]
    t: float


class PairRequest(Model):
    """POST /v1/pair の本文。"""

    secret: Annotated[str, Field(min_length=1)] = Field(repr=False)
    device_name: Annotated[str, Field(min_length=1)]


type ClientRequest = SimpleRequest | ModeStart | SafetyAck
type ClientMessage = Annotated[
    DriveMessage | HeadMessage | SimpleRequest | ModeStart | SafetyAck | Ping,
    Field(discriminator="type"),
]
_CLIENT: TypeAdapter[ClientMessage] = TypeAdapter(ClientMessage)
CLIENT_TYPES = frozenset(
    {
        "drive",
        "head",
        "control.acquire",
        "control.release",
        "mode.start",
        "mode.stop",
        "safety.estop",
        "safety.ack",
        "safety.release",
        "ping",
    }
)


def parse_client(message: Message) -> ClientMessage:
    """不正なら ValueError（pydantic の ValidationError を含む）。"""
    return _CLIENT.validate_python(message)


def describe(error: ValidationError) -> str:
    """入力の値を含めずに、どこが不正かを書く。"""
    return "; ".join(
        f"{'.'.join(str(part) for part in item['loc'])}: {item['msg']}"
        for item in error.errors(include_url=False, include_input=False, include_context=False)
    )


# --- プロセス間 ---


class Allow(Model):
    forward: bool
    backward: bool
    rotate: bool
    limit_mps: Annotated[float, Field(ge=0, le=Drive.FORWARD_MAX_MPS)]


ALLOW_NONE = Allow(forward=False, backward=False, rotate=False, limit_mps=0.0)


class Safety(Model):
    type: Literal["safety"]
    safety: SafetyName
    reasons: list[Reason]
    allow: Allow
    # 今、床を検出できない位置。前の版の motiond は送らない
    cliffs: list[CliffPosition] | None = None


class SafetyResult(Model):
    type: Literal["result"]
    request_id: RequestId
    ok: bool
    code: ErrorCode | None


class Telemetry(Model):
    """behavior が使う項目だけ。"""

    type: Literal["telemetry"]
    safety: SafetyName
    reasons: list[Reason]
    allow: Allow
    speed_mps: float | None
    yaw_deg: float | None
    pan_deg: float | None
    tilt_deg: float | None
    battery_v: float | None
    temp_c: float | None
    humid_pct: float | None


class PatrolProgress(Model):
    run_id: Annotated[str, Field(min_length=1)]
    phase: Literal["outbound", "returning"]
    index: Annotated[int, Field(ge=0)]
    total: Annotated[int, Field(ge=0, le=Patrol.MAX_WAYPOINTS)]
    waypoint_name: str


class State(Model):
    type: Literal["state"]
    mode: ModeName
    speed_mps: float | None
    pan_deg: float | None
    tilt_deg: float | None
    battery_v: float | None
    patrol: PatrolProgress | None


class ControlRequest(Model):
    client_id: Annotated[str, Field(min_length=1)]
    recv_mono_ns: Annotated[int, Field(ge=0)]


class ControlDrive(ControlRequest):
    type: Literal["drive"]
    seq: Seq
    linear_mps: LinearMps
    angular_rps: AngularRps
    ttl_ms: TtlMs


class ControlHead(ControlRequest):
    type: Literal["head"]
    seq: Seq
    pan_deg: PanDeg
    tilt_deg: TiltDeg


class ControlStart(ControlRequest):
    type: Literal["mode.start"]
    request_id: RequestId
    mode: Literal["MANUAL", "PATROL", "ACTION"]
    action_id: Annotated[str, Field(min_length=1)] | None = None
    # 画面に出ているルートの版。違うルートで走らせないため、PATROL では省けない
    route_revision: Annotated[int, Field(ge=0)] | None = None

    @model_validator(mode="after")
    def _needs_what_to_run(self) -> Self:
        if self.mode == "ACTION" and self.action_id is None:
            raise ValueError("action_id is required for ACTION")
        if self.mode == "PATROL" and self.route_revision is None:
            raise ValueError("route_revision is required for PATROL")
        return self


class ControlStop(ControlRequest):
    type: Literal["mode.stop"]
    request_id: RequestId
    # 操縦を離れるだけなら、巡回は止めない
    keep_patrol: bool = False


class ControllerLost(ControlRequest):
    """操縦権を持つ接続が切れた。応答はない。"""

    type: Literal["controller.lost"]


class StoreActionsList(ControlRequest):
    type: Literal["store.actions.list"]
    request_id: RequestId


class StoreActionsPut(ControlRequest):
    type: Literal["store.actions.put"]
    request_id: RequestId
    # 読んだときの版。新しいものでは None
    revision: Annotated[int, Field(ge=1)] | None
    # 中身は、場所と理由を返せるように action の側で検証する
    definition: dict[str, Any]


class StoreActionsDelete(ControlRequest):
    type: Literal["store.actions.delete"]
    request_id: RequestId
    action_id: Annotated[str, Field(min_length=1)]


class StoreRouteGet(ControlRequest):
    type: Literal["store.route.get"]
    request_id: RequestId


class StoreRoutePut(ControlRequest):
    type: Literal["store.route.put"]
    request_id: RequestId
    # 中身は、場所と理由を返せるように patrol の側で検証する
    route: dict[str, Any]


class StoreRunsList(ControlRequest):
    type: Literal["store.runs.list"]
    request_id: RequestId
    # この巡回より古いものを返す。None なら最新から
    before: Annotated[str, Field(min_length=1)] | None
    limit: Annotated[int, Field(ge=1, le=Patrol.RUNS_PAGE_MAX)]


class StoreRunsGet(ControlRequest):
    type: Literal["store.runs.get"]
    request_id: RequestId
    run_id: Annotated[str, Field(min_length=1)]


class StoreRunsDelete(ControlRequest):
    type: Literal["store.runs.delete"]
    request_id: RequestId


class StorePhotosGet(ControlRequest):
    type: Literal["store.photos.get"]
    request_id: RequestId
    photo_id: Annotated[str, Field(min_length=1)]


type ActionRequest = StoreActionsList | StoreActionsPut | StoreActionsDelete
type PatrolRequest = (
    StoreRouteGet | StoreRoutePut | StoreRunsList | StoreRunsGet | StoreRunsDelete | StorePhotosGet
)
type StoreRequest = ActionRequest | PatrolRequest
type ControlMessage = Annotated[
    ControlDrive
    | ControlHead
    | ControlStart
    | ControlStop
    | ControllerLost
    | StoreActionsList
    | StoreActionsPut
    | StoreActionsDelete
    | StoreRouteGet
    | StoreRoutePut
    | StoreRunsList
    | StoreRunsGet
    | StoreRunsDelete
    | StorePhotosGet,
    Field(discriminator="type"),
]
_CONTROL: TypeAdapter[ControlMessage] = TypeAdapter(ControlMessage)


def parse_control(message: Message) -> ControlMessage:
    """robot-api から behavior への要求。不正なら ValidationError。"""
    return _CONTROL.validate_python(message)


class ControlResult(Model):
    type: Literal["result"]
    client_id: Annotated[str, Field(min_length=1)]
    request_id: RequestId
    ok: bool
    code: ErrorCode | None
    message: str | None = None
    path: str | None = None
    body: dict[str, Any] | None = None


class ControlEvent(Model):
    type: Literal["event"]
    at_ms: Annotated[int, Field(ge=0)]
    kind: EventKind
    code: str | None
    detail: str | None


STATE_INTERVAL_S = 1 / Ipc.STATE_HZ
