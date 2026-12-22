#!/usr/bin/env python3
"""Fetch the local MQTT credentials for the Dyson purifiers on a MyDyson account.

Newer Dysons (HP07, TP07, SP01, ...) have no Wi-Fi password on the sticker. The
MyDyson cloud provisions each machine with a local MQTT password instead, and this
script asks the cloud for it once, the same way Home Assistant's Dyson integration
(libdyson-neon) does. After that the TV talks to the purifiers on the LAN only.

Run it in a normal terminal, since it prompts for your password and the emailed code:

    python3 scripts/dyson_credentials.py --country IN
    python3 scripts/dyson_credentials.py --country IN --out ~/dyson_devices.json

For each machine it prints the serial (the MQTT username), the MQTT product type
(the topic prefix, e.g. 527E) and the credential (the MQTT password, used as-is).
Nothing is stored unless you pass --out; that file is written with mode 600.

Needs: pip3 install requests cryptography
"""

import argparse
import base64
import getpass
import json
import os
import sys
import warnings

warnings.filterwarnings("ignore", message=".*OpenSSL.*")  # macOS system Python + LibreSSL

try:
    import requests
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
except ImportError:
    sys.exit("Missing packages. Run: pip3 install requests cryptography")

HOST = "https://appapi.cp.dyson.com"
HOST_CN = "https://appapi.cp.dyson.cn"
HEADERS = {"User-Agent": "android client"}

# The MyDyson app encrypts LocalCredentials with this fixed key (bytes 1..32) and a zero IV.
_KEY = bytes(range(1, 33))
_IV = bytes(16)


def decrypt_credential(encrypted_b64):
    """LocalCredentials -> apPasswordHash, the MQTT password."""
    decryptor = Cipher(algorithms.AES(_KEY), modes.CBC(_IV)).decryptor()
    raw = decryptor.update(base64.b64decode(encrypted_b64)) + decryptor.finalize()
    raw = raw[: -raw[-1]]  # PKCS#7 unpad
    return json.loads(raw.decode("utf-8"))["apPasswordHash"]


def mqtt_product_type(device):
    """The topic prefix the machine listens on, e.g. 527 + variant E -> 527E for an HP07.

    438/527/358 machines append a variant letter. The cloud gives it in 'variant',
    or it is the 4th character of the firmware version (527EPF.01.02.003.0001).
    """
    pt = (device.get("ProductType") or "").strip()
    if pt not in ("438", "527", "358"):
        return pt
    variant = (device.get("variant") or "").strip().upper()
    version = device.get("Version") or ""
    if not variant and len(version) >= 4 and version.startswith(pt):
        variant = version[3].upper()
    return pt + variant if variant in ("E", "K", "M") else pt


class DysonCloud:
    def __init__(self, host):
        self.host = host
        self.session = requests.Session()
        self.session.headers.update(HEADERS)

    def call(self, method, path, **kwargs):
        try:
            resp = self.session.request(method, self.host + path, timeout=20, **kwargs)
        except requests.RequestException as e:
            sys.exit("Network error talking to Dyson: %s" % e)
        return resp

    def provision(self):
        # The API refuses other calls from this IP until the app-version endpoint is hit.
        resp = self.call("GET", "/v1/provisioningservice/application/Android/version")
        if resp.status_code != 200:
            sys.exit("Dyson API provisioning failed (HTTP %d)" % resp.status_code)

    def request_otp(self, email, country):
        resp = self.call("POST", "/v3/userregistration/email/userstatus",
                         params={"country": country}, json={"email": email})
        if resp.status_code != 200:
            sys.exit("Account lookup failed (HTTP %d): %s" % (resp.status_code, resp.text[:200]))
        status = resp.json().get("accountStatus")
        if status != "ACTIVE":
            sys.exit("MyDyson account status is %r, not ACTIVE. Check the email and --country." % status)

        resp = self.call("POST", "/v3/userregistration/email/auth",
                         params={"country": country, "culture": "en-US"}, json={"email": email})
        if resp.status_code == 429:
            sys.exit("Dyson says too many code requests. Wait a few minutes and try again.")
        if resp.status_code != 200:
            sys.exit("Requesting the email code failed (HTTP %d): %s" % (resp.status_code, resp.text[:200]))
        return resp.json()["challengeId"]

    def verify(self, email, password, challenge_id, otp):
        resp = self.call("POST", "/v3/userregistration/email/verify", json={
            "email": email,
            "password": password,
            "challengeId": challenge_id,
            "otpCode": otp,
        })
        if resp.status_code in (400, 401, 403):
            sys.exit("Login rejected (HTTP %d). Check the password and the code." % resp.status_code)
        if resp.status_code != 200:
            sys.exit("Login failed (HTTP %d): %s" % (resp.status_code, resp.text[:200]))
        body = resp.json()
        self.session.headers["Authorization"] = "Bearer " + body["token"]

    def devices(self):
        self.provision()
        resp = self.call("GET", "/v2/provisioningservice/manifest")
        if resp.status_code != 200:
            sys.exit("Fetching devices failed (HTTP %d): %s" % (resp.status_code, resp.text[:200]))
        return resp.json()


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--country", default="IN", help="two-letter country of the MyDyson account (default IN)")
    ap.add_argument("--email", help="MyDyson account email (prompted if omitted)")
    ap.add_argument("--china", action="store_true", help="use the mainland China API host")
    ap.add_argument("--out", help="also write the results as JSON to this file (mode 600)")
    args = ap.parse_args()

    email = args.email or input("MyDyson email: ").strip()
    cloud = DysonCloud(HOST_CN if args.china else HOST)
    cloud.provision()
    challenge_id = cloud.request_otp(email, args.country.upper())
    print("Dyson has emailed a 6-digit code to %s." % email)
    otp = input("Code: ").strip()
    password = getpass.getpass("MyDyson password: ")
    cloud.verify(email, password, challenge_id, otp)

    results = []
    for d in cloud.devices():
        entry = {
            "name": d.get("Name") or "",
            "serial": d.get("Serial") or "",
            "productType": mqtt_product_type(d),
            "cloudProductType": d.get("ProductType") or "",
            "variant": d.get("variant") or "",
            "firmware": d.get("Version") or "",
            "credential": None,
        }
        if d.get("LocalCredentials"):
            try:
                entry["credential"] = decrypt_credential(d["LocalCredentials"])
            except Exception as e:  # unexpected format: show it rather than crash
                entry["error"] = "could not decrypt LocalCredentials: %s" % e
        else:
            entry["error"] = "no LocalCredentials (lights and some robots have none)"
        results.append(entry)

    if not results:
        print("No machines on this account.")
        return

    for r in results:
        print()
        print("%s  (%s)" % (r["name"] or "Unnamed", r["serial"]))
        print("  MQTT product type : %s   [cloud ProductType %s, variant %s, firmware %s]" % (
            r["productType"] or "?", r["cloudProductType"] or "?", r["variant"] or "-", r["firmware"] or "?"))
        if r["credential"]:
            print("  MQTT username     : %s" % r["serial"])
            print("  MQTT password     : %s" % r["credential"])
        else:
            print("  %s" % r["error"])

    if args.out:
        path = os.path.expanduser(args.out)
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(results, f, indent=2)
        print("\nSaved to %s" % path)


if __name__ == "__main__":
    main()
