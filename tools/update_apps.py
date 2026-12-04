"""Keeps CinemaHQ and SportzX current on the family's TV boxes and phones, over ADB from this PC.

    python tools/update_apps.py            # check + install where needed
    python tools/update_apps.py --dry-run  # only report

Safety rules (an app update can't be allowed to sneak in a different app):
  * CinemaHQ comes only from its official GitHub releases (Inside4ndroid/Cinema-HQ, asset
    release.apk), and SportzX only from a copy already installed on one of our devices (its
    website is a download mirror we don't trust).
  * Every APK must be signed by the pinned developer certificate below, or it's refused.
  * A device that is showing or playing the app right now is skipped (installing would close it);
    the next run catches it.
  * Re-asserts what the family wants on Shields: Play Protect's install checks off (they kept
    disabling/uninstalling sideloaded apps), and the apps enabled.

Devices and which apps they get are in DEVICES. Run nightly by Task Scheduler ("HeyTV app updates").
"""
from __future__ import annotations

import json
import pathlib
import re
import shutil
import subprocess
import sys
import urllib.request

# Task Scheduler runs without the shell PATH: find adb on PATH, in the SDK, or in the scrcpy package.
ADB = shutil.which("adb") or str(next(iter(sorted(
    list(pathlib.Path.home().glob("AppData/Local/Android/Sdk/platform-tools/adb.exe")) +
    list(pathlib.Path.home().glob("AppData/Local/Microsoft/WinGet/Packages/Genymobile.scrcpy_*/scrcpy-win64-*/adb.exe")), reverse=True)), "adb"))
APKSIGNER = str(next(iter(sorted(pathlib.Path.home().glob("AppData/Local/Android/Sdk/build-tools/*/apksigner.bat"), reverse=True)), "apksigner"))
CACHE = pathlib.Path.home() / "Downloads" / "heytv-app-updates"

APPS = {
    "cinemahq": {
        "package": "com.app.mlounge",
        # Inside4ndroid Studios / Robert Ward (verified 2026-12-01; lookalike repos exist).
        "cert": "49b193240ab845858c7f54d22264d70e05ad1d82070ef7ea0941b180c2147eb0",
        "github": "Inside4ndroid/Cinema-HQ",
        "asset": "release.apk",
    },
    "sportzx": {
        "package": "com.sportzx.live",
        "cert": "1676ec7db4771b0d826d70369b579684b182d2c0133be041bdd55f5d6d79a98b",
        "github": None,  # newest copy already on one of our devices
    },
}

# serial / address -> (name, apps). Wireless-debugging phones are found by their mDNS serial prefix.
DEVICES = [
    ("192.168.0.40:5555", "Upstairs (Dad's) Shield", ["cinemahq", "sportzx"]),
    ("192.168.0.41:5555", "Screen Shield", ["cinemahq", "sportzx"]),
    ("100.77.40.66:5555", "Ames Shield", ["cinemahq", "sportzx"]),
    ("100.85.147.90:5555", "Faddi Shield", ["cinemahq"]),
    ("adb-R5CR20N23HW", "Asad's S21", ["cinemahq"]),
]


def sh(*args: str, timeout: int = 120) -> str:
    r = subprocess.run(list(args), capture_output=True, text=True, timeout=timeout)
    return (r.stdout or "") + (r.stderr or "")


def serial_for(prefix: str) -> str | None:
    for line in sh(ADB, "devices").splitlines():
        s = line.split("\t")[0]
        if line.endswith("\tdevice") and s.startswith(prefix):
            return s
    if ":" in prefix:  # TCP device that dropped: try to reconnect
        sh(ADB, "connect", prefix, timeout=15)
        return prefix if f"{prefix}\tdevice" in sh(ADB, "devices") else None
    return None


def vtuple(v: str | None) -> tuple[int, ...]:
    return tuple(int(x) for x in re.findall(r"\d+", v or "0"))


def installed_version(serial: str, pkg: str) -> str | None:
    m = re.search(r"versionName=(\S+)", sh(ADB, "-s", serial, "shell", f"dumpsys package {pkg} | grep -m1 versionName"))
    return m.group(1) if m else None


def apk_cert(path: pathlib.Path) -> str | None:
    m = re.search(r"SHA-256 digest: ([0-9a-f]{64})", sh(APKSIGNER, "verify", "--print-certs", str(path)))
    return m.group(1) if m else None


def apk_version(path: pathlib.Path) -> str | None:
    aapt = next(iter(sorted(pathlib.Path.home().glob("AppData/Local/Android/Sdk/build-tools/*/aapt.exe"), reverse=True)), None)
    if aapt:
        m = re.search(r"versionName='([^']+)'", sh(str(aapt), "dump", "badging", str(path)))
        if m:
            return m.group(1)
    return None


def busy(serial: str, pkg: str) -> bool:
    """True when the app is on screen or playing (installing would close it)."""
    front = sh(ADB, "-s", serial, "shell", "dumpsys activity activities | grep -m1 mResumedActivity")
    awake = "Awake" in sh(ADB, "-s", serial, "shell", "dumpsys power | grep -m1 mWakefulness=")
    return awake and pkg in front


def latest_cinemahq() -> pathlib.Path | None:
    app = APPS["cinemahq"]
    rel = json.loads(urllib.request.urlopen(f"https://api.github.com/repos/{app['github']}/releases/latest", timeout=20).read())
    tag = rel["tag_name"].lstrip("v")
    asset = next((a for a in rel["assets"] if a["name"] == app["asset"]), None)
    if not asset:
        print(f"cinemahq: release {tag} has no {app['asset']}")
        return None
    out = CACHE / f"cinemahq-{tag}.apk"
    if not out.exists():
        print(f"cinemahq: downloading {tag} from GitHub")
        CACHE.mkdir(parents=True, exist_ok=True)
        tmp = out.with_suffix(".part")
        urllib.request.urlretrieve(asset["browser_download_url"], tmp)
        tmp.rename(out)
    return out


def newest_sportzx(serials: list[str]) -> pathlib.Path | None:
    """Pulls the highest SportzX version installed anywhere in the fleet."""
    best = None
    for s in serials:
        v = installed_version(s, APPS["sportzx"]["package"])
        if v and (best is None or vtuple(v) > vtuple(best[1])):
            best = (s, v)
    if not best:
        return None
    out = CACHE / f"sportzx-{best[1]}.apk"
    if not out.exists():
        CACHE.mkdir(parents=True, exist_ok=True)
        path = sh(ADB, "-s", best[0], "shell", "pm path " + APPS["sportzx"]["package"]).splitlines()[0].replace("package:", "").strip()
        sh(ADB, "-s", best[0], "pull", path, str(out), timeout=300)
    return out


def main() -> int:
    dry = "--dry-run" in sys.argv
    online = [(serial_for(p), name, apps) for p, name, apps in DEVICES]
    for (s, name, _), (p, _, _) in zip(online, DEVICES):
        if not s:
            print(f"{name}: offline ({p}), skipped")
    online = [d for d in online if d[0]]

    sources: dict[str, pathlib.Path | None] = {}
    try:
        sources["cinemahq"] = latest_cinemahq()
    except Exception as e:  # noqa: BLE001 - report and carry on with SportzX
        print(f"cinemahq: GitHub check failed: {e}")
        sources["cinemahq"] = None
    sources["sportzx"] = newest_sportzx([s for s, _, apps in online if "sportzx" in apps])

    for app, path in sources.items():
        if path is None:
            continue
        cert = apk_cert(path)
        if cert != APPS[app]["cert"]:
            print(f"{app}: REFUSED {path.name}: signed by {cert}, expected {APPS[app]['cert']}")
            sources[app] = None
        else:
            print(f"{app}: {path.name} (v{apk_version(path)}) signature OK")

    changed = 0
    for s, name, apps in online:
        if "Shield" in name and not dry:  # family rule: Play Protect install checks stay off
            sh(ADB, "-s", s, "shell", "settings put global package_verifier_enable 0; settings put global verifier_verify_adb_installs 0")
        for app in apps:
            path = sources.get(app)
            pkg = APPS[app]["package"]
            have = installed_version(s, pkg)
            want = apk_version(path) if path else None
            if path is None or (have and vtuple(have) >= vtuple(want)):
                print(f"{name}: {app} {have or 'not installed'} - up to date" if path else f"{name}: {app} {have} - no trusted source")
                if have and not dry:
                    sh(ADB, "-s", s, "shell", f"pm enable {pkg}")
                continue
            if busy(s, pkg):
                print(f"{name}: {app} {have} -> {want} postponed (in use)")
                continue
            if dry:
                print(f"{name}: {app} {have or 'not installed'} -> {want} (dry run)")
                continue
            res = sh(ADB, "-s", s, "install", "-r", str(path), timeout=600).strip().splitlines()
            ok = bool(res) and res[-1].startswith("Success")
            sh(ADB, "-s", s, "shell", f"pm enable {pkg}")
            print(f"{name}: {app} {have or 'not installed'} -> {want}: {'installed' if ok else 'FAILED ' + (res[-1] if res else '')}")
            changed += ok
    print(f"\n{changed} update(s) installed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
