from __future__ import annotations

import atexit
import logging
import queue
import socket
import threading
import time
from dataclasses import dataclass, field
from typing import Callable

import numpy as np

from .config import WirelessSpeakerConfig
from .protocol import encode_udp_speaker_packet
from .virtual_mic import StreamingResampler, compute_level_normalized
from .win_audio import (
    ROLE_CONSOLE,
    ROLE_MULTIMEDIA,
    RenderEndpoint,
    find_render_endpoint_by_name,
    get_default_render_endpoints_by_role,
    normalize_endpoint_name,
    restore_default_render_endpoints,
    set_default_render_endpoint,
)

logger = logging.getLogger(__name__)

TARGET_SPEAKER_SAMPLE_RATE = 48000
UDP_FIXED_FRAME_MS = 5  # 48kHz stereo 5ms = 960 bytes (exact uniform frame, fits single MTU)
WS_FIXED_FRAME_MS = 20  # 48kHz stereo 20ms = 3840 bytes (50 pps)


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
        d
        for d in devices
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
    Convert captured WASAPI loopback PCM16 frames to mono or stereo PCM16 at dst_rate.
    Properly downmixes 5.1/7.1 surround (preserving center dialogue & surrounds!), applies
    stateful per-channel StreamingResampler, volume, and per-sample knee soft-limiting.
    """
    in_ch = max(1, int(in_channels))
    out_ch = 2 if out_channels >= 2 else 1
    frame_bytes = in_ch * 2
    usable = len(raw_pcm16) - (len(raw_pcm16) % frame_bytes)
    if usable <= 0:
        return b"", 0.0

    samples = np.frombuffer(raw_pcm16[:usable], dtype="<i2").astype(np.float32) / 32768.0
    if in_ch >= 6:
        # Standard Windows 5.1 / 7.1 layout: FL(0), FR(1), FC(2), LFE(3), BL/SL(4), BR/SR(5)
        frames = samples.reshape(-1, in_ch)
        left = frames[:, 0] + 0.707 * frames[:, 2] + 0.5 * frames[:, 4]
        right = frames[:, 1] + 0.707 * frames[:, 2] + 0.5 * frames[:, 5]
        if in_ch >= 8:
            left = left + 0.5 * frames[:, 6]
            right = right + 0.5 * frames[:, 7]
        left = (left * 0.65).astype(np.float32)
        right = (right * 0.65).astype(np.float32)
        ch_arrays = [0.5 * (left + right)] if out_ch == 1 else [left, right]
    elif in_ch > 2:
        frames = samples.reshape(-1, in_ch)
        left = frames[:, 0] + 0.707 * frames[:, 2]
        right = frames[:, 1] + 0.707 * frames[:, 2]
        left = (left * 0.75).astype(np.float32)
        right = (right * 0.75).astype(np.float32)
        ch_arrays = [0.5 * (left + right)] if out_ch == 1 else [left, right]
    elif in_ch == 2:
        frames = samples.reshape(-1, 2)
        if out_ch == 1:
            ch_arrays = [np.mean(frames, axis=1, dtype=np.float32)]
        else:
            ch_arrays = [frames[:, 0].copy(), frames[:, 1].copy()]
    else:
        ch_arrays = [samples.copy(), samples.copy()] if out_ch == 2 else [samples.copy()]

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


@dataclass
class _SpeakerSession:
    """Self-contained capture session; stop() releases outside lock so threads never deadlock or resurrect."""

    epoch: int
    device: LoopbackDevice
    transport: str
    capture_samplerate: int
    output_samplerate: int
    capture_channels: int
    out_channels: int
    owner_client_id: int | None
    udp_target: tuple[str, int] | None
    ws_sender: Callable[[bytes], None] | None
    pa: object
    stream: object
    udp_sock: socket.socket | None
    stop_event: threading.Event = field(default_factory=threading.Event)
    capture_queue: queue.Queue = field(default_factory=lambda: queue.Queue(maxsize=32))
    resamplers: list[StreamingResampler] = field(default_factory=list)
    frame_accumulator: bytearray = field(default_factory=bytearray)
    worker: threading.Thread | None = None
    seq: int = 0
    packets_sent: int = 0
    started_ts: float = field(default_factory=time.monotonic)
    last_audio_ts: float = 0.0
    last_signal_ts: float = 0.0
    level: float = 0.0

    def shutdown(self) -> None:
        self.stop_event.set()
        if self.stream is not None:
            try:
                self.stream.stop_stream()
            except Exception:
                pass
            try:
                self.stream.close()
            except Exception:
                pass
            self.stream = None
        if self.pa is not None:
            try:
                self.pa.terminate()
            except Exception:
                pass
            self.pa = None
        try:
            self.capture_queue.put_nowait(None)
        except queue.Full:
            pass
        if self.worker is not None and self.worker is not threading.current_thread():
            self.worker.join(timeout=0.8)
        self.worker = None
        if self.udp_sock is not None:
            try:
                self.udp_sock.close()
            except Exception:
                pass
            self.udp_sock = None


class SystemAudioStreamer:
    """
    Captures Windows system audio via WASAPI loopback with isolated per-epoch sessions,
    fixed uniform frame packetization (5ms UDP / 20ms WS), 48kHz stateful resampling,
    proper 5.1/7.1 downmix, and safe per-role default output restoration.
    """

    def __init__(self, cfg: WirelessSpeakerConfig | None = None) -> None:
        self.cfg = cfg or WirelessSpeakerConfig()
        self._lock = threading.RLock()
        self._session: _SpeakerSession | None = None
        self._epoch_counter: int = 0
        self._muted: bool = False
        self._devices: list[LoopbackDevice] = []
        self._selected_device: LoopbackDevice | None = None
        self._saved_defaults_by_role: dict[int, RenderEndpoint] = {}
        self._switched_default_output: bool = False
        self._error: str | None = None

        self.refresh_devices()
        atexit.register(self._restore_default_output_safe)

    @property
    def is_active(self) -> bool:
        with self._lock:
            return self._session is not None

    @property
    def loopback_available(self) -> bool:
        with self._lock:
            return len(self._devices) > 0

    def _enumerate_devices(self) -> list[LoopbackDevice]:
        return list_loopback_devices()

    def refresh_devices(self, exclude_device_name: str = "") -> list[LoopbackDevice]:
        with self._lock:
            self._devices = self._enumerate_devices()
            # Never overwrite the currently running session's device on refresh
            if self._session is None:
                self._selected_device = find_preferred_loopback_device(
                    self._devices, self.cfg.device_name, exclude_device_name=exclude_device_name
                )
            return list(self._devices)

    def select_device(self, device_name: str, *, exclude_device_name: str = "") -> bool:
        with self._lock:
            devices = self._enumerate_devices()
            chosen = find_preferred_loopback_device(devices, device_name)
            if chosen is None:
                self._error = f"未找到回采设备: {device_name}"
                return False
            if exclude_device_name and devices_share_same_endpoint(exclude_device_name, chosen.name):
                self._error = f"冲突拦截：不能切换到与麦克风相同的设备「{chosen.name}」"
                return False
            self._devices = devices
            self.cfg.device_name = device_name.strip()
            sess = self._session
            if sess is None:
                self._selected_device = chosen
                return True
            transport = sess.transport
            owner = sess.owner_client_id
            udp_target = sess.udp_target
            ws_sender = sess.ws_sender
            channels = sess.out_channels

        return self.start(
            device_name=device_name,
            transport=transport,
            channels=channels,
            owner_client_id=owner,
            udp_target=udp_target,
            ws_sender=ws_sender,
            exclude_device_name=exclude_device_name,
        )

    def set_muted(self, muted: bool) -> None:
        with self._lock:
            self._muted = bool(muted)
            if self._muted and self._session is not None:
                self._session.level = 0.0

    def set_volume(self, volume: float) -> None:
        with self._lock:
            self.cfg.volume = max(0.0, min(2.0, float(volume)))

    def set_channels(self, channels: int) -> None:
        with self._lock:
            new_ch = 2 if int(channels) >= 2 else 1
            self.cfg.channels = new_ch
            sess = self._session
            if sess is not None and sess.out_channels != new_ch:
                sess.out_channels = new_ch
                sess.frame_accumulator.clear()
                sess.resamplers = [
                    StreamingResampler(sess.capture_samplerate, sess.output_samplerate)
                    for _ in range(new_ch)
                ]

    def set_auto_switch_default_output(self, enabled: bool) -> None:
        with self._lock:
            self.cfg.auto_switch_default_output = bool(enabled)

    def set_follow_windows_default_output(self, enabled: bool) -> None:
        with self._lock:
            self.cfg.follow_windows_default_output = bool(enabled)

    def clear_saved_default_output(self) -> None:
        """Public method used when user manually switches Windows output via Win+Ctrl+V."""
        with self._lock:
            self._saved_defaults_by_role.clear()
            self._switched_default_output = False

    def update_udp_target(self, addr: tuple[str, int], stream_epoch: int = 0) -> None:
        """Bind UDP target only for the active session epoch (prevents multi-device hijacking)."""
        with self._lock:
            sess = self._session
            if sess is None or sess.transport != "udp":
                return
            if stream_epoch > 0 and stream_epoch != sess.epoch:
                return
            if sess.udp_target != addr:
                sess.udp_target = addr
                logger.info("无线音响 UDP 目标已更新 (epoch=%d): %s:%d", sess.epoch, addr[0], addr[1])

    def _maybe_switch_default_output(self, target_loopback_name: str) -> None:
        if not self.cfg.auto_switch_default_output:
            return
        with self._lock:
            if self._saved_defaults_by_role:
                return
        try:
            saved_roles = get_default_render_endpoints_by_role()
            target = find_render_endpoint_by_name(target_loopback_name)
            if not saved_roles or target is None:
                return
            cur_console = saved_roles.get(ROLE_CONSOLE)
            if cur_console is not None and cur_console.device_id == target.device_id:
                return
            # Only switch Console + Multimedia so user's Communications headset is never clobbered
            if set_default_render_endpoint(target.device_id, roles=(ROLE_CONSOLE, ROLE_MULTIMEDIA)):
                with self._lock:
                    self._saved_defaults_by_role = {
                        r: ep for r, ep in saved_roles.items() if r in (ROLE_CONSOLE, ROLE_MULTIMEDIA)
                    }
                    self._switched_default_output = True
                logger.info("已自动切换 Windows 默认播放设备 -> %s", target.friendly_name)
        except Exception as exc:
            logger.debug("自动切换默认播放设备失败: %s", exc)

    def _restore_default_output_safe(self) -> None:
        with self._lock:
            saved = dict(self._saved_defaults_by_role)
            self._saved_defaults_by_role.clear()
            self._switched_default_output = False
        if saved:
            try:
                restore_default_render_endpoints(saved)
                logger.info("已自动还原 Windows 默认播放设备")
            except Exception as exc:
                logger.debug("还原 Windows 默认播放设备失败: %s", exc)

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
        exclude_device_name: str = "",
    ) -> bool:
        del owner_ip
        # 1. Validate candidate device BEFORE mutating any active session (atomic start)
        devices = self._enumerate_devices()
        target_name = device_name.strip() if (device_name and device_name.strip()) else self.cfg.device_name
        chosen = find_preferred_loopback_device(
            devices, target_name, exclude_device_name=exclude_device_name
        )
        if chosen is None:
            with self._lock:
                self._devices = devices
                self._error = "未检测到 Windows 系统音频回采设备（WASAPI Loopback 不可用）"
            return False

        if exclude_device_name and devices_share_same_endpoint(exclude_device_name, chosen.name):
            with self._lock:
                self._devices = devices
                self._error = (
                    f"冲突拦截：音响回采设备「{chosen.name}」与麦克风输出设备相同，"
                    "同时开启会产生自采自播回声/啸叫，请切换不同设备。"
                )
            return False

        try:
            import pyaudiowpatch as pyaudio
        except Exception as exc:
            with self._lock:
                self._error = f"系统音频采集组件 pyaudiowpatch 加载失败: {exc}"
            return False

        self._maybe_switch_default_output(chosen.name)

        eff_transport = transport if transport in ("udp", "ws") else "udp"
        out_ch = 2 if (channels if channels is not None else self.cfg.channels) >= 2 else 1
        sr = chosen.default_samplerate or TARGET_SPEAKER_SAMPLE_RATE
        in_ch = max(1, chosen.max_input_channels)
        out_sr = TARGET_SPEAKER_SAMPLE_RATE
        frames_per_buf = max(240, int(round(sr * (0.010 if eff_transport == "udp" else 0.020))))

        with self._lock:
            self._epoch_counter = (self._epoch_counter + 1) & 0xFFFF
            if self._epoch_counter == 0:
                self._epoch_counter = 1
            new_epoch = self._epoch_counter

        udp_sock: socket.socket | None = None
        if eff_transport == "udp":
            udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                udp_sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 262144)
            except OSError:
                pass

        new_session = _SpeakerSession(
            epoch=new_epoch,
            device=chosen,
            transport=eff_transport,
            capture_samplerate=sr,
            output_samplerate=out_sr,
            capture_channels=in_ch,
            out_channels=out_ch,
            owner_client_id=owner_client_id,
            udp_target=udp_target,
            ws_sender=ws_sender,
            pa=None,
            stream=None,
            udp_sock=udp_sock,
            resamplers=[StreamingResampler(sr, out_sr) for _ in range(out_ch)],
        )

        cap_queue = new_session.capture_queue
        stop_ev = new_session.stop_event

        def _callback(in_data, _frame_count, _time_info, _status):
            if stop_ev.is_set():
                return (None, pyaudio.paComplete)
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
            new_session.pa = pa
            new_session.stream = stream
            stream.start_stream()
        except Exception as exc:
            new_session.shutdown()
            self._restore_default_output_safe()
            with self._lock:
                self._error = f"无法采集系统音频 {chosen.name}: {exc}"
            logger.warning("启动无线音响失败: %s", exc)
            return False

        worker = threading.Thread(
            target=self._worker_loop,
            args=(new_session,),
            name=f"vibe-speaker-e{new_epoch}",
            daemon=True,
        )
        new_session.worker = worker

        # 2. Atomically swap new session in, then shut down old session OUTSIDE the lock!
        with self._lock:
            old_session = self._session
            self._session = new_session
            self._devices = devices
            if device_name is not None and device_name.strip():
                self.cfg.device_name = device_name.strip()
            if channels is not None:
                self.cfg.channels = out_ch
            self._selected_device = chosen
            self._error = None

        worker.start()
        if old_session is not None:
            old_session.shutdown()

        logger.info(
            "无线音响已启动 (epoch=%d, %s) <- %s (%dHz->%dHz, %dch->%dch)",
            new_epoch,
            eff_transport.upper(),
            chosen.name,
            sr,
            out_sr,
            in_ch,
            out_ch,
        )
        return True

    def _worker_loop(self, session: _SpeakerSession) -> None:
        while not session.stop_event.is_set():
            try:
                raw_block = session.capture_queue.get(timeout=0.1)
            except queue.Empty:
                continue
            if raw_block is None or session.stop_event.is_set():
                break
            self._process_session_block(session, raw_block)

    def _process_session_block(self, session: _SpeakerSession, raw_pcm16: bytes) -> None:
        with self._lock:
            volume = self.cfg.volume
            muted = self._muted
            out_ch = session.out_channels
            resamplers = session.resamplers
            udp_target = session.udp_target
            ws_sender = session.ws_sender

        pcm_out, level = process_loopback_pcm16(
            raw_pcm16,
            in_channels=session.capture_channels,
            out_channels=out_ch,
            volume=volume,
            muted=muted,
            src_rate=session.capture_samplerate,
            dst_rate=session.output_samplerate,
            resamplers=resamplers,
        )
        if not pcm_out:
            return

        now = time.monotonic()
        if not muted and level >= 0.004:
            session.last_signal_ts = now
        session.level = 0.0 if muted else level
        session.last_audio_ts = now

        # Fixed uniform frame accumulator (5ms = 960B UDP @ 48kHz stereo; 20ms = 3840B WS)
        frame_ms = UDP_FIXED_FRAME_MS if session.transport == "udp" else WS_FIXED_FRAME_MS
        frame_bytes = int(session.output_samplerate * out_ch * 2 * frame_ms // 1000)
        session.frame_accumulator.extend(pcm_out)

        while len(session.frame_accumulator) >= frame_bytes:
            chunk = bytes(session.frame_accumulator[:frame_bytes])
            del session.frame_accumulator[:frame_bytes]

            if session.transport == "udp":
                if session.udp_sock is None or udp_target is None:
                    continue
                session.seq = (session.seq + 1) & 0xFFFFFFFF
                packet = encode_udp_speaker_packet(
                    out_ch, session.seq, session.output_samplerate, chunk, stream_epoch=session.epoch
                )
                try:
                    session.udp_sock.sendto(packet, udp_target)
                    session.packets_sent += 1
                except OSError:
                    pass
            elif ws_sender is not None:
                session.seq = (session.seq + 1) & 0xFFFFFFFF
                packet = encode_udp_speaker_packet(
                    out_ch, session.seq, session.output_samplerate, chunk, stream_epoch=session.epoch
                )
                ws_sender(packet)
                session.packets_sent += 1

    def stop(self, *, only_if_owner: int | None = None) -> bool:
        with self._lock:
            sess = self._session
            if sess is None:
                return False
            if only_if_owner is not None and sess.owner_client_id != only_if_owner:
                return False
            self._session = None

        # Always shutdown worker & PortAudio OUTSIDE self._lock (zero deadlock!)
        sess.shutdown()
        self._restore_default_output_safe()
        return True

    def get_status(self, include_devices: bool = False) -> dict:
        with self._lock:
            now = time.monotonic()
            sess = self._session
            active = sess is not None
            level = 0.0
            has_signal = False
            no_signal_warning = False
            packets_sent = 0
            epoch = sess.epoch if sess else 0
            transport = sess.transport if sess else "udp"
            out_sr = sess.output_samplerate if sess else TARGET_SPEAKER_SAMPLE_RATE
            cap_sr = sess.capture_samplerate if sess else TARGET_SPEAKER_SAMPLE_RATE
            out_ch = sess.out_channels if sess else (2 if self.cfg.channels >= 2 else 1)
            dev = sess.device if sess else self._selected_device

            if sess is not None:
                packets_sent = sess.packets_sent
                if not self._muted and (now - sess.last_audio_ts) <= 0.35:
                    level = sess.level
                has_signal = bool(sess.last_signal_ts > 0.0 and (now - sess.last_signal_ts) <= 3.0)
                no_signal_warning = bool(
                    not self._muted and not has_signal and (now - sess.started_ts) >= 3.0
                )

            payload = {
                "active": active,
                "muted": self._muted,
                "epoch": epoch,
                "transport": transport,
                "loopback_available": len(self._devices) > 0,
                "device_name": dev.name if dev else "",
                "sample_rate": out_sr,
                "capture_sample_rate": cap_sr,
                "channels": out_ch,
                "volume": round(self.cfg.volume, 2),
                "level": round(level, 3),
                "packets_sent": packets_sent,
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
