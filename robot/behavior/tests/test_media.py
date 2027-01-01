import json
import os
import stat
import threading
import time
from pathlib import Path

import pytest
from robot_base_behavior.devices import Devices, EyesSettings, SoundSettings
from robot_base_behavior.eyes import LED_COUNT, PATTERNS, RESET, SPI_HZ, Eyes, encode
from robot_base_behavior.media import ThreadedMedia, open_media
from robot_base_behavior.sound import CLIPS, RATE_HZ, Speaker, synthesize

NO_CAMERA = Devices(None, EyesSettings(brightness=0.1), SoundSettings(device="test", volume=0.3))


class FakeSpi:
    def __init__(self) -> None:
        self.sent: list[bytes] = []
        self.fail = False
        self.changed = threading.Condition()

    def writebytes2(self, data: bytes) -> None:
        with self.changed:
            self.sent.append(data)
            self.changed.notify_all()
        if self.fail:
            raise OSError("unplugged")

    def wait(self, count: int) -> None:
        with self.changed:
            assert self.changed.wait_for(lambda: len(self.sent) >= count, 5)


def decode(data: bytes) -> list[tuple[int, int, int]]:
    """SPI の線の High の長さから、LED が受け取る値に戻す。"""
    body = data[len(RESET) : -len(RESET)]
    bits = "".join(f"{byte:08b}" for byte in body)
    groups = [bits[i : i + 3] for i in range(0, len(bits), 3)]
    assert set(groups) <= {"100", "110"}
    text = "".join("1" if group == "110" else "0" for group in groups)
    values = [int(text[i : i + 8], 2) for i in range(0, len(text), 8)]
    return [(red, green, blue) for green, red, blue in zip(*[iter(values)] * 3, strict=True)]


def test_the_signal_has_the_right_colors_and_times() -> None:
    colors = [(200, 100, 50)] * LED_COUNT
    data = encode(colors, 0.1)
    assert decode(data) == [(20, 10, 5)] * LED_COUNT
    # WS2812B の資料の範囲（0 は 0.4 µs、1 は 0.8 µs、どちらも ±0.15 µs）
    assert 0.25 <= 1e6 / SPI_HZ <= 0.55
    assert 0.65 <= 2e6 / SPI_HZ <= 0.95
    assert len(RESET) * 8 / SPI_HZ >= 280e-6


@pytest.mark.parametrize("pattern", PATTERNS)
def test_every_pattern_is_for_all_leds(pattern: str) -> None:
    steps = PATTERNS[pattern]  # type: ignore[index]
    assert all(len(colors) == LED_COUNT for _, colors in steps)
    # 1秒に3回より速い点滅は、発作を起こすことがある
    period_s = sum(seconds or 1 for seconds, _ in steps)
    assert period_s >= 1 / 3


def test_eyes_blink_until_the_next_pattern() -> None:
    spi = FakeSpi()
    eyes = Eyes(spi, 0.1)
    spi.wait(1)
    eyes.show("alert")
    spi.wait(4)
    eyes.show("off")
    time.sleep(0.1)
    count = len(spi.sent)
    time.sleep(0.4)
    assert len(spi.sent) == count
    assert decode(spi.sent[-1]) == [(0, 0, 0)] * LED_COUNT


def test_a_failed_led_is_reported_to_the_next_call() -> None:
    spi = FakeSpi()
    spi.fail = True
    eyes = Eyes(spi, 0.1)
    spi.wait(1)
    time.sleep(0.05)
    with pytest.raises(OSError, match="unplugged"):
        eyes.show("happy")


def test_missing_parts_are_skipped(tmp_path: Path) -> None:
    def no_spi() -> FakeSpi:
        raise FileNotFoundError("/dev/spidev0.0")

    media = open_media(NO_CAMERA, no_spi)
    media.show_eyes("happy")
    nothing = open_media(Devices(None, None, None), no_spi)
    nothing.show_eyes("happy")
    nothing.play_sound("beep_ok")
    nothing.stop_sound()
    # aplay も部品もない。専用のスレッドは、失敗した後も次を受け取る
    spi = FakeSpi()
    threaded = ThreadedMedia(open_media(NO_CAMERA, lambda: spi, str(tmp_path / "missing")))
    threaded.play_sound("beep_ok")
    threaded.show_eyes("happy")
    spi.wait(2)


@pytest.mark.parametrize("clip", CLIPS)
def test_sounds_are_short_and_within_the_volume(clip: str) -> None:
    data = synthesize(clip, 0.3)  # type: ignore[arg-type]
    samples = [int.from_bytes(data[i : i + 2], "little", signed=True) for i in (0, len(data) - 2)]
    assert samples == [0, 0]  # 始まりと終わりは無音
    assert 0.1 < len(data) / 2 / RATE_HZ < 3
    loudest = max(abs(value) for value in memoryview(data).cast("h"))
    assert 0.25 * 32767 < loudest <= 0.3 * 32767


@pytest.fixture
def player(tmp_path: Path) -> Path:
    """鳴らし続けるふりをする aplay。受け取ったものを残す。"""
    program = tmp_path / "aplay"
    program.write_text(
        "#!/usr/bin/env python3\n"
        "import json, os, sys, time\n"
        f"with open({str(tmp_path / 'played')!r}, 'a') as log:\n"
        "    size = len(sys.stdin.buffer.read())\n"
        "    print(json.dumps([os.getpid(), size, *sys.argv[1:]]), file=log)\n"
        "time.sleep(30)\n"
    )
    program.chmod(program.stat().st_mode | stat.S_IXUSR)
    return program


def started(tmp_path: Path, count: int) -> list[list[object]]:
    path = tmp_path / "played"
    deadline = time.monotonic() + 10
    while not path.exists() or len(path.read_text().splitlines()) < count:
        assert time.monotonic() < deadline
        time.sleep(0.01)
    return [json.loads(line) for line in path.read_text().splitlines()]


def is_running(pid: object) -> bool:
    try:
        os.kill(int(str(pid)), 0)
    except ProcessLookupError:
        return False
    return True


def test_a_sound_does_not_block_and_stops_at_once(tmp_path: Path, player: Path) -> None:
    speaker = Speaker("plughw:test", 0.3, str(player))
    began = time.monotonic()
    speaker.play("melody_sleep")
    assert time.monotonic() - began < 1
    (first,) = started(tmp_path, 1)
    assert first[1] == len(synthesize("melody_sleep", 0.3))
    assert "plughw:test" in first
    speaker.play("beep_ok")  # 次の音は、前の音を切る
    assert not is_running(first[0])
    second = started(tmp_path, 2)[1]
    assert is_running(second[0])
    began = time.monotonic()
    speaker.stop()
    assert time.monotonic() - began < 0.5
    assert not is_running(second[0])
    speaker.stop()


def test_a_player_that_ignores_the_signal_is_killed(tmp_path: Path, player: Path) -> None:
    text = player.read_text().replace("import json,", "import signal, json,")
    ignore = "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
    player.write_text(text.replace("with open", ignore + "with open", 1))
    speaker = Speaker("test", 0.3, str(player))
    speaker.play("beep_ok")
    (first,) = started(tmp_path, 1)
    speaker.stop()
    assert not is_running(first[0])


def test_a_failed_sound_is_reported(tmp_path: Path) -> None:
    program = tmp_path / "aplay"
    program.write_text("#!/bin/sh\nexit 1\n")
    program.chmod(0o755)
    speaker = Speaker("test", 0.3, str(program))
    speaker.play("beep_ok")
    time.sleep(0.5)
    with pytest.raises(OSError, match="aplay failed"):
        speaker.stop()
