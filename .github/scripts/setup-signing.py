#!/usr/bin/env python3
"""One-time APK signing initialization for LoranaAurelia/DiscordAutoTranslate.

Requires Python 3.8+, JDK (keytool), and authenticated GitHub CLI (gh).
The private key and password are never committed or printed.
"""
import argparse
import base64
import getpass
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

REPO = "LoranaAurelia/DiscordAutoTranslate"
API = f"repos/{REPO}/actions"
PIN_NAME = "SIGNING_CERT_SHA256"
REQUIRED = {"KEYSTORE_BASE64", "KEYSTORE_PASSWORD", "KEY_ALIAS"}


def run(*args, capture=False, data=None, env=None):
    result = subprocess.run(args, input=data, stdout=subprocess.PIPE if capture else None,
                            env=env, check=True)
    return result.stdout if capture else None


def api_lines(resource, query):
    raw = run("gh", "api", "--paginate", f"{API}/{resource}?per_page=100",
              "--jq", query, capture=True)
    return raw.decode("utf-8").splitlines()


def read_pin():
    values = api_lines("variables", '.variables[] | select(.name == "SIGNING_CERT_SHA256") | .value')
    if not values:
        return None
    if len(values) != 1 or not re.fullmatch(r"[0-9a-fA-F]{64}", values[0].strip()):
        raise RuntimeError("Existing certificate pin is invalid; refusing to replace it.")
    return values[0].strip().lower()


def set_secret(name, value):
    run("gh", "secret", "set", name, "-R", REPO, "--app", "actions", data=value)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--keystore", type=Path, default=Path.home() / ".dat-signing" / "release.jks",
                        help="Permanent private key backup (default: ~/.dat-signing/release.jks)")
    parser.add_argument("--alias", default="dat-release")
    parser.add_argument("--no-build", action="store_true", help="Configure signing without dispatching CI")
    args = parser.parse_args()
    key = args.keystore.expanduser().absolute()
    alias = args.alias
    if not re.fullmatch(r"[A-Za-z0-9_-]+", alias):
        raise RuntimeError("Use an alphanumeric alias (hyphens and underscores are allowed).")
    for tool in ("gh", "keytool"):
        if shutil.which(tool) is None:
            raise RuntimeError(f"Missing {tool}. Install GitHub CLI and a JDK (17+).")
    run("gh", "auth", "status", "--hostname", "github.com")

    pin = read_pin()
    existing = REQUIRED.intersection(api_lines("secrets", ".secrets[].name"))
    has_key = key.is_file()
    if key.exists() and not has_key:
        raise RuntimeError(f"Keystore path is not a regular file: {key}")
    if not pin and existing:
        raise RuntimeError("Signing secrets already exist without a certificate pin. Verify and pin the existing certificate; do not replace its key.")
    if pin and not has_key:
        raise RuntimeError("A certificate is already pinned. Restore the original keystore backup; do not generate a new key.")

    password = getpass.getpass("Keystore password (16-128 ASCII letters/digits/hyphens/underscores): ")
    if not re.fullmatch(r"[A-Za-z0-9_-]{16,128}", password):
        raise RuntimeError("Use a strong password of 16-128 permitted characters.")
    if not has_key and getpass.getpass("Confirm password: ") != password:
        raise RuntimeError("Passwords do not match.")

    env = dict(os.environ, DAT_KEYSTORE_PASSWORD=password)
    os.umask(0o077)
    if not has_key:
        key.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=".dat-key-", dir=key.parent) as tempdir:
            temp = Path(tempdir) / "release.jks"
            run("keytool", "-genkeypair", "-storetype", "JKS", "-keystore", str(temp),
                "-alias", alias, "-keyalg", "RSA", "-keysize", "3072",
                "-sigalg", "SHA256withRSA", "-validity", "10000",
                "-dname", "CN=DiscordAutoTranslate LoranaAurelia",
                "-storepass:env", "DAT_KEYSTORE_PASSWORD",
                "-keypass:env", "DAT_KEYSTORE_PASSWORD", env=env)
            # Atomic no-overwrite publication; never replace an existing backup.
            os.link(temp, key)
    if os.name == "posix":
        key.chmod(0o600)

    cert = run("keytool", "-exportcert", "-keystore", str(key), "-alias", alias,
               "-storepass:env", "DAT_KEYSTORE_PASSWORD", capture=True, env=env)
    fingerprint = hashlib.sha256(cert).hexdigest()
    # Confirm that the alias is backed by a usable private key with this password.
    run("keytool", "-certreq", "-keystore", str(key), "-alias", alias,
        "-storepass:env", "DAT_KEYSTORE_PASSWORD", "-keypass:env", "DAT_KEYSTORE_PASSWORD",
        capture=True, env=env)

    # Recheck immediately before modifying any repository state.
    current = read_pin()
    if current is not None and current != fingerprint:
        raise RuntimeError("Certificate differs from pinned identity. No secrets were changed.")
    if pin is not None and current != pin:
        raise RuntimeError("Repository certificate pin changed during setup. Aborting.")
    if current is None:
        if REQUIRED.intersection(api_lines("secrets", ".secrets[].name")):
            raise RuntimeError("Signing secrets appeared during setup. Aborting without replacing them.")
        # Create-only API: an existing pin cannot be overwritten even if another setup races.
        run("gh", "api", "--method", "POST", f"{API}/variables",
            "-f", f"name={PIN_NAME}", "-f", f"value={fingerprint}", capture=True)
    if read_pin() != fingerprint:
        raise RuntimeError("Could not verify the pinned certificate. No secrets were changed.")

    # gh encrypts these values for GitHub; stdin avoids secrets in command arguments.
    set_secret("KEYSTORE_BASE64", base64.b64encode(key.read_bytes()))
    set_secret("KEYSTORE_PASSWORD", password.encode("utf-8"))
    set_secret("KEY_ALIAS", alias.encode("utf-8"))

    print(f"Pinned SHA-256: {fingerprint}")
    print(f"Keep a secure offline backup of {key} and its password.")
    if not args.no_build:
        run("gh", "workflow", "run", "build.yml", "-R", REPO, "--ref", "main",
            "-f", "build_type=Debug")
    print(f"Signing configured. Actions: https://github.com/{REPO}/actions")


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        print(f"Command failed (exit {error.returncode}). Resolve the error and rerun with the SAME keystore.", file=sys.stderr)
        sys.exit(1)
    except (OSError, RuntimeError, KeyboardInterrupt, EOFError) as error:
        print(f"Setup stopped: {error}", file=sys.stderr)
        sys.exit(1)
