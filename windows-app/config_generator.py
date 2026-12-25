"""sing-box v1.14+ configuration generator for USB Tether."""

from __future__ import annotations

import ipaddress
import json
from pathlib import Path
from typing import Any


LOOPBACK_HOSTS = {"127.0.0.1", "::1", "localhost"}


def _validate_loopback_host(host: str) -> str:
    cleaned = host.strip()
    if cleaned.lower() in LOOPBACK_HOSTS:
        return cleaned
    try:
        addr = ipaddress.ip_address(cleaned)
        if addr.is_loopback:
            return cleaned
    except ValueError:
        pass
    raise ValueError(
        f"Güvenlik kuralı: SOCKS5 hedefi yalnızca loopback (127.0.0.1) olabilir. Verilen adres: {host}"
    )


def generate_singbox_config(
    socks_host: str = "127.0.0.1",
    socks_port: int = 1080,
    dns_server: str = "1.1.1.1",
    dns_fallback: str = "8.8.8.8",
    tun_name: str = "USBTetherTun",
    mtu: int = 1500,
    stack: str = "mixed",
    strict_route: bool = True,
    udp_over_tcp: bool = True,
    log_level: str = "warn",
    dns_cache_capacity: int = 4096,
) -> dict[str, Any]:
    """Build a sing-box v1.14+ JSON configuration dict.

    Uses SOCKS5 over 127.0.0.1 and resolves DNS over TCP via `detour: socks-out`.
    When `udp_over_tcp` is True (Phase 3), UDP traffic is tunneled inside TCP using
    sing-box UDP-over-TCP v2 (`sp.v2.udp-over-tcp.arpa`). When False, non-DNS UDP is
    rejected immediately so browsers fall back to TCP/HTTPS without stalling.
    """
    validated_host = _validate_loopback_host(socks_host)
    if not (1 <= int(socks_port) <= 65535):
        raise ValueError(f"Geçersiz port numarası: {socks_port}")

    dns_servers: list[dict[str, Any]] = [
        {
            "tag": "remote-tcp",
            "type": "tcp",
            "server": dns_server.strip(),
            "server_port": 53,
            "detour": "socks-out",
        }
    ]
    if dns_fallback.strip() and dns_fallback.strip() != dns_server.strip():
        dns_servers.append(
            {
                "tag": "remote-tcp-fallback",
                "type": "tcp",
                "server": dns_fallback.strip(),
                "server_port": 53,
                "detour": "socks-out",
            }
        )

    socks_outbound: dict[str, Any] = {
        "type": "socks",
        "tag": "socks-out",
        "server": validated_host,
        "server_port": int(socks_port),
        "version": "5",
    }
    if udp_over_tcp:
        # Phase 3 will enable udp_over_tcp after adding server-side support in Android.
        socks_outbound["udp_over_tcp"] = {"enabled": True, "version": 2}
    else:
        socks_outbound["network"] = "tcp"

    route_rules: list[dict[str, Any]] = [
        {"action": "sniff"},
        {"protocol": "dns", "action": "hijack-dns"},
        {"port": 53, "action": "hijack-dns"},
        {"ip_is_private": True, "outbound": "direct"},
    ]
    if not udp_over_tcp:
        # Phase 2: Reject non-DNS UDP immediately (e.g. QUIC/443) so apps fall back to TCP cleanly.
        route_rules.append({"network": "udp", "action": "reject"})

    return {
        "log": {
            "level": log_level,
            "timestamp": True,
        },
        "dns": {
            "servers": dns_servers,
            "final": "remote-tcp",
            "strategy": "ipv4_only",
            "cache_capacity": dns_cache_capacity,
        },
        "inbounds": [
            {
                "type": "tun",
                "tag": "tun-in",
                "interface_name": tun_name,
                "address": [
                    "172.19.0.1/30",
                    "fdfe:dcba:9876::1/126",
                ],
                "mtu": mtu,
                "auto_route": True,
                "strict_route": strict_route,
                "stack": stack,
            }
        ],
        "outbounds": [
            socks_outbound,
            {
                "type": "direct",
                "tag": "direct",
            },
        ],
        "route": {
            "rules": route_rules,
            "final": "socks-out",
            "default_domain_resolver": "remote-tcp",
        },
    }


def write_singbox_config(path: Path, config: dict[str, Any]) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(config, indent=2, ensure_ascii=False), encoding="utf-8")
    return path
