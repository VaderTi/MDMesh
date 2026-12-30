"""Run with python3 -m unittest discover -s tests/turn from the checkout."""

import argparse
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
turn = runpy.run_path(str(ROOT / "scripts/prepare-turn.py"))
compose = shutil.which("docker-compose")


class TurnTest(unittest.TestCase):
    def test_bad_inputs(self):
        for value in ("127.0.0.1", "10.1.1.1", "224.1.2.3", "::1", "100.64.1.1"):
            with self.assertRaises((ValueError, argparse.ArgumentTypeError)):
                turn["public_ip"](value)
        for value in ("turn.example.org\nno-auth", "bad:5349", "1.1.1.1", "server"):
            with self.assertRaises(argparse.ArgumentTypeError):
                turn["hostname"](value)

    def test_staging(self):
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "relay"
            args = ("turn.example.org", turn["public_ip"]("1.2.3.4"), output)
            turn["stage"](*args)
            with self.assertRaises(FileExistsError):
                turn["stage"](*args)
            settings = (output / "turnserver.conf").read_text().splitlines()
            env = dict(line.split("=", 1) for line in (output / "mdmesh.env").read_text().splitlines())
            self.assertEqual(env["MDM_SUPPORT_TURN_URL"], "turns:turn.example.org:5349?transport=tcp")
            self.assertRegex(env["MDM_SUPPORT_TURN_SECRET"], r"^[0-9a-f]{64}$")
            self.assertTrue("static-auth-secret=" + env["MDM_SUPPORT_TURN_SECRET"] in settings)
            for rule in ("use-auth-secret", "no-tcp-relay", "total-quota=200",
                         "allowed-peer-ip=1.2.3.4", "denied-peer-ip=0.0.0.0-255.255.255.255"):
                self.assertTrue(rule in settings)
            self.assertIn("udp sport 49160-49559 udp dport 49160-49559", (output / "mdmesh-turn.nft").read_text())

    @unittest.skipUnless(compose or shutil.which("docker"), "Docker Compose unavailable")
    def test_compose(self):
        cli = [compose] if compose else ["docker", "compose"]
        keys = {"MDM_SUPPORT_TURN_URL": "turns:turn.example.org:5349?transport=tcp", "MDM_SUPPORT_TURN_SECRET": "fake"}
        env = {k: v for k, v in os.environ.items() if k not in keys and not k.startswith("COMPOSE_")}
        env.update(DB_PASSWORD="fake", HASH_SECRET="fake", BASE_URL="https://test.invalid")
        with tempfile.TemporaryDirectory() as tmp:
            dotenv = Path(tmp) / "test.env"
            for filename in ("docker-compose.yml", "docker-compose.release.yml"):
                for configured in ({}, keys):
                    dotenv.write_text("".join(f"{k}={v}\n" for k, v in configured.items()))
                    cmd = [*cli, "--env-file", str(dotenv), "-f", filename, "config", "--format", "json"]
                    result = subprocess.check_output(cmd, cwd=ROOT, env=env)
                    for service, config in json.loads(result)["services"].items():
                        for k in keys:
                            expected = configured.get(k) if service == "server" else None
                            self.assertEqual(config.get("environment", {}).get(k), expected)
