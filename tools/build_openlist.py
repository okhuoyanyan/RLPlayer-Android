"""Build the optional, source-distributed OpenList ARM64 module. Go and NDK must already be installed."""
from pathlib import Path
import argparse
import hashlib
import os
import platform
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
cli = argparse.ArgumentParser()
cli.add_argument("--go", default=shutil.which("go"))
args = cli.parse_args()
if not args.go:
    cli.error("Specify a local Go 1.27.3 binary with --go")
go = Path(args.go).resolve(strict=True)
site = {"Windows":"windows-x86_64","Linux":"linux-x86_64","Darwin":"darwin-x86_64"}[platform.system()]
bin_dir = Path(os.environ["ANDROID_HOME"]) / "ndk/27.0.12077973/toolchains/llvm/prebuilt" / site / "bin"
compiler = str(bin_dir / ("clang.exe" if os.name=="nt" else "clang"))
cache = root/".tools/rlcloud"
src = root/"cloudcore"
scratch = root/".tools/tmp"
jni = cache/"jniLibs/arm64-v8a/librlcloud.so"
assets = cache/"assets/licenses/openlist"
for d in (cache,scratch,jni.parent,assets,cache/"gopath",cache/"gocache"):
    if d.resolve()!=d:
        raise ValueError("Build directories must stay in the checkout")
    d.mkdir(parents=True,exist_ok=True)
with tempfile.TemporaryDirectory(dir=scratch,prefix="rlcloud-") as temp:
    env=dict(os.environ)
    env.update(GOOS="android",GOARCH="arm64",CGO_ENABLED="1",GOENV="off",GOWORK="off",GOFLAGS="",
               GOTOOLCHAIN="local",GOROOT=str(go.parent.parent),GOTELEMETRY="off",
               GOPATH=str(cache/"gopath"),GOMODCACHE=str(cache/"gopath/pkg/mod"),GOCACHE=str(cache/"gocache"),
               GOPROXY=env.get("GOPROXY","https://goproxy.cn|https://goproxy.io|https://proxy.golang.org"),
               CC='"'+compiler+'" --target=aarch64-linux-android26',
               CGO_LDFLAGS="-Wl,-z,max-page-size=16384",GOTMPDIR=temp,TMPDIR=temp,TMP=temp,TEMP=temp,
               PATH=str(bin_dir)+os.pathsep+env.get("PATH",""))
    def call(*argv):
        return subprocess.check_output([go,*argv],cwd=src,env=env,text=True,encoding="utf-8")
    if call("version").split()[2]!="go1.27.3":
        raise ValueError("Use Go 1.27.3 to match the release")
    dest=Path(temp)/jni.name
    call("build","-p","4","-mod=readonly","-trimpath","-buildvcs=false","-buildmode=c-shared","-ldflags",
         "-s -w","-o",str(dest),"./rlcloud")
    fmt="{{if .Module}}{{if not .Module.Main}}{{.Module.Path}} {{.Module.Version}}\t{{.Module.Dir}}{{end}}{{end}}"
    entries=sorted(set(call("list","-mod=readonly","-deps","-f",fmt,"./rlcloud").splitlines())-{""})
    lines=["Go 1.27.3", (go.parent.parent/"LICENSE").read_text("utf8")]
    missing=[]
    for entry in entries:
        ident, directory=entry.split("\t")
        notices=[p for p in Path(directory).iterdir() if p.is_file() and
                 p.name.upper().startswith(("LICENSE","LICENCE","COPYING","COPYRIGHT","NOTICE","PATENTS"))]
        if not notices:
            missing.append(ident)
        lines.extend(["","==== "+ident+" ===="])
        for p in sorted(notices):
            lines.extend([p.name,p.read_text("utf-8",errors="replace")])
    (assets/"dependencies.txt").write_text("\n".join(lines),encoding="utf8")
    for f in ("LICENSE","NOTICE.txt"):
        shutil.copyfile(src/f,assets/f)
    os.replace(dest,jni)
    print("Dependencies",len(entries),"without top-level notice",missing)
    print("ARM64",jni.stat().st_size,hashlib.sha256(jni.read_bytes()).hexdigest())
