from __future__ import annotations

import atexit
import logging
import queue
import socket
import threading
import time
from dataclasses import dataclass
from typing import Callable

import numpy as np

from .config import WirelessSpeakerConfig
from .protocol import encode_udp_speaker_packet
from .virtual_mic import StreamingResampler, compute_level_normalized
from .win_audio import (
    RenderEndpoint,
    find_render_endpoint_by_name,
    get_default_render_endpoint,
    normalize_endpoint_name,
    set_default_render_endpoint,
)

logger = logging.getLogger(__name__)

TARGET_SPEAKER_SAMPLE_RATE = 48000
SILENCE_LEVEL_THRESHOLD = 0.004
SILENCE_ENTER_BLOCKS = 12
SILENCE_KEEPALIVE_SEC = 0.20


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


def devices_share_same_endpoint(mic_device_name: str, speaker_loopback_name: str) -> bool:
    """Return True if a virtual mic output device and a loopback capture device refer to the same endpoint."""
    a = normalize_endpoint_name(mic_device_name)
    b = normalize_endpoint_name(speaker_loopback_name)
    if not a or not b:
        return False
    return a == b or a in b or b in a


def list_loopback_devices() -> list[LoopbackDevice]:
    """Enumerate Windows WASAPI loopback devices via PyAudioWPatch (matching default by exact index)."""
    try:
        import pyaudiowpatch as pyaudio
    except Exception as exc:
        logger.debug("pyaudiowpatch 不可用，无法枚举 WASAPI Loopback 设备: %s", exc)
        return []

    pa = None
    try:
        pa = pyaudio.PyAudio()
        default_loopback_idx = -1
        default_out_name = ""
        try:
            default_lb = pa.get_default_wasapi_loopback()
            default_loopback_idx = int(default_lb.get("index", -1))
        except Exception:
            try:
                wasapi_info = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
                default_out_idx = int(wasapi_info.get("defaultOutputDevice", -1))
                if default_out_idx >= 0:
                    default_out = pa.get_device_info_by_index(default_out_idx)
                    default_out_name = normalize_endpoint_name(str(default_out.get("name", "")))
            except Exception:
                pass

        devices: list[LoopbackDevice] = []
        for dev in pa.get_loopback_device_info_generator():
            name = str(dev.get("name", "")).strip()
            if not name:
                continue
            idx = int(dev["index"])
            sr = int(round(float(dev.get("defaultSampleRate", 48000.0) or 48000.0)))
            ch = int(dev.get("maxInputChannels", 2) or 2)
            if default_loopback_idx >= 0:
                is_def = idx == default_loopback_idx
            else:
                is_def = bool(default_out_name and default_out_name == normalize_endpoint_name(name))
            devices.append(
                LoopbackDevice(
                    id=idx,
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
    exclude_device_name: str = "",
) -> LoopbackDevice | None:
    if not devices:
        return None
    if saved_name:
        target = normalize_endpoint_name(saved_name)
        for dev in devices:
            if normalize_endpoint_name(dev.name) == target:
                return dev
        for dev in devices:
            if target in normalize_endpoint_name(dev.name):
                return dev

    candidates = [
        d for d in devices
        if not (exclude_device_name and devices_share_same_endpoint(exclude_device_name, d.name))
    ]
    pool = candidates if candidates else devices
    for dev in pool:
        if dev.is_default:
            return dev
    return pool[0]


def process_loopback_pcm16(
    raw_pcm16: bytes,
    *,
    in_channels: int,
    out_channels: int,
    volume: float = 1.0,
    muted: bool = False,
    src_rate: int = TARGET_SPEAKER_SAMPLE_RATE,
    dst_rate: int = TARGET_SPEAKER_SAMPLE_RATE,
    resamplers: list[StreamingResampler] | None = None,
) -> tuple[bytes, float]:
    """
    Convert captured WASAPI loopback PCM16 frames to mono or stereo PCM16 at dst_rate
    (using stateful per-channel StreamingResampler when src_rate != dst_rate), with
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
            mono = np.mean(frames[:, : min(in_ch, 2)], axis=1, dtype=np.float32)
            ch_arrays = [mono]
        else:
            ch_arrays = [frames[:, 0].copy(), frames[:, 1].copy()]
    else:
        if out_ch == 2:
            ch_arrays = [samples.copy(), samples.copy()]
        else:
            ch_arrays = [samples.copy()]

    if src_rate != dst_rate:
        resampled: list[np.ndarray] = []
        for idx, ch_buf in enumerate(ch_arrays):
            if resamplers is not None and idx < len(resamplers):
                r = resamplers[idx]
                if r.src_rate != src_rate or r.dst_rate != dst_rate:
                    r.reset(src_rate, dst_rate)
                resampled.append(r.process(ch_buf))
            else:
                resampled.append(StreamingResampler(src_rate, dst_rate).process(ch_buf))
        min_len = min((arr.size for arr in resampled), default=0)
        if min_len <= 0:
            return b"", 0.0
        ch_arrays = [arr[:min_len] for arr in resampled]

    if out_ch == 2:
        interleaved = np.empty(ch_arrays[0].size * 2, dtype=np.float32)
        interleaved[0::2] = ch_arrays[0]
        interleaved[1::2] = ch_arrays[1]
    else:
        interleaved = ch_arrays[0]

    if muted:
        return np.zeros(interleaved.size, dtype="<i2").tobytes(), 0.0

    clamped_vol = max(0.0, min(2.5, float(volume)))
    if clamped_vol != 1.0:
        interleaved = interleaved * clamped_vol

    if interleaved.size > 0:
        over = np.abs(interleaved) > 0.92
        if over.any():
            mag = np.abs(interleaved[over])
            interleaved[over] = np.sign(interleaved[over]) * (
                0.92 + 0.08 * np.tanh((mag - 0.92) / 0.08)
            )

    level = compute_level_normalized(interleaved)
    out_i16 = np.clip(interleaved * 32767.0, -32768.0, 32767.0).astype("<i2")
    return out_i16.tobytes(), level


class SystemAudioStreamer:
    """
    Captures Windows system output via WASAPI loopback in a lock-free callback,
    processes & resamples to 48kHz on a dedicated worker thread, suppresses silence
    to save Wi-Fi/battery, and optionally auto-switches/restores Windows default output.
    """

    def __init__(self, cfg: WirelessSpeakerConfig | None = None) -> None:
        self.cfg = cfg or WirelessSpeakerConfig()
        self._lock = threading.RLock()
        self._pa = None
        self._stream = None
        self._udp_sock: socket.socket | None = None
        self._capture_queue: queue.Queue[bytes | None] = queue.Queue(maxsize=48)
        self._worker_thread: threading.Thread | None = None
        self._stop_event = threading.Event()

        self._active = False
        self._muted = False
        self._transport = "udp"
        self._owner_client_id: int | None = None
        self._udp_target: tuple[str, int] | None = None
        self._ws_sender: Callable[[bytes], None] | None = None

        self._devices: list[LoopbackDevice] = []
        self._selected_device: LoopbackDevice | None = None
        self._capture_samplerate: int = TARGET_SPEAKER_SAMPLE_RATE
        self._output_samplerate: int = TARGET_SPEAKER_SAMPLE_RATE
        self._capture_channels: int = 2
        self._out_channels: int = 2 if self.cfg.channels >= 2 else 1
        self._resamplers: list[StreamingResampler] = []

        self._seq: int = 0
        self._packets_sent: int = 0
        self._level: float = 0.0
        self._started_ts: float = 0.0
        self._last_audio_ts: float = 0.0
        self._last_signal_ts: float = 0.0
        self._silent_blocks: int = 0
        self._last_keepalive_ts: float = 0.0
        self._saved_default_endpoint: RenderEndpoint | None = None
        self._switched_default_output: bool = False
        self._error: str | None = None

        self.refresh_devices()
        atexit.register(self._restore_default_output_safe)

    @property
    def is_active(self) -> bool:
        with self._lock:
            return self._active

    @property
    def loopback_available(self) -> bool:
        with self._lock:
            return len(self._devices) > 0

    def refresh_devices(self, exclude_device_name: str = "") -> list[LoopbackDevice]:
        with self._lock:
            self._devices = list_loopback_devices()
            self._selected_device = find_preferred_loopback_device(
                self._devices, self.cfg.device_name, exclude_device_name=exclude_device_name
            )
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
            new_ch = 2 if int(channels) >= 2 else 1
            self.cfg.channels = new_ch
            self._out_channels = new_ch
            self._resamplers = [
                StreamingResampler(self._capture_samplerate, self._output_samplerate)
                for _ in range(new_ch)
            ]

    def set_auto_switch_default_output(self, enabled: bool) -> None:
        with self._lock:
            self.cfg.auto_switch_default_output = bool(enabled)

    def set_follow_windows_default_output(self, enabled: bool) -> None:
        with self._lock:
            self.cfg.follow_windows_default_output = bool(enabled)

    def update_udp_target(self, addr: tuple[str, int]) -> None:
        """Accept SREG|<token> (token already verified in udp_server) even if phone IP changed."""
        with self._lock:
            if not self._active or self._transport != "udp":
                return
            if self._udp_target != addr:
                self._udp_target = addr
                logger.info("无线音响 UDP 目标已更新: %s:%d", addr[0], addr[1])

    def _maybe_switch_default_output_locked(self, target_loopback_name: str) -> None:
        if not self.cfg.auto_switch_default_output:
            return
        if self._saved_default_endpoint is not None:
            return
        try:
            current = get_default_render_endpoint()
            target = find_render_endpoint_by_name(target_loopback_name)
            if current is None or target is None:
                return
            if current.device_id == target.device_id:
                return
            if set_default_render_endpoint(target.device_id):
                self._saved_default_endpoint = current
                self._switched_default_output = True
                logger.info(
                    "已自动切换 Windows 默认播放设备: %s -> %s",
                    current.friendly_name,
                    target.friendly_name,
                )
        except Exception as exc:
            logger.debug("自动切换默认播放设备失败: %s", exc)

    def _restore_default_output_safe(self) -> None:
        with self._lock:
            saved = self._saved_default_endpoint
            self._saved_default_endpoint = None
            self._switched_default_output = False
        if saved is not None:
            try:
                if set_default_render_endpoint(saved.device_id):
                    logger.info("已自动还原 Windows 默认播放设备: %s", saved.friendly_name)
            except Exception as exc:
                logger.debug("还原 Windows 默认播放设备失败: %s", exc)

    def start(
        self,
        *,
        device_name: str | None = None,
        transport: str = "udp",
        channels: int | None = None,
        owner_client_id: int | None = None,
        owner_ip: str | None = None,  # kept for backwards compatibility
        udp_target: tuple[str, int] | None = None,
        ws_sender: Callable[[bytes], None] | None = None,
        exclude_device_name: str = "",
    ) -> bool:
        del owner_ip
        with self._lock:
            if device_name is not None and device_name.strip():
                self.cfg.device_name = device_name.strip()
            if channels is not None:
                self.cfg.channels = 2 if int(channels) >= 2 else 1

            self._devices = list_loopback_devices()
            chosen = find_preferred_loopback_device(
                self._devices,
                self.cfg.device_name,
                exclude_device_name=exclude_device_name,
            )
            self._selected_device = chosen
            self._transport = transport if transport in ("udp", "ws") else "udp"
            self._owner_client_id = owner_client_id
            self._udp_target = udp_target
            self._ws_sender = ws_sender
            self._out_channels = 2 if self.cfg.channels >= 2 else 1
            self._error = None

            if chosen is None:
                self._error = "未检测到 Windows 系统音频回采设备（WASAPI Loopback 不可用）"
                self._active = False
                return False

            # Interlock safety check: never capture the same device that virtual mic is writing into
            if exclude_device_name and devices_share_same_endpoint(exclude_device_name, chosen.name):
                self._error = (
                    f"冲突拦截：音响回采设备「{chosen.name}」与麦克风输出设备相同，"
                    "同时开启会导致自采自播回声/啸叫。请切换不同声源或安装第二条虚拟声卡。"
                )
                self._active = False
                return False

            self._close_stream_locked()

            try:
                import pyaudiowpatch as pyaudio
            except Exception as exc:
                self._error = f"系统音频采集组件 pyaudiowpatch 加载失败: {exc}"
                self._active = False
                return False

            # Switch Windows default output to the chosen loopback endpoint before opening stream
            self._maybe_switch_default_output_locked(chosen.name)

            sr = chosen.default_samplerate or TARGET_SPEAKER_SAMPLE_RATE
            in_ch = max(1, chosen.max_input_channels)
            out_sr = TARGET_SPEAKER_SAMPLE_RATE
            # ~10ms capture block (split to 1400B MTU-safe UDP frames = ~137 pps instead of 200 pps)
            frames_per_buf = max(240, int(round(sr * (0.010 if self._transport == "udp" else 0.020))))

            self._capture_samplerate = sr
            self._output_samplerate = out_sr
            self._capture_channels = in_ch
            self._resamplers = [StreamingResampler(sr, out_sr) for _ in range(self._out_channels)]
            self._seq = 0
            self._packets_sent = 0
            self._level = 0.0
            self._silent_blocks = 0
            self._started_ts = time.monotonic()
            self._last_audio_ts = 0.0
            self._last_signal_ts = 0.0
            self._last_keepalive_ts = 0.0
            self._stop_event.clear()

            # Drain any stale items from previous session
            while not self._capture_queue.empty():
                try:
                    self._capture_queue.get_nowait()
                except queue.Empty:
                    break

            if self._transport == "udp":
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                try:
                    sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 262144)
                except OSError:
                    pass
                self._udp_sock = sock

            # Real-time PortAudio callback: ONLY enqueue raw bytes (zero NumPy / zero locks / zero socket I/O)
            cap_queue = self._capture_queue

            def _callback(in_data, _frame_count, _time_info, _status):
                try:
                    cap_queue.put_nowait(bytes(in_data))
                except queue.Full:
                    try:
                        cap_queue.get_nowait()
                    except queue.Empty:
                        pass
                    try:
                        cap_queue.put_nowait(bytes(in_data))
                    except queue.Full:
                        pass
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
                self._worker_thread = threading.Thread(
                    target=self._worker_loop,
                    name="vibe-speaker-worker",
                    daemon=True,
                )
                self._worker_thread.start()
                logger.info(
                    "无线音响已启动 (%s) <- %s (%dHz->%dHz, %dch->%dch)",
                    self._transport.upper(),
                    chosen.name,
                    sr,
                    out_sr,
                    in_ch,
                    self._out_channels,
                )
                return True
            except Exception as exc:
                self._close_stream_locked()
                self._restore_default_output_safe()
                self._error = f"无法采集系统音频 {chosen.name}: {exc}"
                logger.warning("启动无线音响失败: %s", self._error)
                self._active = False
                return False

    def _worker_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                raw_block = self._capture_queue.get(timeout=0.1)
            except queue.Empty:
                continue
            if raw_block is None:
                break
            self._handle_captured_block(raw_block)

    def _handle_captured_block(self, raw_pcm16: bytes) -> None:
        with self._lock:
            if not self._active:
                return
            in_ch = self._capture_channels
            out_ch = self._out_channels
            src_sr = self._capture_samplerate
            dst_sr = self._output_samplerate
            volume = self.cfg.volume
            muted = self._muted
            transport = self._transport
            udp_sock = self._udp_sock
            udp_target = self._udp_target
            ws_sender = self._ws_sender
            resamplers = self._resamplers

        pcm_out, level = process_loopback_pcm16(
            raw_pcm16,
            in_channels=in_ch,
            out_channels=out_ch,
            volume=volume,
            muted=muted,
            src_rate=src_sr,
            dst_rate=dst_sr,
            resamplers=resamplers,
        )
        if not pcm_out:
            return

        now = time.monotonic()
        is_silent = muted or (level < SILENCE_LEVEL_THRESHOLD)
        if is_silent:
            self._silent_blocks += 1
            if self._silent_blocks > SILENCE_ENTER_BLOCKS:
                with self._lock:
                    self._level = 0.0
                if (now - self._last_keepalive_ts) < SILENCE_KEEPALIVE_SEC:
                    return
                self._last_keepalive_ts = now
                # Send a single minimal 5ms silent heartbeat chunk to keep UDP NAT warm
                align = out_ch * 2
                hb_len = min(len(pcm_out), max(align, (960 // align) * align))
                pcm_out = b"\x00" * hb_len
        else:
            self._silent_blocks = 0
            self._last_signal_ts = now

        # Split WASAPI blocks into MTU-safe chunks (1400B UDP = ~137 pps; 3840B WS = 50 pps)
        max_payload_bytes = 1400 if transport == "udp" else 3840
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
                self._level = 0.0 if is_silent else level
                self._last_audio_ts = now

            packet = encode_udp_speaker_packet(out_ch, seq, dst_sr, chunk)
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
            self._udp_target = None
            self._ws_sender = None
            self._level = 0.0
            self._resamplers = []
        self._restore_default_output_safe()

    def _close_stream_locked(self) -> None:
        self._stop_event.set()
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
        try:
            self._capture_queue.put_nowait(None)
        except queue.Full:
            pass
        worker = self._worker_thread
        self._worker_thread = None
        if worker is not None and worker is not threading.current_thread():
            worker.join(timeout=0.5)
        if self._udp_sock is not None:
            try:
                self._udp_sock.close()
            except Exception:
                pass
            self._udp_sock = None

    def get_status(self, include_devices: bool = False) -> dict:
        with self._lock:
            now = time.monotonic()
            level = self._level
            if not self._active or self._muted or (now - self._last_audio_ts) > 0.35:
                level = 0.0
            has_signal = bool(self._active and (now - self._last_signal_ts) <= 3.0 and self._last_signal_ts > 0.0)
            no_signal_warning = bool(
                self._active
                and not self._muted
                and not has_signal
                and (now - self._started_ts) >= 3.0
            )
            dev = self._selected_device
            payload = {
                "active": self._active,
                "muted": self._muted,
                "transport": self._transport,
                "loopback_available": len(self._devices) > 0,
                "device_name": dev.name if dev else "",
                "sample_rate": self._output_samplerate,
                "capture_sample_rate": self._capture_samplerate,
                "channels": self._out_channels,
                "volume": round(self.cfg.volume, 2),
                "level": round(level, 3),
                "packets_sent": self._packets_sent,
                "has_signal": has_signal,
                "no_signal_warning": no_signal_warning,
                "auto_switch_default_output": self.cfg.auto_switch_default_output,
                "follow_windows_default_output": self.cfg.follow_windows_default_output,
                "switched_default_output": self._switched_default_output,
                "error": self._error,
            }
            if include_devices:
                payload["devices"] = [d.to_dict() for d in self._devices]
            return payload
