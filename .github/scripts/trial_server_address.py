"""Resolve only the isolated PostgreSQL fixture's server-side IPv4 address."""

import ipaddress
import json
import sys


def server_address(networks, host_mode):
    if host_mode not in ("true", "false"):
        raise ValueError("Unexpected network mode")
    mode = "host" if host_mode == "true" else "bridge"
    if not isinstance(networks, dict) or set(networks) != {mode} or not isinstance(networks[mode], dict):
        raise ValueError("Unexpected fixture network")
    raw = networks[mode].get("IPAddress")
    if mode == "host":
        if raw not in (None, ""):
            raise ValueError("Unexpected host address")
        return "127.0.0.1"
    if not isinstance(raw, str):
        raise ValueError("Missing bridge address")
    address = ipaddress.IPv4Address(raw)
    if address.is_loopback or address.is_unspecified or address.is_multicast or address.is_reserved:
        raise ValueError("Invalid bridge address")
    return str(address)


if __name__ == "__main__":
    try:
        print(server_address(json.load(sys.stdin), sys.argv[1]))
    except (IndexError, ValueError):
        sys.exit("Cannot verify the isolated PostgreSQL container network")
