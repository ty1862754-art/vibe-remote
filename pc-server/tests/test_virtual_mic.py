from __future__ import annotations

import numpy as np
from fastapi.testclient import TestClient

from vibe_server.audio_stream import (
    LoopbackDevice,
    SystemAudioStreamer,
    devices_share_same_endpoint,
    find_preferred_loopback_device,
    process_loopback_pcm16,
)
from vibe_server.config import (
    AppConfig,
    ServerConfig,
    VirtualMicConfig,
    WirelessSpeakerConfig,
    load_config,
    save_config,
)
from vibe_server.main import create_app
from vibe_server.protocol import (
    UdpMicPacket,
    UdpSpeakerPacket,
    UdpSpeakerRegisterPacket,
    encode_udp_mic_packet,
    encode_udp_speaker_packet,
    parse_udp_packet,
    parse_udp_speaker_packet,
)
from vibe_server.virtual_mic import (
    AudioOutputDevice,
    JitterBuffer,
    StreamingResampler,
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
    assert is_virtual_cable_name("扬声器 (UU远程虚拟音频设备)") is True
    assert is_virtual_cable_name("Steam Streaming Speakers") is True
    assert is_virtual_cable_name("iVCam Audio") is True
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

    # Must NOT fall back to real speaker when no virtual cable exists
    speakers_only = [AudioOutputDevice(0, "Speaker (Realtek(R) Audio)", "Windows WASAPI", 48000, 2, False)]
    assert find_preferred_device(speakers_only) is None


def test_chinese_hostname_tls_cert_generation(tmp_path, monkeypatch) -> None:
    import socket

    from cryptography import x509

    from vibe_server.tls_certs import _as_dns_label, ensure_tls_bundle

    expected_punycode = "天选2".encode("idna").decode("ascii")
    assert _as_dns_label("天选2") == expected_punycode
    assert _as_dns_label("localhost") is None

    monkeypatch.setattr(socket, "gethostname", lambda: "天选2")
    bundle = ensure_tls_bundle("192.168.1.99", certs_dir=tmp_path)
    assert bundle.server_cert_path.exists()
    leaf = x509.load_pem_x509_certificate(bundle.server_cert_path.read_bytes())
    san = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
    dns_names = set(san.get_values_for_type(x509.DNSName))
    assert "localhost" in dns_names
    assert expected_punycode in dns_names
    assert f"{expected_punycode}.local" in dns_names


def test_pcm16_processing_resample_gain_mute_and_gate() -> None:
    sr = 16000
    t = np.arange(160, dtype=np.float32) / sr
    tone_i16 = (0.25 * np.sin(2 * np.pi * 440.0 * t) * 32767.0).astype("<i2").tobytes()

    # 1) Resample 16k -> 48k should triple sample count
    out, level, _ = process_pcm16_frame(tone_i16, src_rate=16000, dst_rate=48000, gain=1.0)
    assert out.size == 480
    assert level > 0.4

    # 2) Muted returns exact silence while preserving existing gate_gain_state
    muted_out, muted_level, preserved_gate = process_pcm16_frame(
        tone_i16, src_rate=16000, dst_rate=48000, muted=True, gate_gain_state=0.85
    )
    assert np.all(muted_out == 0.0)
    assert muted_level == 0.0
    assert abs(preserved_gate - 0.85) < 1e-6

    # 3) Knee soft-limiter clamps peaks <= 1.0 without squashing quiet samples in the same block
    mixed = np.array([3276, -3276, 32767, -32767], dtype="<i2").tobytes()  # 0.1 and 1.0
    limited, _, _ = process_pcm16_frame(mixed, src_rate=48000, dst_rate=48000, gain=2.0)
    assert abs(float(limited[0]) - 0.2) < 1e-3  # Untouched below 0.92 knee
    assert abs(float(limited[1]) + 0.2) < 1e-3
    assert 0.92 < float(limited[2]) <= 1.0
    assert -1.0 <= float(limited[3]) < -0.92

    # 4) StreamingResampler preserves continuous phase across 10ms chunk boundaries (48k -> 44.1k)
    resampler = StreamingResampler(48000, 44100)
    t_full = np.arange(480 * 5, dtype=np.float32) / 48000.0
    sine_48k = (0.5 * np.sin(2 * np.pi * 440.0 * t_full)).astype(np.float32)
    chunks_44k = [resampler.process(sine_48k[i : i + 480]) for i in range(0, sine_48k.size, 480)]
    joined = np.concatenate(chunks_44k)
    assert 2190 <= joined.size <= 2210
    # Max sample-to-sample step of a 440Hz sine @ 44.1kHz is ~0.0314; phase jumps would be much larger
    max_diff = float(np.max(np.abs(np.diff(joined))))
    assert max_diff < 0.04

    # 5) Noise gate suppresses quiet floor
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

    # Drain until underrun, then verify next single frame plays immediately (no 40ms re-prime silence)
    while jb.buffered_ms > 0:
        jb.pop(480)
    jb.pop(480)  # triggers underrun
    assert jb.underruns >= 1
    jb.push(frame, seq=40)
    resumed = jb.pop(480)
    assert abs(float(resumed[0]) - 0.5) < 1e-5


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

        def start(
            self,
            *,
            sample_rate=48000,
            device_name=None,
            transport="udp",
            owner_client_id=None,
            owner_ip=None,
        ) -> bool:
            self.refresh_devices()
            self._output_samplerate = 48000
            self._incoming_samplerate = sample_rate
            self._transport = transport
            self._owner_client_id = owner_client_id
            self._owner_ip = owner_ip
            self._resampler = StreamingResampler(sample_rate, 48000)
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


def test_owner_ip_isolation_blocks_other_device_udp_packets() -> None:
    engine = VirtualMicEngine()
    engine._active = True
    engine._output_samplerate = 48000
    engine._owner_ip = "192.168.1.101"
    engine._resampler = StreamingResampler(48000, 48000)
    engine._jitter.configure(sample_rate=48000, target_ms=40)
    engine._jitter.reset()

    pcm = (np.ones(480, dtype="<i2") * 6000).tobytes()
    # Different IP is ignored
    engine.push_pcm16(pcm, sample_rate=48000, seq=1, source_ip="192.168.1.202")
    assert engine._jitter.packets_received == 0

    # Owner IP is accepted
    engine.push_pcm16(pcm, sample_rate=48000, seq=1, source_ip="192.168.1.101")
    assert engine._jitter.packets_received == 1


def test_speaker_packet_sreg_and_loopback_processing() -> None:
    pcm = (np.arange(480, dtype="<i2") * 5).tobytes()
    pkt = encode_udp_speaker_packet(channels=2, seq=17, sample_rate=48000, pcm16=pcm)
    assert len(pkt) < 1200

    decoded = parse_udp_speaker_packet(pkt)
    assert decoded == UdpSpeakerPacket(channels=2, seq=17, sample_rate=48000, pcm16=pcm)

    sreg = parse_udp_packet(b"SREG|654321")
    assert sreg == UdpSpeakerRegisterPacket(token="654321")

    # Stereo -> Mono downmix & knee soft limiting
    stereo = np.array([[10000, 10000], [32767, 32767]], dtype="<i2").tobytes()
    mono_bytes, lvl = process_loopback_pcm16(stereo, in_channels=2, out_channels=1, volume=1.5, muted=False)
    mono_arr = np.frombuffer(mono_bytes, dtype="<i2")
    assert mono_arr.size == 2
    assert lvl > 0.5

    # Muted loopback returns silence
    sil_bytes, sil_lvl = process_loopback_pcm16(stereo, in_channels=2, out_channels=2, volume=1.0, muted=True)
    assert np.all(np.frombuffer(sil_bytes, dtype="<i2") == 0)
    assert sil_lvl == 0.0

    # Preferred loopback device chooses default output first and excludes active mic endpoint
    devs = [
        LoopbackDevice(1, "HDMI [Loopback]", 48000, 2, is_default=False),
        LoopbackDevice(2, "Speaker (Realtek) [Loopback]", 48000, 2, is_default=True),
    ]
    assert find_preferred_loopback_device(devs) == devs[1]
    assert find_preferred_loopback_device(devs, saved_name="HDMI") == devs[0]
    assert find_preferred_loopback_device(devs, exclude_device_name="Speaker (Realtek)") == devs[0]
    assert devices_share_same_endpoint("CABLE Input (VB-Audio Virtual Cable)", "CABLE Input (VB-Audio Virtual Cable) [Loopback]") is True
    assert devices_share_same_endpoint("CABLE Input (VB-Audio Virtual Cable)", "Speaker (Realtek) [Loopback]") is False

    # 192kHz stereo loopback is cleanly downsampled to 48kHz via per-channel StreamingResampler
    resamplers = [StreamingResampler(192000, 48000), StreamingResampler(192000, 48000)]
    t_192 = np.arange(960, dtype=np.float32) / 192000.0
    sine_192 = (0.4 * np.sin(2 * np.pi * 440.0 * t_192) * 32767.0).astype("<i2")
    stereo_192 = np.column_stack((sine_192, sine_192)).tobytes()
    out_48, lvl_48 = process_loopback_pcm16(
        stereo_192,
        in_channels=2,
        out_channels=2,
        src_rate=192000,
        dst_rate=48000,
        resamplers=resamplers,
    )
    arr_48 = np.frombuffer(out_48, dtype="<i2").reshape(-1, 2)
    assert 238 <= arr_48.shape[0] <= 241
    assert lvl_48 > 0.5


def test_wireless_speaker_config_and_websocket_lifecycle(tmp_path) -> None:
    cfg = AppConfig(
        server=ServerConfig(token="445566", enable_overlay=False, enable_tray=False),
        wireless_speaker=WirelessSpeakerConfig(
            enabled=True,
            device_name="Speaker [Loopback]",
            volume=1.25,
            channels=2,
            auto_switch_default_output=False,
            follow_windows_default_output=True,
        ),
    )
    path = tmp_path / "config.toml"
    save_config(cfg, path)
    reloaded = load_config(path)
    assert reloaded.wireless_speaker.device_name == "Speaker [Loopback]"
    assert abs(reloaded.wireless_speaker.volume - 1.25) < 1e-5
    assert reloaded.wireless_speaker.channels == 2
    assert reloaded.wireless_speaker.auto_switch_default_output is False
    assert reloaded.wireless_speaker.follow_windows_default_output is True

    class _MockSpeakerStreamer(SystemAudioStreamer):
        def refresh_devices(self, exclude_device_name: str = ""):
            self._devices = [LoopbackDevice(10, "Speaker (Realtek) [Loopback]", 48000, 2, is_default=True)]
            self._selected_device = self._devices[0]
            return list(self._devices)

        def start(
            self,
            *,
            device_name=None,
            transport="udp",
            channels=None,
            owner_client_id=None,
            owner_ip=None,
            udp_target=None,
            ws_sender=None,
            exclude_device_name="",
        ) -> bool:
            self.refresh_devices(exclude_device_name=exclude_device_name)
            if exclude_device_name and self._selected_device and devices_share_same_endpoint(
                exclude_device_name, self._selected_device.name
            ):
                self._error = "冲突拦截"
                self._active = False
                return False
            if channels is not None:
                self._out_channels = 2 if int(channels) >= 2 else 1
            self._transport = transport
            self._owner_client_id = owner_client_id
            self._udp_target = udp_target
            self._ws_sender = ws_sender
            self._capture_samplerate = 48000
            self._output_samplerate = 48000
            self._resamplers = [StreamingResampler(48000, 48000) for _ in range(self._out_channels)]
            self._active = True
            self._error = None
            return True

    mock_spk = _MockSpeakerStreamer(cfg.wireless_speaker)
    app = create_app(cfg, skip_asr_load=True, start_udp=False, speaker_streamer=mock_spk)

    with TestClient(app) as client:
        resp = client.get("/speaker/status")
        assert resp.status_code == 200
        assert resp.json()["loopback_available"] is True

        with client.websocket_connect("/ws?token=445566") as ws:
            hello = ws.receive_json()
            assert hello["wireless_speaker"]["loopback_available"] is True

            ws.send_json({"type": "speaker_start", "transport": "ws", "channels": 2, "volume": 1.4})
            started = ws.receive_json()
            assert started["type"] == "speaker_status"
            assert started["active"] is True
            assert started["volume"] == 1.4

            # Simulate a captured PC loopback block and confirm binary VS packet reaches WS client
            sample_pcm = (np.ones((240, 2), dtype="<i2") * 8000).tobytes()
            mock_spk._handle_captured_block(sample_pcm)
            raw_bin = ws.receive_bytes()
            parsed = parse_udp_speaker_packet(raw_bin)
            assert parsed is not None
            assert parsed.channels == 2
            assert parsed.sample_rate == 48000

            ws.send_json({"type": "speaker_stop"})
            msg = ws.receive_json()
            while msg["type"] == "speaker_telemetry":
                msg = ws.receive_json()
            assert msg["type"] == "speaker_status"
            assert msg["active"] is False

        assert mock_spk.is_active is False


def test_speaker_silence_suppression_udp_target_update_and_interlock() -> None:
    sent_packets: list[bytes] = []
    streamer = SystemAudioStreamer()
    streamer._active = True
    streamer._transport = "ws"
    streamer._capture_channels = 2
    streamer._out_channels = 2
    streamer._capture_samplerate = 48000
    streamer._output_samplerate = 48000
    streamer._resamplers = [StreamingResampler(48000, 48000), StreamingResampler(48000, 48000)]
    streamer._ws_sender = sent_packets.append

    # 30 consecutive silent 5ms blocks should throttle heavily after SILENCE_ENTER_BLOCKS
    zero_block = np.zeros((240, 2), dtype="<i2").tobytes()
    for _ in range(30):
        streamer._handle_captured_block(zero_block)
    assert len(sent_packets) <= 14  # 12 initial blocks + at most 1 keepalive

    # Non-silent block immediately resumes full-rate output
    before = len(sent_packets)
    loud_block = (np.ones((240, 2), dtype="<i2") * 12000).tobytes()
    streamer._handle_captured_block(loud_block)
    assert len(sent_packets) == before + 1

    # update_udp_target allows phone IP change cleanly
    streamer._transport = "udp"
    streamer._udp_target = ("192.168.1.10", 50000)
    streamer.update_udp_target(("192.168.1.99", 51234))
    assert streamer._udp_target == ("192.168.1.99", 51234)

    # Interlock rejects mic_start when speaker is capturing the exact same endpoint
    class _ConflictMic(VirtualMicEngine):
        def refresh_devices(self):
            self._devices = [AudioOutputDevice(1, "CABLE Input (VB-Audio Virtual Cable)", "Windows WASAPI", 48000, 2, True)]
            self._selected_device = self._devices[0]
            return list(self._devices)

    class _ConflictSpk(SystemAudioStreamer):
        def refresh_devices(self, exclude_device_name: str = ""):
            self._devices = [LoopbackDevice(2, "CABLE Input (VB-Audio Virtual Cable) [Loopback]", 48000, 2, is_default=True)]
            self._selected_device = self._devices[0]
            return list(self._devices)

    cfg = AppConfig(server=ServerConfig(token="998877", enable_overlay=False, enable_tray=False))
    c_mic = _ConflictMic(cfg.virtual_mic)
    c_spk = _ConflictSpk(cfg.wireless_speaker)
    c_spk._active = True
    app = create_app(cfg, skip_asr_load=True, start_udp=False, virtual_mic=c_mic, speaker_streamer=c_spk)
    with TestClient(app) as client:
        with client.websocket_connect("/ws?token=998877") as ws:
            _ = ws.receive_json()  # hello
            ws.send_json({"type": "mic_start", "sample_rate": 48000, "transport": "udp"})
            resp = ws.receive_json()
            assert resp["type"] == "mic_status"
            assert resp["active"] is False
            assert "冲突拦截" in (resp.get("error") or "")
