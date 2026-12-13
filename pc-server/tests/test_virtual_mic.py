from __future__ import annotations

import numpy as np
from fastapi.testclient import TestClient

from vibe_server.config import AppConfig, ServerConfig, VirtualMicConfig, load_config, save_config
from vibe_server.main import create_app
from vibe_server.protocol import UdpMicPacket, encode_udp_mic_packet, parse_udp_packet
from vibe_server.virtual_mic import (
    AudioOutputDevice,
    JitterBuffer,
    VirtualMicEngine,
    find_preferred_device,
    is_virtual_cable_name,
    process_pcm16_frame,
)


def test_udp_mic_packet_roundtrip_and_validation() -> None:
    pcm = (np.arange(480, dtype="<i2") * 10).tobytes()
    raw = encode_udp_mic_packet("654321", seq=42, sample_rate=48000, pcm16=pcm)
    assert len(raw) < 1200  # Fits comfortably in a single Wi-Fi UDP MTU frame

    parsed = parse_udp_packet(raw)
    assert isinstance(parsed, UdpMicPacket)
    assert parsed.token == "654321"
    assert parsed.seq == 42
    assert parsed.sample_rate == 48000
    assert parsed.pcm16 == pcm

    # Invalid version / truncated payloads should return None
    bad_ver = bytearray(raw)
    bad_ver[2] = 99
    assert parse_udp_packet(bytes(bad_ver)) is None
    assert parse_udp_packet(b"VM\x01\x06short") is None


def test_virtual_cable_detection_and_priority() -> None:
    assert is_virtual_cable_name("CABLE Input (VB-Audio Virtual Cable)") is True
    assert is_virtual_cable_name("VoiceMeeter Input (VB-Audio VoiceMeeter VAIO)") is True
    assert is_virtual_cable_name("Speaker (Realtek(R) Audio)") is False

    devices = [
        AudioOutputDevice(0, "Speaker (Realtek(R) Audio)", "Windows WASAPI", 48000, 2, False),
        AudioOutputDevice(1, "CABLE Input (VB-Audio Virtual Cable)", "Windows WASAPI", 48000, 2, True),
    ]
    preferred = find_preferred_device(devices)
    assert preferred is not None
    assert preferred.id == 1

    explicit = find_preferred_device(devices, saved_name="Realtek")
    assert explicit is not None
    assert explicit.id == 0


def test_pcm16_processing_resample_gain_mute_and_gate() -> None:
    sr = 16000
    t = np.arange(160, dtype=np.float32) / sr
    tone_i16 = (0.25 * np.sin(2 * np.pi * 440.0 * t) * 32767.0).astype("<i2").tobytes()

    # 1) Resample 16k -> 48k should triple sample count
    out, level, _ = process_pcm16_frame(tone_i16, src_rate=16000, dst_rate=48000, gain=1.0)
    assert out.size == 480
    assert level > 0.4

    # 2) Muted returns exact silence
    muted_out, muted_level, _ = process_pcm16_frame(tone_i16, src_rate=16000, dst_rate=48000, muted=True)
    assert np.all(muted_out == 0.0)
    assert muted_level == 0.0

    # 3) High gain is soft-limited within [-1, 1]
    loud_out, _, _ = process_pcm16_frame(tone_i16, src_rate=16000, dst_rate=16000, gain=4.0)
    assert float(np.max(np.abs(loud_out))) <= 1.0

    # 4) Noise gate suppresses quiet floor
    quiet_i16 = np.full(480, 10, dtype="<i2").tobytes()
    gated, _, next_gate = process_pcm16_frame(
        quiet_i16,
        src_rate=48000,
        dst_rate=48000,
        noise_gate_enabled=True,
        noise_gate_db=-35.0,
        gate_gain_state=0.0,
    )
    assert next_gate == 0.0
    assert float(np.max(np.abs(gated))) < 1e-4


def test_jitter_buffer_priming_ordering_and_drift_trim() -> None:
    jb = JitterBuffer(sample_rate=48000, target_ms=40)
    frame = np.full(480, 0.5, dtype=np.float32)  # 10ms @ 48kHz

    # Before reaching target_ms (40ms = 4 frames), pop returns silence
    jb.push(frame, seq=1)
    jb.push(frame, seq=2)
    jb.push(frame, seq=3)
    assert float(np.max(np.abs(jb.pop(480)))) == 0.0

    # 4th frame primes buffer
    jb.push(frame, seq=4)
    played = jb.pop(480)
    assert abs(float(played[0]) - 0.5) < 1e-5

    # Duplicate / out-of-order seq is dropped
    assert jb.push(frame, seq=4) is False
    assert jb.push(frame, seq=2) is False
    assert jb.packets_dropped == 2

    # Skipping seq counts dropped packets
    assert jb.push(frame, seq=7) is True
    assert jb.packets_dropped == 4

    # Burst push triggers drift trim so buffer never grows unbounded
    for seq in range(8, 40):
        jb.push(frame, seq=seq)
    assert jb.overflow_trims > 0
    assert jb.buffered_ms <= 145.0


def test_virtual_mic_config_save_and_reload(tmp_path) -> None:
    cfg = AppConfig()
    cfg.virtual_mic = VirtualMicConfig(
        enabled=True,
        device_name="CABLE Input (VB-Audio Virtual Cable)",
        sample_rate=48000,
        jitter_buffer_ms=50,
        gain=1.45,
        noise_gate_enabled=True,
        noise_gate_db=-42.0,
    )
    path = tmp_path / "config.toml"
    save_config(cfg, path)
    reloaded = load_config(path)
    assert reloaded.virtual_mic.device_name == "CABLE Input (VB-Audio Virtual Cable)"
    assert reloaded.virtual_mic.jitter_buffer_ms == 50
    assert abs(reloaded.virtual_mic.gain - 1.45) < 1e-5
    assert reloaded.virtual_mic.noise_gate_enabled is True
    assert abs(reloaded.virtual_mic.noise_gate_db + 42.0) < 1e-5


def test_websocket_wireless_mic_lifecycle() -> None:
    class _MockVirtualMicEngine(VirtualMicEngine):
        def refresh_devices(self):
            self._devices = [
                AudioOutputDevice(1, "CABLE Input (VB-Audio Virtual Cable)", "Windows WASAPI", 48000, 2, True),
            ]
            self._selected_device = self._devices[0]
            return list(self._devices)

        def start(self, *, sample_rate=48000, device_name=None, transport="udp", owner_client_id=None) -> bool:
            self.refresh_devices()
            self._output_samplerate = 48000
            self._incoming_samplerate = sample_rate
            self._transport = transport
            self._owner_client_id = owner_client_id
            self._active = True
            self._error = None
            self._jitter.configure(sample_rate=48000, target_ms=self.cfg.jitter_buffer_ms)
            self._jitter.reset()
            return True

    cfg = AppConfig(server=ServerConfig(token="112233", enable_overlay=False, enable_tray=False))
    mock_vmic = _MockVirtualMicEngine(cfg.virtual_mic)
    app = create_app(cfg, skip_asr_load=True, start_udp=False, virtual_mic=mock_vmic)

    with TestClient(app) as client:
        st_resp = client.get("/mic/status")
        assert st_resp.status_code == 200
        assert st_resp.json()["vb_cable_installed"] is True

        with client.websocket_connect("/ws?token=112233") as ws:
            hello = ws.receive_json()
            assert hello["type"] == "hello"
            assert hello["virtual_mic"]["vb_cable_installed"] is True

            ws.send_json(
                {
                    "type": "mic_start",
                    "sample_rate": 48000,
                    "transport": "ws",
                    "gain": 1.5,
                    "jitter_buffer_ms": 30,
                }
            )
            started = ws.receive_json()
            assert started["type"] == "mic_status"
            assert started["active"] is True
            assert started["gain"] == 1.5
            assert started["jitter_buffer_ms"] == 30

            # Push a PCM16 chunk over WS fallback
            pcm_chunk = (np.ones(480, dtype="<i2") * 5000).tobytes()
            ws.send_bytes(pcm_chunk)

            # Toggle mute via mic_config
            ws.send_json({"type": "mic_config", "muted": True})
            msg = ws.receive_json()
            while msg["type"] == "mic_telemetry":
                msg = ws.receive_json()
            assert msg["type"] == "mic_status"
            assert msg["muted"] is True

            ws.send_json({"type": "mic_stop"})
            msg2 = ws.receive_json()
            while msg2["type"] == "mic_telemetry":
                msg2 = ws.receive_json()
            assert msg2["type"] == "mic_status"
            assert msg2["active"] is False

        assert mock_vmic.is_active is False
