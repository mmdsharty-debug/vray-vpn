"""Package an assembled application directory with the notices and a per-user installer."""

from pathlib import Path
import argparse, shutil, subprocess, zipfile, os

root = Path(__file__).resolve().parent


def package(out, installer=False):
    app = out / "package"
    assert (app / "VrayVPN.exe").is_file()
    assert (app / "engine/vray-converter.exe").is_file()
    shutil.copytree(root / "notices", app / "notices", dirs_exist_ok=True)
    shutil.copy2(root / "START-FA.txt", app)
    files = sorted(x for x in app.rglob("*") if x.is_file())
    rel = out / "releases"
    rel.mkdir(exist_ok=True)
    if installer:

        def target(path):
            return str(path.relative_to(app)).replace("/", "\\")

        dirs = sorted(
            (p for p in app.rglob("*") if p.is_dir()), key=lambda p: (-len(p.parts), p.as_posix())
        )
        with (out / "uninstall-files.nsh").open("w", encoding="utf-8") as f:
            for p in files:
                f.write('Delete "$INSTDIR\\' + target(p) + '"\n')
            for p in dirs:
                f.write('RMDir "$INSTDIR\\' + target(p) + '"\n')
        shutil.copy2(root / "installer.nsi", out / "installer.nsi")
        shutil.copy2(root / "previous-runtime.nsh", out / "previous-runtime.nsh")
        subprocess.run(["makensis", "-V2", "installer.nsi"], cwd=out, check=True, env={**os.environ,"SOURCE_DATE_EPOCH":"1767225600","TZ":"UTC"})
        name = "VrayVPN-1.9.99-R7-Setup-x64.exe"
        os.replace(out / name, rel / name)
    z = rel / "VrayVPN-1.9.99-R7-Windows-x64.zip"
    with zipfile.ZipFile(z, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as f:
        for p in files:
            info = zipfile.ZipInfo("VrayVPN/" + p.relative_to(app).as_posix(), (2026, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            f.writestr(info, p.read_bytes(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=6)
    with zipfile.ZipFile(z) as f:
        assert f.testzip() is None
        print(z, len(files), "files", z.stat().st_size, "bytes")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("out", type=Path)
    parser.add_argument("--installer", action="store_true")
    args = parser.parse_args()
    package(args.out.resolve(), args.installer)
