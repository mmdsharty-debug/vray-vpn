"""Verify every staged application file against the portable zip and extracted NSIS installer."""
from pathlib import Path
import argparse, hashlib, subprocess, tempfile, zipfile

def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").digest()

def verify(root, seven):
    app=root/"package"
    files={p.relative_to(app).as_posix():sha(p) for p in app.rglob("*") if p.is_file()}
    assert "VrayVPN.exe" in files
    with zipfile.ZipFile(next((root/"releases").glob("*-Windows-x64.zip"))) as z:
        assert len(z.infolist())==len(files)
        for name,value in files.items():
            with z.open("VrayVPN/"+name) as stream:
                assert hashlib.file_digest(stream,"sha256").digest()==value,name
    with tempfile.TemporaryDirectory() as output:
        setup=next((root/"releases").glob("*-Setup-x64.exe"))
        subprocess.run([seven,"x","-y","-o"+output,str(setup)],check=True,stdout=subprocess.DEVNULL)
        for name,value in files.items():
            assert sha(Path(output)/name)==value,name
    print("PASS",len(files),"matching files in package, portable and installer")

if __name__=="__main__":
    arg=argparse.ArgumentParser()
    arg.add_argument("out",type=Path)
    arg.add_argument("--seven",default="7z")
    opts=arg.parse_args()
    verify(opts.out,opts.seven)
