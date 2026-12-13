from __future__ import annotations

import datetime as dt
import ipaddress
import logging
import socket
from dataclasses import dataclass
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

from .config import BASE_DIR

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class TlsBundle:
    ca_cert_path: Path
    server_cert_path: Path
    server_key_path: Path


def _as_dns_label(hostname: str) -> str | None:
    """cryptography only accepts ASCII/A-label DNSName values.

    Non-ASCII hostnames (such as Chinese Windows computer names like "天选2") cause
    x509.DNSName() to raise ValueError and break HTTPS leaf certificate generation.
    Convert to punycode when possible, or skip otherwise.
    """
    value = (hostname or "").strip()
    if not value or value.lower() == "localhost":
        return None
    if value.isascii():
        return value
    try:
        return value.encode("idna").decode("ascii")
    except (UnicodeError, ValueError):
        return None


def _collect_local_ips(primary_ip: str) -> list[str]:
    ips: list[str] = []
    for candidate in (primary_ip, "127.0.0.1"):
        if candidate and candidate not in ips:
            ips.append(candidate)
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            addr = info[4][0]
            if addr and addr not in ips:
                ips.append(addr)
    except (OSError, UnicodeError):
        pass
    return ips


def _generate_root_ca(ca_cert_path: Path, ca_key_path: Path) -> tuple[x509.Certificate, rsa.RSAPrivateKey]:
    ca_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    now = dt.datetime.now(dt.timezone.utc)
    subject = x509.Name(
        [
            x509.NameAttribute(NameOID.COUNTRY_NAME, "CN"),
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "VibeRemote Local"),
            x509.NameAttribute(NameOID.COMMON_NAME, "VibeRemote Local Root CA"),
        ]
    )
    ski = x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key())
    ca_cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(ca_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(days=1))
        .not_valid_after(now + dt.timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(ski, critical=False)
        .add_extension(x509.AuthorityKeyIdentifier.from_issuer_subject_key_identifier(ski), critical=False)
        .sign(private_key=ca_key, algorithm=hashes.SHA256())
    )
    ca_key_path.write_bytes(
        ca_key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.TraditionalOpenSSL,
            encryption_algorithm=serialization.NoEncryption(),
        )
    )
    ca_cert_path.write_bytes(ca_cert.public_bytes(serialization.Encoding.PEM))
    return ca_cert, ca_key


def _leaf_matches_ips(cert_path: Path, required_ips: list[str]) -> bool:
    if not cert_path.exists():
        return False
    try:
        cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
        now = dt.datetime.now(dt.timezone.utc)
        if cert.not_valid_after_utc <= now + dt.timedelta(days=15):
            return False
        san = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        existing_ips = {str(ip) for ip in san.get_values_for_type(x509.IPAddress)}
        return all(ip in existing_ips for ip in required_ips)
    except Exception:
        return False


def _generate_server_leaf(
    ca_cert: x509.Certificate,
    ca_key: rsa.RSAPrivateKey,
    server_cert_path: Path,
    server_key_path: Path,
    ips: list[str],
) -> None:
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    now = dt.datetime.now(dt.timezone.utc)
    hostname = socket.gethostname()
    primary_cn = ips[0] if ips else "localhost"

    san_entries: list[x509.GeneralName] = [x509.DNSName("localhost")]
    dns_host = _as_dns_label(hostname)
    if dns_host:
        try:
            san_entries.append(x509.DNSName(dns_host))
            san_entries.append(x509.DNSName(f"{dns_host}.local"))
        except ValueError:
            pass
    for ip_str in ips:
        try:
            san_entries.append(x509.IPAddress(ipaddress.ip_address(ip_str)))
        except ValueError:
            pass

    ca_ski = ca_cert.extensions.get_extension_for_class(x509.SubjectKeyIdentifier).value
    leaf_ski = x509.SubjectKeyIdentifier.from_public_key(key.public_key())

    # Apple iOS strictly requires TLS leaf certs <= 825 days validity (we use 800 days)
    cert = (
        x509.CertificateBuilder()
        .subject_name(
            x509.Name(
                [
                    x509.NameAttribute(NameOID.ORGANIZATION_NAME, "VibeRemote Local"),
                    x509.NameAttribute(NameOID.COMMON_NAME, primary_cn),
                ]
            )
        )
        .issuer_name(ca_cert.subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(days=1))
        .not_valid_after(now + dt.timedelta(days=800))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=True,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .add_extension(leaf_ski, critical=False)
        .add_extension(x509.AuthorityKeyIdentifier.from_issuer_subject_key_identifier(ca_ski), critical=False)
        .sign(private_key=ca_key, algorithm=hashes.SHA256())
    )

    server_key_path.write_bytes(
        key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.TraditionalOpenSSL,
            encryption_algorithm=serialization.NoEncryption(),
        )
    )
    server_cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))


def ensure_tls_bundle(lan_ip: str, certs_dir: Path | None = None) -> TlsBundle:
    """
    Ensure a persistent local Root CA and an iOS-compliant (<=825 days, SAN IP) leaf TLS cert exist.
    The Root CA stays stable across IP changes so iPhone only installs & trusts it once.
    """
    target_dir = certs_dir or (BASE_DIR / "certs")
    target_dir.mkdir(parents=True, exist_ok=True)

    ca_cert_path = target_dir / "viberemote-ca.crt"
    ca_key_path = target_dir / "viberemote-ca.key"
    server_cert_path = target_dir / "server.crt"
    server_key_path = target_dir / "server.key"

    if ca_cert_path.exists() and ca_key_path.exists():
        ca_cert = x509.load_pem_x509_certificate(ca_cert_path.read_bytes())
        ca_key = serialization.load_pem_private_key(ca_key_path.read_bytes(), password=None)
        assert isinstance(ca_key, rsa.RSAPrivateKey)
    else:
        logger.info("首次生成本地 Root CA 证书（用于 iOS Safari HTTPS 麦克风录音）...")
        ca_cert, ca_key = _generate_root_ca(ca_cert_path, ca_key_path)

    ips = _collect_local_ips(lan_ip)
    if not (server_key_path.exists() and _leaf_matches_ips(server_cert_path, ips)):
        logger.info("生成/更新局域网 HTTPS 服务端证书 (IPs=%s)...", ", ".join(ips))
        _generate_server_leaf(ca_cert, ca_key, server_cert_path, server_key_path, ips)

    return TlsBundle(
        ca_cert_path=ca_cert_path,
        server_cert_path=server_cert_path,
        server_key_path=server_key_path,
    )
