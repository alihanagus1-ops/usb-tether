"""Unit tests for Phase 2 Windows app helpers and sing-box v1.14 config."""

from __future__ import annotations

import unittest

from config_generator import generate_singbox_config
from network_manager import parse_adb_devices


class ConfigGeneratorTest(unittest.TestCase):
    def test_generates_modern_singbox_114_config(self) -> None:
        cfg = generate_singbox_config(
            socks_host="127.0.0.1",
            socks_port=1080,
            dns_server="1.1.1.1",
            dns_fallback="8.8.8.8",
            udp_over_tcp=False,
        )

        # DNS uses new typed format (no deprecated `address` URI)
        dns_servers = cfg["dns"]["servers"]
        self.assertEqual(len(dns_servers), 2)
        for srv in dns_servers:
            self.assertNotIn("address", srv)
            self.assertEqual(srv["type"], "tcp")
            self.assertEqual(srv["server_port"], 53)
            self.assertEqual(srv["detour"], "socks-out")

        # No deprecated legacy special outbounds (`block`, `dns`)
        outbound_types = {ob["type"] for ob in cfg["outbounds"]}
        self.assertEqual(outbound_types, {"socks", "direct"})

        # Modern rule actions
        rules = cfg["route"]["rules"]
        self.assertIn({"action": "sniff"}, rules)
        self.assertIn({"protocol": "dns", "action": "hijack-dns"}, rules)
        self.assertIn({"network": "udp", "action": "reject"}, rules)
        self.assertEqual(cfg["route"]["default_domain_resolver"], "remote-tcp")

        # TUN inbound basics
        tun = cfg["inbounds"][0]
        self.assertEqual(tun["type"], "tun")
        self.assertTrue(tun["auto_route"])
        self.assertTrue(tun["strict_route"])

    def test_generates_uot_v2_config_by_default(self) -> None:
        cfg = generate_singbox_config(
            socks_host="127.0.0.1",
            socks_port=1080,
            dns_server="1.1.1.1",
            dns_fallback="8.8.8.8",
        )
        socks = cfg["outbounds"][0]
        self.assertEqual(socks["type"], "socks")
        self.assertEqual(socks["udp_over_tcp"], {"enabled": True, "version": 2})
        self.assertNotIn("network", socks)
        self.assertNotIn({"network": "udp", "action": "reject"}, cfg["route"]["rules"])
        self.assertEqual(cfg["log"]["level"], "warn")
        self.assertEqual(cfg["dns"]["cache_capacity"], 4096)

    def test_rejects_non_loopback_socks_host(self) -> None:
        with self.assertRaises(ValueError):
            generate_singbox_config(socks_host="0.0.0.0")
        with self.assertRaises(ValueError):
            generate_singbox_config(socks_host="192.168.1.5")


class AdbParserTest(unittest.TestCase):
    def test_parses_connected_device(self) -> None:
        out = "List of devices attached\nR58N123456\tdevice\n\n"
        serial, err = parse_adb_devices(out)
        self.assertEqual(serial, "R58N123456")
        self.assertIsNone(err)

    def test_reports_unauthorized_device(self) -> None:
        out = "List of devices attached\nR58N123456\tunauthorized\n"
        serial, err = parse_adb_devices(out)
        self.assertIsNone(serial)
        self.assertIsNotNone(err)
        self.assertIn("izni", err.lower())

    def test_reports_no_device(self) -> None:
        out = "List of devices attached\n\n"
        serial, err = parse_adb_devices(out)
        self.assertIsNone(serial)
        self.assertIsNotNone(err)


if __name__ == "__main__":
    unittest.main()
