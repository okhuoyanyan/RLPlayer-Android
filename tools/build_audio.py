"""Build a protocol-free subset of FFmpeg for local media. Uses the pinned PC source archive."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SHA = "7f607a00dd0d28a729d5a4811205812eef01cf6ef6155025febb6f36a9062d52"
RELEASE = "ffmpeg-9.0"
NDK = "27.0.12077973"
DEMUX = "ape,wv,flac,wav,mp3,mov,ogg,asf,matroska,aiff,aac,tta,dsf,iff,mlp,truehd,caf,mpegps"
MUX = "flac,wav,mp3,ipod,ogg,opus,asf,wv"
DEC = ("ape,wavpack,flac,alac,mp3float,mp2float,aac,opus,vorbis,wmav1,wmav2,wmapro,wmalossless,"
       "tta,mlp,truehd,ac3,eac3,dca,pcm_s16le,pcm_s24le,pcm_s32le,pcm_s16be,pcm_s24be,pcm_s32be,"
       "pcm_f32le,pcm_f64le,pcm_f32be,pcm_f64be,pcm_u8,pcm_s8,pcm_dvd")
OPTIONS = [
    "--arch=aarch64", "--target-os=android", "--enable-cross-compile", "--enable-pic", "--enable-small",
    "--disable-everything", "--disable-autodetect", "--disable-network", "--disable-doc",
    "--disable-programs", "--disable-avfilter", "--disable-swscale", "--disable-avdevice", "--enable-swresample",
    "--disable-debug", "--disable-symver", "--disable-shared", "--enable-static", "--enable-zlib",
    "--enable-decoder="+DEC, "--enable-encoder=flac", "--enable-demuxer="+DEMUX, "--enable-muxer="+MUX,
    "--enable-parser=flac,mpegaudio,vorbis,opus,aac,mlp,ac3,dca,mjpeg,png",
    "--cc=clang --target=aarch64-linux-android26", "--cxx=clang++ --target=aarch64-linux-android26",
    "--ar=llvm-ar", "--nm=llvm-nm", "--ranlib=llvm-ranlib", "--strip=llvm-strip",
    "--extra-cflags=-fPIC -ffunction-sections -fdata-sections",
]

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("archive", type=Path, help="https://ffmpeg.org/releases/ffmpeg-9.0.tar.xz")
    args = parser.parse_args()
    archive = args.archive.resolve(strict=True)
    if hashlib.sha256(archive.read_bytes()).hexdigest() != SHA:
        raise SystemExit("FFmpeg archive checksum mismatch")
    ndk = Path(os.environ["ANDROID_HOME"]) / "ndk" / NDK
    windows = os.name == "nt"
    platform = "windows-x86_64" if windows else "linux-x86_64"
    llvm = ndk / "toolchains/llvm/prebuilt" / platform / "bin"
    if not llvm.is_dir():
        raise SystemExit("Missing pinned NDK")
    env = os.environ.copy()
    if windows:
        git = Path(shutil.which("git")).resolve().parents[1] / "usr/bin"
        make = ndk / "prebuilt" / platform / "bin/make.exe"
        if os.environ.get("RLP_MSYS_BIN"):
            git = Path(os.environ["RLP_MSYS_BIN"]).resolve(strict=True)
            make = git / "make.exe"
        shell = str(git / "sh.exe")
        env["PATH"] = os.pathsep.join([str(llvm),str(git),env["PATH"]])
    else:
        shell, make = "sh","make"
        env["PATH"] = os.pathsep.join([str(llvm),env["PATH"]])
    dest = ROOT / ".tools/ffmpeg"
    scratch = ROOT / ".tools/tmp"
    for p in (dest,scratch):
        if p.resolve()!=p:
            raise SystemExit("Redirected build directory")
        p.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="audio-",dir=scratch) as tmp:
        work = Path(tmp)
        src = work / RELEASE
        for k in ("TEMP","TMP","TMPDIR"):
            env[k]=work.as_posix()
        with tarfile.open(archive) as data:
            data.extractall(work,filter="data")
        def run(cmd):
            subprocess.run(cmd,cwd=src,env=env,check=True)
        try:
            opts = list(OPTIONS)
            if windows:
                env["TMPDIR"] = "/"+work.drive[0].lower()+work.as_posix()[2:]
                if not shutil.which("gcc"):
                    opts.append("--host-cc=clang --target=x86_64-pc-windows-msvc")
            run([shell, "configure", *opts])
        except subprocess.CalledProcessError:
            log=src/"ffbuild/config.log"
            if log.is_file():print(log.read_text(errors="replace")[-2500:])
            raise
        libs=("avformat","avcodec","swresample","avutil")
        run([str(make),"-j"+str(min(8,os.cpu_count() or 2)), *["lib"+s+"/lib"+s+".a" for s in libs]])
        for s in libs:
            folder=src/("lib"+s)
            out=dest/"include"/folder.name
            out.mkdir(parents=True,exist_ok=True)
            for header in folder.glob("*.h"):shutil.copy(header,out)
            shutil.copy(folder/("lib"+s+".a"),dest)
        notice=dest/"assets/licenses/ffmpeg"
        notice.mkdir(parents=True,exist_ok=True)
        for name in ("COPYING.LGPLv2.1","LICENSE.md","CREDITS"):
            shutil.copy(src/name,notice)
        (notice/"SOURCE.txt").write_text("FFmpeg 9.0, https://ffmpeg.org/releases/ffmpeg-9.0.tar.xz\nSHA-256 "+SHA+
                "\nUnmodified source. See tools/build_audio.py for configuration and relinking.\n", encoding="utf-8")
    print("Audio libraries ready")

if __name__ == "__main__":
    main()
