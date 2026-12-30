#!/usr/bin/env python3
"""Stage files for a dedicated coturn host with one directly assigned public IPv4."""

import argparse
import ipaddress
import os
from pathlib import Path
import re
import secrets


def hostname(value: str) -> str:
    labels = value.split(".")
    if (len(labels) < 2 or len(value) > 253 or labels[-1].isdigit()
            or not all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label)
                       for label in labels)):
        raise argparse.ArgumentTypeError("expected a lowercase DNS name")
    return value


def public_ip(value: str) -> ipaddress.IPv4Address:
    ip = ipaddress.IPv4Address(value)
    if not ip.is_global or ip.is_multicast or ip.is_reserved:
        raise argparse.ArgumentTypeError("expected a public unicast IPv4 address")
    return ip


def stage(host: str, ip: ipaddress.IPv4Address, output: Path) -> None:
    # Never overwrite existing credentials or place a shared secret in the build context.
    output = output.resolve()
    checkout = Path(__file__).resolve().parent.parent
    if (checkout / "docker-compose.yml").is_file() and output.is_relative_to(checkout):
        raise ValueError("use a new directory outside the checkout")
    output.mkdir(mode=0o700)
    secret = secrets.token_hex(32)
    first, last = 49160, 49559
    (output / "mdmesh.env").write_text(f"""MDM_SUPPORT_TURN_URL=turns:{host}:5349?transport=tcp
MDM_SUPPORT_TURN_SECRET={secret}
""", encoding="ascii", newline="\n")
    # Both WebRTC peers use this relay. Deny arbitrary peer addresses, including
    # internal networks. The firewall below restricts ports on the single exception.
    (output / "turnserver.conf").write_text(f"""realm={host}
listening-ip={ip}
relay-ip={ip}
tls-listening-port=5349
cert=/etc/coturn/fullchain.pem
pkey=/etc/coturn/privkey.pem
no-tcp
no-udp
no-dtls
no-tcp-relay
no-cli
no-multicast-peers
fingerprint
use-auth-secret
static-auth-secret={secret}
stale-nonce=600
user-quota=8
total-quota=200
min-port={first}
max-port={last}
denied-peer-ip=0.0.0.0-255.255.255.255
denied-peer-ip=::-ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff
allowed-peer-ip={ip}
""", encoding="ascii", newline="\n")
    (output / "mdmesh-turn.nft").write_text(f"""table inet mdmesh_turn {{
    chain relay_output {{
        type filter hook output priority filter; policy accept;
        meta skuid "turnserver" meta l4proto udp jump relay_only
    }}
    chain relay_only {{
        oifname "lo" ip saddr {ip} ip daddr {ip} udp sport {first}-{last} udp dport {first}-{last} accept
        drop
    }}
    chain relay_input {{
        type filter hook input priority filter; policy accept;
        iifname != "lo" udp dport {first}-{last} drop
    }}
}}
""", encoding="ascii", newline="\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("hostname", type=hostname)
    parser.add_argument("public_ipv4", type=public_ip)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if os.name != "posix":
        parser.error("run on Linux for private file permissions")
    os.umask(0o077)
    try:
        stage(args.hostname, args.public_ipv4, args.output)
    except (ValueError, OSError) as exc:
        parser.error(str(exc))
