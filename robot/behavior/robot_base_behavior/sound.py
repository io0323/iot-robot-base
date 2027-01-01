"""音。このファイルの式だけで作り、aplay で鳴らす。ほかから持ってきた音は使わない。"""

import subprocess
import tempfile

import numpy as np

from .action.definition import SoundClip

RATE_HZ = 48_000
# 音の始まりと終わりを滑らかにして、雑音を防ぐ
FADE_S = 0.01
STOP_WAIT_S = 0.2

# (高さ Hz、長さ 秒)。高さ 0 は無音
CLIPS: dict[SoundClip, tuple[tuple[float, float], ...]] = {
    "beep_ok": ((880, 0.08), (0, 0.04), (1320, 0.12)),
    "beep_alert": ((1760, 0.15), (0, 0.1)) * 4,
    "beep_error": ((330, 0.2), (0, 0.05), (220, 0.35)),
    "melody_happy": ((523, 0.15), (659, 0.15), (784, 0.15), (1047, 0.3), (784, 0.15), (1047, 0.4)),
    "melody_sleep": ((659, 0.4), (523, 0.4), (440, 0.4), (392, 0.8)),
}


def synthesize(clip: SoundClip, volume: float) -> bytes:
    """16ビット、1チャンネル。"""
    parts = []
    for pitch_hz, seconds in CLIPS[clip]:
        time_s = np.arange(round(RATE_HZ * seconds)) / RATE_HZ
        edge = np.minimum(time_s, time_s[::-1]) / FADE_S
        parts.append(np.sin(2 * np.pi * pitch_hz * time_s) * np.clip(edge, 0, 1))
    samples = np.concatenate(parts) * volume * 32767
    return bytes(samples.astype("<i2").tobytes())


class Speaker:
    """play は鳴り終わりを待たない。次の play と stop は、鳴っている音をすぐに切る。"""

    def __init__(self, device: str, volume: float, program: str = "aplay") -> None:
        self._command = (
            *(program, "--quiet", "--device", device, "--file-type", "raw"),
            *("--format", "S16_LE", "--rate", str(RATE_HZ), "--channels", "1"),
        )
        self._volume = volume
        self._playing: subprocess.Popen[bytes] | None = None

    def play(self, clip: SoundClip) -> None:
        self.stop()
        # パイプで渡すと、長い音の書き込みで待たされて、止める指示を受け取れない
        with tempfile.TemporaryFile() as data:
            data.write(synthesize(clip, self._volume))
            data.seek(0)
            self._playing = subprocess.Popen(self._command, stdin=data)  # noqa: S603

    def stop(self) -> None:
        playing, self._playing = self._playing, None
        if playing is None:
            return
        if playing.poll() is None:
            playing.terminate()
            try:
                playing.wait(STOP_WAIT_S)
            except subprocess.TimeoutExpired:
                playing.kill()
                playing.wait()
        elif playing.returncode > 0:
            raise OSError(f"aplay failed with {playing.returncode}")
