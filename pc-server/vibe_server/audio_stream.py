from __future__ import annotations

import logging
import socket
import threading
import time
from dataclasses import dataclass
from typing import Callable

import numpy as np

from .config import WirelessSpeakerConfig
from .protocol import encode_udp_speaker_packet
from .virtual_mic import compute_level_normalized

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class LoopbackDevice:
    id: int
    name: str
    default_samplerate: int
    max_input_channels: int
    is_default: bool = False

    def to_dict(self) -> dict:
        return {
            "id": self.id,
            "name": self.name,
            "default_samplerate": self.default_samplerate,
            "max_input_channels": self.max_input_channels,
            "is_default": self.is_default,
        }


def list_loopback_devices() -> list[LoopbackDevice]:
    """Enumerate Windows WASAPI loopback devices via PyAudioWPatch (default output first)."""
    try:
        import pyaudiowpatch as pyaudio
    except Exception as exc:
        logger.debug("pyaudiowpatch 不可用，无法枚举 WASAPI Loopback 设备: %s", exc)
        return []

    pa = None
    try:
        pa = pyaudio.PyAudio()
        default_out_name = ""
        try:
            wasapi_info = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
            default_out_idx = int(wasapi_info.get("defaultOutputDevice", -1))
            if default_out_idx >= 0:
                default_out = pa.get_device_info_by_index(default_out_idx)
                default_out_name = str(default_out.get("name", "")).strip()
        except Exception:
            pass

        devices: list[LoopbackDevice] = []
        for dev in pa.get_loopback_device_info_generator():
            name = str(dev.get("name", "")).strip()
            if not name:
                continue
            sr = int(round(float(dev.get("defaultSampleRate", 48000.0) or 48000.0)))
            ch = int(dev.get("maxInputChannels", 2) or 2)
            is_def = bool(default_out_name and default_out_name.lower() in name.lower())
            devices.append(
                LoopbackDevice(
                    id=int(dev["index"]),
                    name=name,
                    default_samplerate=sr if sr > 0 else 48000,
                    max_input_channels=max(1, ch),
                    is_default=is_def,
                )
            )
        devices.sort(key=lambda d: (0 if d.is_default else 1, d.name.lower()))
        return devices
    except Exception as exc:
        logger.warning("枚举 WASAPI Loopback 设备失败: %s", exc)
        return []
    finally:
        if pa is not None:
            try:
                pa.terminate()
            except Exception:
                pass


def find_preferred_loopback_device(
    devices: list[LoopbackDevice],
    saved_name: str = "",
) -> LoopbackDevice | None:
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
        if dev.is_default:
            return dev
    return devices[0]


def process_loopback_pcm16(
    raw_pcm16: bytes,
    *,
    in_channels: int,
    out_channels: int,
    volume: float = 1.0,
    muted: bool = False,
) -> tuple[bytes, float]:
    """
    Convert captured WASAPI loopback PCM16 frames to mono or stereo PCM16 with
    software volume, per-sample knee soft-limiter, and perceptual VU level.
    """
    in_ch = max(1, int(in_channels))
    out_ch = 2 if out_channels >= 2 else 1
    frame_bytes = in_ch * 2
    usable = len(raw_pcm16) - (len(raw_pcm16) % frame_bytes)
    if usable <= 0:
        return b"", 0.0

    samples = np.frombuffer(raw_pcm16[:usable], dtype="<i2").astype(np.float32) / 32768.0
    if in_ch > 1:
        frames = samples.reshape(-1, in_ch)
        if out_ch == 1:
            samples = np.mean(frames[:, : min(in_ch, 2)], axis=1, dtype=np.float32)
        else:
            # Take front L/R channels for stereo output
            samples = frames[:, :2].copy()
    else:
        if out_ch == 2:
            samples = np.column_stack((samples, samples))

    if muted:
        return np.zeros(samples.size, dtype="<i2").tobytes(), 0.0

    clamped_vol = max(0.0, min(2.5, float(volume)))
    if clamped_vol != 1.0:
        samples = samples * clamped_vol

    flat = samples.reshape(-1)
    if flat.size > 0:
        over = np.abs(flat) > 0.92
        if over.any():
            mag = np.abs(flat[over])
            flat[over] = np.sign(flat[over]) * (
                0.92 + 0.08 * np.tanh((mag - 0.92) / 0.08)
            )

    level = compute_level_normalized(flat)
    out_i16 = np.clip(flat * 32767.0, -32768.0, 32767.0).astype("<i2")
    return out_i16.tobytes(), level


class SystemAudioStreamer:
    """Captures Windows system output via WASAPI loopback and streams PCM16 to phone/tablet speaker."""

    def __init__(self, cfg: WirelessSpeakerConfig | None = None) -> None:
        self.cfg = cfg or WirelessSpeakerConfig()
        self._lock = threading.RLock()
        self._pa = None
        self._stream = None
        self._udp_sock: socket.socket | None = None
        self._active = False
        self._muted = False
        self._transport = "udp"
        self._owner_client_id: int | None = None
        self._owner_ip: str | None = None
        self._udp_target: tuple[str, int] | None = None
        self._ws_sender: Callable[[bytes], None] | None = None

        self._devices: list[LoopbackDevice] = []
        self._selected_device: LoopbackDevice | None = None
        self._capture_samplerate: int = 48000
        self._capture_channels: int = 2
        self._out_channels: int = 2 if self.cfg.channels >= 2 else 1
        self._seq: int = 0
        self._packets_sent: int = 0
        self._level: float = 0.0
        self._last_audio_ts: float = 0.0
        self._error: str | None = None

        self.refresh_devices()

    @property
    def is_active(self) -> bool:
        with self._lock:
            return self._active

    @property
    def loopback_available(self) -> bool:
        with self._lock:
            return len(self._devices) > 0

    def refresh_devices(self) -> list[LoopbackDevice]:
        with self._lock:
            self._devices = list_loopback_devices()
            self._selected_device = find_preferred_loopback_device(self._devices, self.cfg.device_name)
            return list(self._devices)

    def select_device(self, device_name: str) -> bool:
        with self._lock:
            self.cfg.device_name = device_name.strip()
            self._devices = list_loopback_devices()
            chosen = find_preferred_loopback_device(self._devices, self.cfg.device_name)
            self._selected_device = chosen
            was_active = self._active
            transport = self._transport
            owner = self._owner_client_id
            owner_ip = self._owner_ip
            udp_target = self._udp_target
            ws_sender = self._ws_sender
            channels = self._out_channels
        if was_active:
            self.stop()
            return self.start(
                device_name=device_name,
                transport=transport,
                channels=channels,
                owner_client_id=owner,
                owner_ip=owner_ip,
                udp_target=udp_target,
                ws_sender=ws_sender,
            )
        return chosen is not None

    def set_muted(self, muted: bool) -> None:
        with self._lock:
            self._muted = bool(muted)
            if self._muted:
                self._level = 0.0

    def set_volume(self, volume: float) -> None:
        with self._lock:
            self.cfg.volume = max(0.0, min(2.0, float(volume)))

    def set_channels(self, channels: int) -> None:
        with self._lock:
            self.cfg.channels = 2 if int(channels) >= 2 else 1
            self._out_channels = self.cfg.channels

    def update_udp_target(self, addr: tuple[str, int]) -> None:
        """Called when UDP SREG|<token> arrives so we lock onto the phone's exact source IP:port."""
        with self._lock:
            if not self._active or self._transport != "udp":
                return
            if self._owner_ip and addr[0] != self._owner_ip:
                return
            self._udp_target = addr
            logger.info("无线音响 UDP 目标端口已绑定: %s:%d", addr[0], addr[1])

    def start(
        self,
        *,
        device_name: str | None = None,
        transport: str = "udp",
        channels: int | None = None,
        owner_client_id: int | None = None,
        owner_ip: str | None = None,
        udp_target: tuple[str, int] | None = None,
        ws_sender: Callable[[bytes], None] | None = None,
    ) -> bool:
        with self._lock:
            if device_name is not None and device_name.strip():
                self.cfg.device_name = device_name.strip()
            if channels is not None:
                self.cfg.channels = 2 if int(channels) >= 2 else 1

            self._devices = list_loopback_devices()
            chosen = find_preferred_loopback_device(self._devices, self.cfg.device_name)
            self._selected_device = chosen
            self._transport = transport if transport in ("udp", "ws") else "udp"
            self._owner_client_id = owner_client_id
            self._owner_ip = owner_ip.strip() if owner_ip else None
            self._udp_target = udp_target
            self._ws_sender = ws_sender
            self._out_channels = 2 if self.cfg.channels >= 2 else 1
            self._error = None

            if chosen is None:
                self._error = "未检测到 Windows 系统音频回采设备（WASAPI Loopback 不可用）"
                self._active = False
                return False

            self._close_stream_locked()

            try:
                import pyaudiowpatch as pyaudio
            except Exception as exc:
                self._error = f"系统音频采集组件 pyaudiowpatch 加载失败: {exc}"
                self._active = False
                return False

            sr = chosen.default_samplerate or 48000
            in_ch = max(1, chosen.max_input_channels)
            # 5ms @ 48kHz stereo = 960 bytes (fits single UDP MTU); 20ms for WS
            frames_per_buf = max(128, int(round(sr * (0.005 if self._transport == "udp" else 0.020))))

            self._capture_samplerate = sr
            self._capture_channels = in_ch
            self._seq = 0
            self._packets_sent = 0
            self._level = 0.0

            if self._transport == "udp":
                self._udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)

            def _callback(in_data, _frame_count, _time_info, _status):
                self._handle_captured_block(in_data)
                return (None, pyaudio.paContinue)

            try:
                pa = pyaudio.PyAudio()
                stream = pa.open(
                    format=pyaudio.paInt16,
                    channels=in_ch,
                    rate=sr,
                    input=True,
                    input_device_index=chosen.id,
                    frames_per_buffer=frames_per_buf,
                    stream_callback=_callback,
                )
                stream.start_stream()
                self._pa = pa
                self._stream = stream
                self._active = True
                logger.info(
                    "无线音响已启动 (%s) <- %s (%dHz, %dch->%dch)",
                    self._transport.upper(),
                    chosen.name,
                    sr,
                    in_ch,
                    self._out_channels,
                )
                return True
            except Exception as exc:
                self._close_stream_locked()
                self._error = f"无法采集系统音频 {chosen.name}: {exc}"
                logger.warning("启动无线音响失败: %s", self._error)
                self._active = False
                return False

    def _handle_captured_block(self, raw_pcm16: bytes) -> None:
        with self._lock:
            if not self._active:
                return
            in_ch = self._capture_channels
            out_ch = self._out_channels
            sr = self._capture_samplerate
            volume = self.cfg.volume
            muted = self._muted
            transport = self._transport
            udp_sock = self._udp_sock
            udp_target = self._udp_target
            ws_sender = self._ws_sender

        pcm_out, level = process_loopback_pcm16(
            raw_pcm16,
            in_channels=in_ch,
            out_channels=out_ch,
            volume=volume,
            muted=muted,
        )
        if not pcm_out:
            return

        # Split large WASAPI callback blocks (Windows sometimes hands 10~20ms batches) into MTU-safe chunks
        max_payload_bytes = 960 if transport == "udp" else 3840
        align = out_ch * 2
        max_payload_bytes = max(align, (max_payload_bytes // align) * align)

        offset = 0
        total = len(pcm_out)
        while offset < total:
            chunk = pcm_out[offset : offset + max_payload_bytes]
            offset += max_payload_bytes
            with self._lock:
                self._seq = (self._seq + 1) & 0xFFFFFFFF
                seq = self._seq
                self._packets_sent += 1
                self._level = level
                self._last_audio_ts = time.monotonic()

            packet = encode_udp_speaker_packet(out_ch, seq, sr, chunk)
            if transport == "udp":
                if udp_sock is not None and udp_target is not None:
                    try:
                        udp_sock.sendto(packet, udp_target)
                    except OSError:
                        pass
            elif ws_sender is not None:
                ws_sender(packet)

    def stop(self, *, only_if_owner: int | None = None) -> None:
        with self._lock:
            if only_if_owner is not None and self._owner_client_id != only_if_owner:
                return
            self._close_stream_locked()
            self._active = False
            self._owner_client_id = None
            self._owner_ip = None
            self._udp_target = None
            self._ws_sender = None
            self._level = 0.0

    def _close_stream_locked(self) -> None:
        if self._stream is not None:
            try:
                self._stream.stop_stream()
            except Exception:
                pass
            try:
                self._stream.close()
            except Exception:
                pass
            self._stream = None
        if self._pa is not None:
            try:
                self._pa.terminate()
            except Exception:
                pass
            self._pa = None
        if self._udp_sock is not None:
            try:
                self._udp_sock.close()
            except Exception:
                pass
            self._udp_sock = None

    def get_status(self, include_devices: bool = False) -> dict:
        with self._lock:
            level = self._level
            if not self._active or self._muted or (time.monotonic() - self._last_audio_ts) > 0.35:
                level = 0.0
            dev = self._selected_device
            payload = {
                "active": self._active,
                "muted": self._muted,
                "transport": self._transport,
                "loopback_available": len(self._devices) > 0,
                "device_name": dev.name if dev else "",
                "sample_rate": self._capture_samplerate,
                "channels": self._out_channels,
                "volume": round(self.cfg.volume, 2),
                "level": round(level, 3),
                "packets_sent": self._packets_sent,
                "error": self._error,
            }
            if include_devices:
                payload["devices"] = [d.to_dict() for d in self._devices]
            return payload
