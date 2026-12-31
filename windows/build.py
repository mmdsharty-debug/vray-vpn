"""Build the Windows x64 program from source using Go, Python 3.11+ and Rust and MinGW-w64."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.request
import zipfile

from release import package

root = Path(__file__).resolve().parent
assets = json.loads((root / "assets.lock.json").read_text())


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def fetch(cache, name):
    entry = assets[name]
    path = cache / name
    if path.exists() and digest(path) == entry["sha256"]:
        return path
    print("Fetching", name, flush=True)
    with tempfile.NamedTemporaryFile(dir=cache, delete=False) as f:
        tmp = Path(f.name)
        with urllib.request.urlopen(entry["url"], timeout=180) as response:
            shutil.copyfileobj(response, f)
    if digest(tmp) != entry["sha256"]:
        tmp.unlink()
        raise RuntimeError("Checksum mismatch for " + name)
    tmp.replace(path)
    return path


def unpack(z, dest, files):
    with zipfile.ZipFile(z) as archive:
        for name, target in files.items():
            matches = [k for k in archive.namelist() if k.split("/")[-1] == name]
            if len(matches) != 1:
                raise RuntimeError(f"Expected one {name} in {z.name}")
            with archive.open(matches[0]) as src, (dest / target).open("wb") as out:
                shutil.copyfileobj(src, out)


def build(cache, out, installer):
    cache.mkdir(parents=True, exist_ok=True)
    out.mkdir(parents=True, exist_ok=True)
    if (out / "package").exists():
        raise SystemExit(
            "Choose an empty output folder. The package folder already exists."
        )
    app = out / "package"
    engine = app / "engine"
    engine.mkdir(parents=True)
    with tempfile.TemporaryDirectory(dir=out) as tmp:
        tmp = Path(tmp)
        print("Compiling GUI", flush=True)
        # The Windows icon and DPI manifest resource are checked in.
        subprocess.run(
            [
                "go",
                "build",
                "-buildvcs=false",
                "-trimpath",
                "-tags",
                "desktop,production",
                "-ldflags",
                "-s -w -H windowsgui",
                "-o",
                str(app / "VrayVPN.exe"),
                ".",
            ],
            cwd=root,
            check=True,
            env={
                **os.environ,
                "GOOS": "windows",
                "GOARCH": "amd64",
                "CGO_ENABLED": "0",
            },
        )
        print("Compiling the Rust converter", flush=True)
        target = "x86_64-pc-windows-gnu"
        target_dir = Path(os.environ.get("CARGO_TARGET_DIR", str(tmp / "rust"))).resolve()
        subprocess.run(
            ["cargo", "build", "--release", "--locked", "--target", target,
             "--target-dir", str(target_dir)],
            cwd=root / "converter", check=True,
        )
        shutil.copy2(target_dir / target / "release" / "vray-converter.exe", engine)
        unpack(
            fetch(cache, "Xray-windows-64.zip"),
            engine,
            {
                "xray.exe": "xray.exe",
                "geoip.dat": "geoip.dat",
                "geosite.dat": "geosite.dat",
                "wintun.dll": "wintun.dll",
                "LICENSE": "LICENSE-Xray",
                "LICENSE-Wintun": "LICENSE-Wintun",
            },
        )
        unpack(
            fetch(cache, "sing-box-1.14.9-windows-amd64.zip"),
            engine,
            {"sing-box.exe": "sing-box.exe", "LICENSE": "LICENSE-sing-box"},
        )
        unpack(
            fetch(cache, "usque_5.0.0_windows_amd64.zip"),
            engine,
            {"usque.exe": "usque.exe", "LICENSE.md": "LICENSE-Usque"},
        )
    package(out, installer)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--cache", type=Path, default=root / ".assets")
    parser.add_argument("--output", type=Path, default=root / "out")
    parser.add_argument("--installer", action="store_true")
    args = parser.parse_args()
    build(args.cache.resolve(), args.output.resolve(), args.installer)
