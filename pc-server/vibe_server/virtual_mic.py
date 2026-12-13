from __future__ import annotations

import logging
import math
import threading
import time
from collections import deque
from dataclasses import dataclass

import numpy as np

from .config import VirtualMicConfig

logger = logging.getLogger(__name__)

VB_CABLE_DOWNLOAD_URL = "https://vb-audio.com/Cable/"

VIRTUAL_CABLE_KEYWORDS = (
    "cable input",
    "vb-audio virtual cable",
    "vb-audio cable",
    "voicemeeter input",
    "voicemeeter aux input",
    "virtual audio cable",
    "virtual audio device",
    "steam streaming",
    "streaming audio",
    "ivcam",
    "虚拟音频",
    "虚拟声卡",
    "虚拟麦克风",
)

HOSTAPI_PRIORITY = {
    "Windows WASAPI": 0,
    "Windows DirectSound": 1,
    "MME": 2,
    "Core Audio": 0,
    "ALSA": 1,
    "PulseAudio": 1,
    "JACK Audio Connection Kit": 2,
    "Windows WDM-KS": 9,
}

SKIP_GENERIC_DEVICE_NAMES = (
    "microsoft 声音映射器",
    "microsoft sound mapper",
    "主声音驱动程序",
    "primary sound driver",
)


@dataclass(frozen=True)
class AudioOutputDevice:
    id: int
    name: str
    hostapi: str
    default_samplerate: int
    max_output_channels: int
    is_virtual_cable: bool

    def to_dict(self) -> dict:
        return {
            "id": self.id,
            "name": self.name,
            "hostapi": self.hostapi,
            "default_samplerate": self.default_samplerate,
            "max_output_channels": self.max_output_channels,
            "is_virtual_cable": self.is_virtual_cable,
        }


def is_virtual_cable_name(name: str) -> bool:
    low = name.lower()
    if "cable input" in low:
        return True
    return any(kw in low for kw in VIRTUAL_CABLE_KEYWORDS)


def _virtual_cable_rank(name: str) -> int:
    low = name.lower()
    if "cable input" in low and "vb-audio" in low:
        return 0
    if "cable input" in low:
        return 1
    if "vb-audio" in low or "voicemeeter" in low:
        return 2
    if "virtual audio" in low:
        return 3
    if "steam streaming" in low or "ivcam" in low or "streaming audio" in low:
        return 4
    if "虚拟音频" in low or "虚拟声卡" in low or "虚拟麦克风" in low:
        return 5
    return 10


def list_output_devices() -> list[AudioOutputDevice]:
    """Return deduplicated output devices preferring WASAPI -> DirectSound -> MME."""
    try:
        import sounddevice as sd
    except Exception as exc:
        logger.warning("sounddevice 不可用，无法枚举音频输出设备: %s", exc)
        return []

    try:
        hostapis = sd.query_hostapis()
        raw_devices = sd.query_devices()
    except Exception as exc:
        logger.warning("枚举音频设备失败: %s", exc)
        return []

    candidates: list[tuple[int, AudioOutputDevice]] = []
    for idx, dev in enumerate(raw_devices):
        max_out = int(dev.get("max_output_channels", 0) or 0)
        if max_out <= 0:
            continue
        name = str(dev.get("name", "")).strip()
        if not name:
            continue
        low_name = name.lower()
        if any(skip in low_name for skip in SKIP_GENERIC_DEVICE_NAMES):
            continue
        api_idx = int(dev.get("hostapi", 0) or 0)
        hostapi_name = str(hostapis[api_idx]["name"]) if 0 <= api_idx < len(hostapis) else "Unknown"
        prio = HOSTAPI_PRIORITY.get(hostapi_name, 5)
        if prio >= 9:
            # Skip raw WDM-KS endpoints which often fail to open in shared mode
            continue
        sr = int(round(float(dev.get("default_samplerate", 48000.0) or 48000.0)))
        candidates.append(
            (
                prio,
                AudioOutputDevice(
                    id=idx,
                    name=name,
                    hostapi=hostapi_name,
                    default_samplerate=sr if sr > 0 else 48000,
                    max_output_channels=max_out,
                    is_virtual_cable=is_virtual_cable_name(name),
                ),
            )
        )

    # Deduplicate by normalized device name keeping the highest-priority host API
    best_by_name: dict[str, tuple[int, AudioOutputDevice]] = {}
    for prio, dev in candidates:
        key = dev.name.lower()
        existing = best_by_name.get(key)
        if existing is None or prio < existing[0]:
            best_by_name[key] = (prio, dev)

    deduped = [item[1] for item in best_by_name.values()]
    deduped.sort(
        key=lambda d: (
            0 if d.is_virtual_cable else 1,
            _virtual_cable_rank(d.name),
            HOSTAPI_PRIORITY.get(d.hostapi, 5),
            d.name.lower(),
        )
    )
    return deduped


def find_preferred_device(
    devices: list[AudioOutputDevice],
    saved_name: str = "",
) -> AudioOutputDevice | None:
    if not devices:
        return None
    if saved_name:
        target = saved_name.strip().lower()
        for dev in devices:
            if dev.name.lower() == target:
                return dev
        for dev in devices:
            if target in dev.name.lower():
                return dev
    for dev in devices:
        if dev.is_virtual_cable:
            return dev
    return None


def resample_linear(samples: np.ndarray, src_rate: int, dst_rate: int) -> np.ndarray:
    """Lightweight linear resampler for real-time voice blocks."""
    if src_rate == dst_rate or samples.size == 0:
        return samples
    out_len = max(1, int(round(samples.size * (dst_rate / float(src_rate)))))
    if out_len == samples.size:
        return samples
    x_old = np.linspace(0.0, 1.0, num=samples.size, endpoint=False, dtype=np.float32)
    x_new = np.linspace(0.0, 1.0, num=out_len, endpoint=False, dtype=np.float32)
    return np.interp(x_new, x_old, samples).astype(np.float32)


class StreamingResampler:
    """Stateful linear resampler preserving fractional phase across consecutive audio chunks."""

    def __init__(self, src_rate: int, dst_rate: int) -> None:
        self.reset(src_rate, dst_rate)

    def reset(self, src_rate: int | None = None, dst_rate: int | None = None) -> None:
        if src_rate:
            self.src_rate = max(1, int(src_rate))
        if dst_rate:
            self.dst_rate = max(1, int(dst_rate))
        self._step = self.src_rate / float(self.dst_rate)
        self._buf = np.zeros(0, dtype=np.float32)
        self._pos = 0.0

    def process(self, samples: np.ndarray) -> np.ndarray:
        if self.src_rate == self.dst_rate or samples.size == 0:
            return samples
        self._buf = (
            np.concatenate((self._buf, samples))
            if self._buf.size
            else samples.astype(np.float32, copy=True)
        )
        n = self._buf.size
        if n < 2:
            return np.zeros(0, dtype=np.float32)

        last = n - 1  # Need buf[i + 1] for linear interpolation
        count = int(np.floor((last - self._pos) / self._step)) + 1 if self._pos <= last else 0
        if count <= 0:
            return np.zeros(0, dtype=np.float32)

        idx = self._pos + np.arange(count, dtype=np.float64) * self._step
        i0 = idx.astype(np.int64)
        frac = (idx - i0).astype(np.float32)
        out = self._buf[i0] * (1.0 - frac) + self._buf[i0 + 1] * frac
        self._pos += count * self._step

        keep = int(np.floor(self._pos))
        if keep > 0:
            self._buf = self._buf[keep:]
            self._pos -= keep
        return out.astype(np.float32)


def compute_level_normalized(samples: np.ndarray) -> float:
    """Return perceptual 0.0..1.0 VU meter level based on dBFS (-60dB..0dB)."""
    if samples.size == 0:
        return 0.0
    rms = float(np.sqrt(np.mean(np.square(samples, dtype=np.float32))))
    if rms <= 1e-6:
        return 0.0
    db = 20.0 * math.log10(rms)
    return float(max(0.0, min(1.0, (db + 60.0) / 60.0)))


def process_pcm16_frame(
    pcm16_bytes: bytes,
    *,
    src_rate: int,
    dst_rate: int,
    muted: bool = False,
    gain: float = 1.0,
    noise_gate_enabled: bool = False,
    noise_gate_db: float = -45.0,
    gate_gain_state: float = 1.0,
    resampler: StreamingResampler | None = None,
) -> tuple[np.ndarray, float, float]:
    """
    Convert PCM16 little-endian bytes to float32 mono samples at dst_rate with gain,
    soft limiting, and optional smooth noise gate.
    Returns (processed_samples, vu_level_0_to_1, next_gate_gain_state).
    """
    usable_len = len(pcm16_bytes) - (len(pcm16_bytes) % 2)
    if usable_len <= 0:
        return np.zeros(0, dtype=np.float32), 0.0, gate_gain_state

    samples = np.frombuffer(pcm16_bytes[:usable_len], dtype="<i2").astype(np.float32) / 32768.0
    if src_rate != dst_rate:
        if resampler is not None:
            if resampler.src_rate != src_rate or resampler.dst_rate != dst_rate:
                resampler.reset(src_rate, dst_rate)
            samples = resampler.process(samples)
        else:
            samples = resample_linear(samples, src_rate, dst_rate)
        if samples.size == 0:
            return np.zeros(0, dtype=np.float32), 0.0, gate_gain_state

    if muted:
        return np.zeros(samples.size, dtype=np.float32), 0.0, gate_gain_state

    # Apply software gain with per-sample knee soft-limiter above 0.92 (leaves normal levels untouched)
    clamped_gain = max(0.0, min(4.0, float(gain)))
    if clamped_gain != 1.0:
        samples = samples * clamped_gain
    if samples.size > 0:
        over = np.abs(samples) > 0.92
        if over.any():
            mag = np.abs(samples[over])
            samples[over] = np.sign(samples[over]) * (
                0.92 + 0.08 * np.tanh((mag - 0.92) / 0.08)
            )

    rms = float(np.sqrt(np.mean(np.square(samples, dtype=np.float32)))) if samples.size > 0 else 0.0
    db = 20.0 * math.log10(max(rms, 1e-7))

    next_gate = 1.0
    if noise_gate_enabled and noise_gate_db > -59.0:
        target_gate = 1.0 if db >= noise_gate_db else 0.0
        # Fast attack, gentler release so word endings aren't clipped
        alpha = 0.65 if target_gate > gate_gain_state else 0.22
        next_gate = gate_gain_state + alpha * (target_gate - gate_gain_state)
        if next_gate < 0.01:
            next_gate = 0.0
        if next_gate < 0.999:
            ramp = np.linspace(gate_gain_state, next_gate, num=samples.size, dtype=np.float32)
            samples = samples * ramp

    level = compute_level_normalized(samples)
    return samples, level, next_gate


class JitterBuffer:
    """Thread-safe low-latency PCM jitter buffer with drift trimming and smooth underrun fade."""

    def __init__(self, sample_rate: int = 48000, target_ms: int = 40) -> None:
        self._lock = threading.Lock()
        self._chunks: deque[np.ndarray] = deque()
        self._buffered_samples: int = 0
        self._sample_rate = max(8000, int(sample_rate))
        self._target_ms = max(20, min(160, int(target_ms)))
        self._primed = False
        self._last_sample = 0.0
        self._last_seq: int | None = None

        self.packets_received: int = 0
        self.packets_dropped: int = 0
        self.underruns: int = 0
        self.overflow_trims: int = 0

    def configure(self, *, sample_rate: int | None = None, target_ms: int | None = None) -> None:
        with self._lock:
            if sample_rate is not None and sample_rate > 0:
                self._sample_rate = int(sample_rate)
            if target_ms is not None:
                self._target_ms = max(20, min(160, int(target_ms)))

    def reset(self) -> None:
        with self._lock:
            self._chunks.clear()
            self._buffered_samples = 0
            self._primed = False
            self._last_sample = 0.0
            self._last_seq = None
            self.packets_received = 0
            self.packets_dropped = 0
            self.underruns = 0
            self.overflow_trims = 0

    @property
    def buffered_ms(self) -> float:
        with self._lock:
            return (self._buffered_samples * 1000.0) / float(self._sample_rate)

    def push(self, samples: np.ndarray, seq: int | None = None) -> bool:
        if samples.size == 0:
            return False
        with self._lock:
            if seq is not None:
                if self._last_seq is not None:
                    # Signed 32-bit modular diff handles uint32 wraparound cleanly
                    diff = (seq - self._last_seq) & 0xFFFFFFFF
                    if diff == 0 or diff > 0x80000000:
                        self.packets_dropped += 1
                        return False
                    if diff > 1 and diff < 1000:
                        self.packets_dropped += diff - 1
                self._last_seq = seq

            self.packets_received += 1
            self._chunks.append(samples)
            self._buffered_samples += samples.size

            target_samples = int(self._sample_rate * (self._target_ms / 1000.0))
            max_samples = max(target_samples * 3, int(self._sample_rate * 0.14))

            if not self._primed and self._buffered_samples >= target_samples:
                self._primed = True

            # Trim oldest excess samples if Wi-Fi bursts or clock skew push latency too high
            if self._buffered_samples > max_samples:
                self.overflow_trims += 1
                while self._buffered_samples > target_samples and self._chunks:
                    excess = self._buffered_samples - target_samples
                    head = self._chunks[0]
                    if head.size <= excess:
                        self._chunks.popleft()
                        self._buffered_samples -= head.size
                    else:
                        self._chunks[0] = head[excess:]
                        self._buffered_samples -= excess
                        break
            return True

    def pop(self, frames: int) -> np.ndarray:
        out = np.zeros(frames, dtype=np.float32)
        with self._lock:
            if not self._primed:
                return out

            if self._buffered_samples < frames:
                # Drain whatever remains and smoothly fade out to avoid an audible click
                filled = 0
                while self._chunks and filled < frames:
                    chunk = self._chunks.popleft()
                    take = min(chunk.size, frames - filled)
                    out[filled : filled + take] = chunk[:take]
                    filled += take
                    self._buffered_samples -= chunk.size
                self._buffered_samples = 0
                self.underruns += 1
                if filled > 0:
                    fade_len = min(filled, 64)
                    out[filled - fade_len : filled] *= np.linspace(1.0, 0.0, num=fade_len, dtype=np.float32)
                    self._last_sample = 0.0
                elif abs(self._last_sample) > 1e-4:
                    fade_len = min(frames, 32)
                    out[:fade_len] = np.linspace(self._last_sample, 0.0, num=fade_len, dtype=np.float32)
                    self._last_sample = 0.0
                return out

            filled = 0
            while filled < frames and self._chunks:
                head = self._chunks[0]
                need = frames - filled
                if head.size <= need:
                    out[filled : filled + head.size] = head
                    filled += head.size
                    self._buffered_samples -= head.size
                    self._chunks.popleft()
                else:
                    out[filled:] = head[:need]
                    self._chunks[0] = head[need:]
                    self._buffered_samples -= need
                    filled = frames
            if frames > 0:
                self._last_sample = float(out[-1])
            return out


class VirtualMicEngine:
    """Routes real-time phone/tablet PCM audio into a Windows virtual audio cable (VB-Cable)."""

    def __init__(self, cfg: VirtualMicConfig | None = None) -> None:
        self.cfg = cfg or VirtualMicConfig()
        self._lock = threading.RLock()
        self._dsp_lock = threading.Lock()
        self._stream = None
        self._active = False
        self._muted = False
        self._transport = "udp"
        self._owner_client_id: int | None = None
        self._owner_ip: str | None = None

        self._output_samplerate = self.cfg.sample_rate
        self._output_channels = 2
        self._incoming_samplerate = self.cfg.sample_rate
        self._resampler: StreamingResampler | None = None
        self._selected_device: AudioOutputDevice | None = None
        self._devices: list[AudioOutputDevice] = []
        self._error: str | None = None
        self._gate_state: float = 1.0
        self._level: float = 0.0
        self._last_packet_ts: float = 0.0

        self._jitter = JitterBuffer(
            sample_rate=self.cfg.sample_rate,
            target_ms=self.cfg.jitter_buffer_ms,
        )
        self.refresh_devices()

    def refresh_devices(self) -> list[AudioOutputDevice]:
        with self._lock:
            self._devices = list_output_devices()
            chosen = find_preferred_device(self._devices, self.cfg.device_name)
            self._selected_device = chosen
            return list(self._devices)

    @property
    def is_active(self) -> bool:
        with self._lock:
            return self._active

    @property
    def vb_cable_installed(self) -> bool:
        with self._lock:
            return any(d.is_virtual_cable for d in self._devices)

    def select_device(self, device_name: str) -> bool:
        with self._lock:
            self.cfg.device_name = device_name.strip()
            self._devices = list_output_devices()
            chosen = find_preferred_device(self._devices, self.cfg.device_name)
            self._selected_device = chosen
            was_active = self._active
            incoming_sr = self._incoming_samplerate
            owner = self._owner_client_id
            owner_ip = self._owner_ip
            transport = self._transport
        if was_active:
            self.stop()
            return self.start(
                sample_rate=incoming_sr,
                device_name=device_name,
                transport=transport,
                owner_client_id=owner,
                owner_ip=owner_ip,
            )
        return chosen is not None

    def set_muted(self, muted: bool) -> None:
        with self._lock:
            self._muted = bool(muted)
            if self._muted:
                self._level = 0.0

    def set_gain(self, gain: float) -> None:
        with self._lock:
            self.cfg.gain = max(0.0, min(3.5, float(gain)))

    def set_noise_gate(self, enabled: bool, threshold_db: float | None = None) -> None:
        with self._lock:
            self.cfg.noise_gate_enabled = bool(enabled)
            if threshold_db is not None:
                self.cfg.noise_gate_db = max(-60.0, min(-15.0, float(threshold_db)))

    def set_jitter_buffer_ms(self, ms: int) -> None:
        with self._lock:
            clamped = max(20, min(140, int(ms)))
            self.cfg.jitter_buffer_ms = clamped
            self._jitter.configure(target_ms=clamped)

    def start(
        self,
        *,
        sample_rate: int = 48000,
        device_name: str | None = None,
        transport: str = "udp",
        owner_client_id: int | None = None,
        owner_ip: str | None = None,
    ) -> bool:
        with self._lock:
            if device_name is not None and device_name.strip():
                self.cfg.device_name = device_name.strip()

            self._devices = list_output_devices()
            chosen = find_preferred_device(self._devices, self.cfg.device_name)
            self._selected_device = chosen
            self._incoming_samplerate = max(8000, int(sample_rate or 48000))
            self._transport = transport if transport in ("udp", "ws") else "udp"
            self._owner_client_id = owner_client_id
            self._owner_ip = owner_ip.strip() if owner_ip else None
            self._error = None

            if chosen is None:
                self._error = "未检测到虚拟声卡（请安装 VB-Cable，或在电脑端「无线麦克风」页手动选择输出设备）"
                self._active = False
                return False

            self._close_stream_locked()
            self._jitter.reset()

            try:
                import sounddevice as sd
            except Exception as exc:
                self._error = f"音频输出组件 sounddevice 加载失败: {exc}"
                self._active = False
                return False

            # Prefer the output device's native sample rate and stereo layout (WASAPI shared-mode safe)
            target_sr = chosen.default_samplerate or 48000
            target_channels = 2 if chosen.max_output_channels >= 2 else 1
            blocksize = max(128, int(round(target_sr * 0.01)))  # 10ms callback block

            self._output_samplerate = target_sr
            self._output_channels = target_channels
            self._jitter.configure(sample_rate=target_sr, target_ms=self.cfg.jitter_buffer_ms)

            def audio_callback(outdata: np.ndarray, frames: int, _time_info, _status) -> None:
                mono = self._jitter.pop(frames)
                if outdata.shape[1] == 1:
                    outdata[:, 0] = mono
                else:
                    outdata[:, 0] = mono
                    outdata[:, 1] = mono

            open_attempts = [
                (chosen.id, target_sr, target_channels),
                (chosen.id, 48000, target_channels),
                (chosen.id, 44100, target_channels),
                (chosen.id, target_sr, 1),
            ]
            last_exc: Exception | None = None
            for dev_id, sr, ch in open_attempts:
                try:
                    self._output_samplerate = sr
                    self._output_channels = ch
                    self._resampler = StreamingResampler(self._incoming_samplerate, sr)
                    self._jitter.configure(sample_rate=sr, target_ms=self.cfg.jitter_buffer_ms)
                    stream = sd.OutputStream(
                        device=dev_id,
                        samplerate=sr,
                        channels=ch,
                        dtype="float32",
                        blocksize=max(128, int(round(sr * 0.01))),
                        latency="low",
                        callback=audio_callback,
                    )
                    stream.start()
                    self._stream = stream
                    self._active = True
                    self._last_packet_ts = time.monotonic()
                    logger.info(
                        "无线麦克风已启动 -> 设备: %s (%s, %dHz, %dch, 缓冲 %dms)",
                        chosen.name,
                        chosen.hostapi,
                        sr,
                        ch,
                        self.cfg.jitter_buffer_ms,
                    )
                    return True
                except Exception as exc:
                    last_exc = exc

            self._error = f"无法打开音频设备 {chosen.name}: {last_exc}"
            logger.warning("打开虚拟麦克风输出设备失败: %s", self._error)
            self._active = False
            return False

    def stop(self, *, only_if_owner: int | None = None) -> None:
        with self._lock:
            if only_if_owner is not None and self._owner_client_id != only_if_owner:
                return
            self._close_stream_locked()
            self._active = False
            self._owner_client_id = None
            self._owner_ip = None
            self._resampler = None
            self._level = 0.0
            self._jitter.reset()

    def _close_stream_locked(self) -> None:
        if self._stream is not None:
            try:
                self._stream.stop()
            except Exception:
                pass
            try:
                self._stream.close()
            except Exception:
                pass
            self._stream = None
        self._resampler = None

    def push_pcm16(
        self,
        pcm16_bytes: bytes,
        sample_rate: int = 48000,
        seq: int | None = None,
        source_ip: str | None = None,
    ) -> None:
        with self._lock:
            if not self._active:
                return
            if self._owner_ip and source_ip and source_ip != self._owner_ip:
                return
            dst_rate = self._output_samplerate
            muted = self._muted
            gain = self.cfg.gain
            ng_enabled = self.cfg.noise_gate_enabled
            ng_db = self.cfg.noise_gate_db
            gate_state = self._gate_state
            resampler = self._resampler

        with self._dsp_lock:
            samples, level, next_gate = process_pcm16_frame(
                pcm16_bytes,
                src_rate=sample_rate or 48000,
                dst_rate=dst_rate,
                muted=muted,
                gain=gain,
                noise_gate_enabled=ng_enabled,
                noise_gate_db=ng_db,
                gate_gain_state=gate_state,
                resampler=resampler,
            )
        if samples.size == 0:
            return

        accepted = self._jitter.push(samples, seq=seq)
        if accepted:
            with self._lock:
                self._gate_state = next_gate
                self._level = level
                self._last_packet_ts = time.monotonic()

    def get_status(self, include_devices: bool = False) -> dict:
        with self._lock:
            # Decay VU level smoothly to 0 if no packets arrived recently
            level = self._level
            if not self._active or self._muted or (time.monotonic() - self._last_packet_ts) > 0.35:
                level = 0.0
            dev = self._selected_device
            payload = {
                "active": self._active,
                "muted": self._muted,
                "transport": self._transport,
                "vb_cable_installed": any(d.is_virtual_cable for d in self._devices),
                "device_name": dev.name if dev else "",
                "device_hostapi": dev.hostapi if dev else "",
                "device_is_virtual_cable": dev.is_virtual_cable if dev else False,
                "sample_rate": self._output_samplerate,
                "gain": round(self.cfg.gain, 2),
                "noise_gate_enabled": self.cfg.noise_gate_enabled,
                "noise_gate_db": round(self.cfg.noise_gate_db, 1),
                "jitter_buffer_ms": self.cfg.jitter_buffer_ms,
                "level": round(level, 3),
                "buffer_ms": round(self._jitter.buffered_ms, 1),
                "packets_received": self._jitter.packets_received,
                "packets_dropped": self._jitter.packets_dropped,
                "underruns": self._jitter.underruns,
                "error": self._error,
            }
            if include_devices:
                payload["devices"] = [d.to_dict() for d in self._devices]
            return payload
