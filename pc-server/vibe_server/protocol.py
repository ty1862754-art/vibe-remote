from __future__ import annotations

import struct
from dataclasses import dataclass

UDP_MIC_MAGIC = b"VM"
UDP_MIC_VERSION = 1

UDP_SPEAKER_MAGIC = b"VS"
UDP_SPEAKER_VERSION = 1


@dataclass(frozen=True)
class UdpMousePacket:
    kind: str  # "M" (move) or "W" (wheel)
    token: str
    dx: float
    dy: float


@dataclass(frozen=True)
class UdpMicPacket:
    token: str
    seq: int
    sample_rate: int
    pcm16: bytes


@dataclass(frozen=True)
class UdpSpeakerPacket:
    channels: int
    seq: int
    sample_rate: int
    pcm16: bytes


@dataclass(frozen=True)
class UdpSpeakerRegisterPacket:
    token: str


def encode_udp_mic_packet(
    token: str,
    seq: int,
    sample_rate: int,
    pcm16: bytes,
) -> bytes:
    """
    Binary UDP audio packet format (Phone Mic -> PC):
      [0..1]  Magic b"VM"
      [2]     Version uint8 (1)
      [3]     Token length uint8 (N)
      [4..4+N) UTF-8 token
      [4+N..8+N)  Sequence number uint32 big-endian
      [8+N..12+N) Sample rate uint32 big-endian
      [12+N..]    Raw PCM16 little-endian mono audio payload
    """
    token_bytes = token.encode("utf-8")
    if len(token_bytes) > 64:
        raise ValueError("UDP mic token exceeds 64 bytes")
    header = struct.pack(
        "!2sBB",
        UDP_MIC_MAGIC,
        UDP_MIC_VERSION,
        len(token_bytes),
    )
    meta = struct.pack("!II", seq & 0xFFFFFFFF, max(8000, int(sample_rate)))
    return header + token_bytes + meta + pcm16


def parse_udp_mic_packet(data: bytes) -> UdpMicPacket | None:
    if len(data) < 12 or data[:2] != UDP_MIC_MAGIC:
        return None
    version = data[2]
    if version != UDP_MIC_VERSION:
        return None
    token_len = data[3]
    header_end = 4 + token_len + 8
    if token_len == 0 or len(data) <= header_end:
        return None
    try:
        token = data[4 : 4 + token_len].decode("utf-8")
    except UnicodeDecodeError:
        return None
    seq, sample_rate = struct.unpack("!II", data[4 + token_len : header_end])
    if sample_rate < 8000 or sample_rate > 96000:
        return None
    pcm16 = data[header_end:]
    if len(pcm16) < 2:
        return None
    return UdpMicPacket(token=token, seq=seq, sample_rate=sample_rate, pcm16=pcm16)


def encode_udp_speaker_packet(
    channels: int,
    seq: int,
    sample_rate: int,
    pcm16: bytes,
) -> bytes:
    """
    Binary UDP/WS speaker audio packet format (PC System Audio -> Phone/Tablet Speaker):
      [0..1]   Magic b"VS"
      [2]      Version uint8 (1)
      [3]      Channels uint8 (1=mono, 2=stereo)
      [4..7]   Sequence number uint32 big-endian
      [8..11]  Sample rate uint32 big-endian
      [12..]   Raw PCM16 little-endian interleaved audio payload
    """
    ch = 2 if channels >= 2 else 1
    header = struct.pack(
        "!2sBBII",
        UDP_SPEAKER_MAGIC,
        UDP_SPEAKER_VERSION,
        ch,
        seq & 0xFFFFFFFF,
        max(8000, int(sample_rate)),
    )
    return header + pcm16


def parse_udp_speaker_packet(data: bytes) -> UdpSpeakerPacket | None:
    if len(data) <= 12 or data[:2] != UDP_SPEAKER_MAGIC:
        return None
    _, version, channels, seq, sample_rate = struct.unpack("!2sBBII", data[:12])
    if version != UDP_SPEAKER_VERSION:
        return None
    if channels not in (1, 2):
        return None
    if sample_rate < 8000 or sample_rate > 96000:
        return None
    pcm16 = data[12:]
    if len(pcm16) < channels * 2:
        return None
    return UdpSpeakerPacket(channels=channels, seq=seq, sample_rate=sample_rate, pcm16=pcm16)


def parse_udp_packet(
    data: bytes,
) -> UdpMousePacket | UdpMicPacket | UdpSpeakerRegisterPacket | str | None:
    """
    Parse compact UDP payloads:
      - Binary b"VM..." -> UdpMicPacket
      - "DISCOVER" -> returns "DISCOVER"
      - "SREG|<token>" -> UdpSpeakerRegisterPacket(token)
      - "M|<token>|<dx>|<dy>" -> UdpMousePacket("M", ...)
      - "W|<token>|<dx>|<dy>" -> UdpMousePacket("W", ...)
    """
    if len(data) >= 12 and data[:2] == UDP_MIC_MAGIC:
        return parse_udp_mic_packet(data)

    try:
        text = data.decode("utf-8", errors="ignore").strip()
    except Exception:
        return None

    if text == "DISCOVER":
        return "DISCOVER"

    parts = text.split("|")
    if len(parts) == 2 and parts[0] == "SREG" and parts[1]:
        return UdpSpeakerRegisterPacket(token=parts[1])

    if len(parts) != 4:
        return None
    kind, token, raw_dx, raw_dy = parts
    if kind not in ("M", "W"):
        return None
    try:
        dx = float(raw_dx)
        dy = float(raw_dy)
    except ValueError:
        return None

    # Sanity clamp to avoid rogue values jumping across screens
    dx = max(-2000.0, min(2000.0, dx))
    dy = max(-2000.0, min(2000.0, dy))
    return UdpMousePacket(kind=kind, token=token, dx=dx, dy=dy)
