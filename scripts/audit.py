"""Check tracked content and optionally the final APK. Never prints matched values."""
import argparse
from pathlib import Path
import re
import subprocess
import zipfile

PATTERNS = {
    "Google client ID": rb"[0-9]{5,}-[a-z0-9]{16,}\.apps\.googleusercontent\.com",
    "Google API key": rb"AIza[0-9A-Za-z_-]{35}",
    "Google credential": rb"(?:ya29\.|GOCSPX-)[a-zA-Z0-9_-]{16,}",
    # A bare 1// also occurs inside binary font data in NSH's x86 runtime.
    "Google refresh token": rb"(?<![a-zA-Z0-9_./+-])1//[a-zA-Z0-9_-]{16,}",
    "GitHub credential": rb"(?:gh[pousr]_|github_pat_)[a-zA-Z0-9_]{30,}",
    "Private key": rb"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----",
    "Credential field": rb'(?i)"(?:client_secret|refresh_token|private_key)"\s*:\s*"[^"]{8,}"',
    "Windows home path": rb"(?i)[a-z]:[\\/]users[\\/][\w-]+[\\/]",
}
BAD_FILES = re.compile(r"(?i)(^|/)(\.env(?:\..*)?|local\.properties|google-services\.json|rclone\.conf|[^/]*\.(?:jks|p12|pem|keystore|key|apk|aab|aar|log|db|zip)|(?:client_secret|oauth)[^/]*\.json)$")
findings = []


def check(name, data):
    if BAD_FILES.search(name):
        findings.append((name, "restricted file"))
    for label, pattern in PATTERNS.items():
        if re.search(pattern, data):
            findings.append((name, label))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--apk-only", action="store_true")
    args = parser.parse_args()
    if not args.apk_only:
        tracked = subprocess.check_output(["git", "ls-files", "-z"]).decode("utf-8").split("\0")
        for name in filter(None, tracked):
            check(name, Path(name).read_bytes())
        print("Scanned", len(tracked)-1, "tracked files")
    if args.apk:
        with zipfile.ZipFile(args.apk) as apk:
            for name in apk.namelist():
                check(name, apk.read(name))
            for asset in ("assets/nsh/bundle.nshc", "assets/runtime/agent.py", "assets/runtime/catalog.json",
                          "assets/runtime/panel.js", "assets/LICENSE", "assets/THIRD_PARTY_NOTICES.md"):
                if asset not in apk.namelist():
                    findings.append((asset, "missing asset"))
            print("Scanned", len(apk.namelist()), "APK entries")
    for name, reason in findings:
        print(name, reason)
    if findings:
        raise SystemExit(1)
    print("No matching credentials or restricted files detected")


if __name__ == "__main__":
    main()
