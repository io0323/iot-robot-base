"""目（LED）と音。失敗しても遅れても、走行と首の処理には影響させない。"""

import logging
import queue
import threading
import time
from collections.abc import Callable
from typing import Protocol

from .action.definition import EyePattern, SoundClip
from .devices import Devices
from .eyes import Eyes, Spi, open_spi
from .sound import Speaker

logger = logging.getLogger(__name__)

MAX_PENDING = 100


class Media(Protocol):
    def show_eyes(self, pattern: EyePattern) -> None: ...

    def play_sound(self, clip: SoundClip) -> None: ...

    def stop_sound(self) -> None: ...


class LogMedia:
    """時刻と名前をログに残すだけ。シミュレーターと、部品がないときに使う。"""

    def show_eyes(self, pattern: EyePattern) -> None:
        self._record("media.eyes", pattern)

    def play_sound(self, clip: SoundClip) -> None:
        self._record("media.sound", clip)

    def stop_sound(self) -> None:
        self._record("media.sound", None)

    @staticmethod
    def _record(event: str, name: str | None) -> None:
        logger.info(event, extra={"at_mono_ns": time.monotonic_ns(), "media": name})


class DeviceMedia:
    """LED とスピーカー。片方がなくても、もう片方は使う。"""

    def __init__(self, eyes: Eyes | None, speaker: Speaker | None) -> None:
        self._eyes = eyes
        self._speaker = speaker

    def show_eyes(self, pattern: EyePattern) -> None:
        if self._eyes is not None:
            self._eyes.show(pattern)

    def play_sound(self, clip: SoundClip) -> None:
        if self._speaker is not None:
            self._speaker.play(clip)

    def stop_sound(self) -> None:
        if self._speaker is not None:
            self._speaker.stop()


def open_media(
    devices: Devices, open_spi: Callable[[], Spi] = open_spi, program: str = "aplay"
) -> DeviceMedia:
    """開けない部品は、記録だけ残して使わない。"""
    eyes = None
    if devices.eyes is not None:
        try:
            eyes = Eyes(open_spi(), devices.eyes.brightness)
        except (ImportError, OSError) as error:
            logger.warning("media.no_eyes", extra={"detail": repr(error)})
    speaker = None
    if devices.sound is not None:
        speaker = Speaker(devices.sound.device, devices.sound.volume, program)
    return DeviceMedia(eyes, speaker)


class ThreadedMedia:
    """専用のスレッドで順に動かす。呼んだ側は待たず、例外も受け取らない。"""

    def __init__(self, device: Media) -> None:
        self._device = device
        self._pending: queue.Queue[Callable[[], None]] = queue.Queue(MAX_PENDING)
        # 固まった部品を待って、プロセスが終われなくなるのを防ぐ
        threading.Thread(target=self._work, name="media", daemon=True).start()

    def show_eyes(self, pattern: EyePattern) -> None:
        self._put(lambda: self._device.show_eyes(pattern))

    def play_sound(self, clip: SoundClip) -> None:
        self._put(lambda: self._device.play_sound(clip))

    def stop_sound(self) -> None:
        self._put(self._device.stop_sound)

    def _put(self, operation: Callable[[], None]) -> None:
        try:
            self._pending.put_nowait(operation)
        except queue.Full:
            logger.warning("media.dropped")

    def _work(self) -> None:
        while True:
            operation = self._pending.get()
            try:
                operation()
            except Exception:  # 目と音の失敗で、本体の動きを止めない
                logger.exception("media.failed")
