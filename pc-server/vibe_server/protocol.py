from __future__ import annotations

import struct
from dataclasses import dataclass

UDP_MIC_MAGIC = b"VM"
UDP_MIC_VERSION = 1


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


def encode_udp_mic_packet(
    token: str,
    seq: int,
    sample_rate: int,
    pcm16: bytes,
) -> bytes:
    """
    Binary UDP audio packet format (low-overhead, fits single MTU for 10ms @ 48kHz):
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


def parse_udp_packet(data: bytes) -> UdpMousePacket | UdpMicPacket | str | None:
    """
    Parse compact UDP payloads:
      - Binary b"VM..." -> UdpMicPacket
      - "DISCOVER" -> returns "DISCOVER"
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
