"""アクションの読み書きの要求と、再生の準備。"""

import logging
import time

from robot_base_common.constants import Ipc
from robot_base_common.messages import (
    Reply,
    StoreActionsDelete,
    StoreActionsPut,
    StoreRequest,
)

from ..media import Media
from ..settings import DriveLimits
from ..store import Refused, RobotStore, StoreError
from .definition import ActionDefinition, ActionInvalid
from .player import Playback, PlayerMotion

logger = logging.getLogger(__name__)


class ActionService:
    def __init__(
        self, store: RobotStore, motion: PlayerMotion, media: Media, limits: DriveLimits
    ) -> None:
        self._store = store
        self._motion = motion
        self._media = media
        self._limits = limits

    async def handle(self, request: StoreRequest) -> Reply:
        try:
            if isinstance(request, StoreActionsPut):
                definition = ActionDefinition.parse(request.definition)
                revision = await self._store.put_action(definition, request.revision)
                return Reply(body={"revision": revision, "definition": definition.dump()})
            if isinstance(request, StoreActionsDelete):
                await self._store.delete_action(request.action_id)
                return Reply()
            return Reply(body={"actions": await self._store.actions()})
        except ActionInvalid as error:
            return Reply("ACTION_INVALID", error.message, error.path)
        except Refused as error:
            return Reply(error.code, error.message)
        except StoreError as error:
            return _unavailable(error)

    async def prepare(self, action_id: str, recv_mono_ns: int) -> Playback | Reply:
        """定義を読んで検証し直す。始められなければ、その理由を返す。"""
        try:
            saved = await self._store.action(action_id)
            if saved is None:
                return Reply("NOT_FOUND", "no such action")
            definition = ActionDefinition.parse(saved)
            definition.check_limits(self._limits)
        except ActionInvalid as error:
            return Reply("ACTION_INVALID", error.message, error.path)
        except StoreError as error:
            return _unavailable(error)
        if time.monotonic_ns() - recv_mono_ns > Ipc.BEHAVIOR_RESULT_TIMEOUT_MS * 1_000_000:
            # robot-api は、もう「応答なし」と返している。失敗したと見えた後に動き出さない
            return Reply("BACKEND_UNAVAILABLE", "too late to start")
        telemetry = self._motion.telemetry
        head_deg = None
        if telemetry and telemetry.pan_deg is not None and telemetry.tilt_deg is not None:
            head_deg = (telemetry.pan_deg, telemetry.tilt_deg)
        if definition.moves_head and head_deg is None:
            return Reply("INVALID_STATE", "the head angle is unknown")
        # 前に再生した sleep の目を残さない
        self._media.show_eyes("normal")
        return Playback(definition, self._motion, self._media, head_deg)

    def wake(self) -> None:
        """sleep の後の、次の操作。"""
        self._media.show_eyes("normal")


def _unavailable(error: StoreError) -> Reply:
    logger.error("store.failed", extra={"detail": str(error)})
    return Reply("BACKEND_UNAVAILABLE", "the storage is not available")
