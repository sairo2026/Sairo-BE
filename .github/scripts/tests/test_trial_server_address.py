import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from trial_server_address import server_address


class TrialServerAddressTest(unittest.TestCase):
    def test_published_port_uses_container_address(self):
        self.assertEqual(server_address({"bridge": {"IPAddress": "172.19.0.7"}}, "false"), "172.19.0.7")

    def test_host_network_uses_loopback(self):
        self.assertEqual(server_address({"host": {"IPAddress": ""}}, "true"), "127.0.0.1")

    def test_unexpected_network_fails_closed(self):
        for networks, mode in [
            ({"host": {}}, "false"),
            ({"bridge": {"IPAddress": "172.19.0.7"}}, "true"),
            ({"host": {}, "bridge": {}}, "true"),
            ({"host": {"IPAddress": "172.19.0.7"}}, "true"),
            ({"host": {}}, "unknown"),
            ({}, "false"),
        ]:
            with self.subTest(networks=networks, mode=mode), self.assertRaises(ValueError):
                server_address(networks, mode)

    def test_missing_or_invalid_bridge_address_never_falls_back(self):
        for raw in (None, 1, "", "0.0.0.0", "127.0.0.1", "::1", "invalid", "224.0.0.1"):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                server_address({"bridge": {"IPAddress": raw}}, "false")


if __name__ == "__main__":
    unittest.main()
