"""Compile and run the USB queue replay against the current Android C++ source."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

TESTS = Path(__file__).resolve().parent
USB_SOURCE = TESTS.parent / "app/src/main/cpp/usb_exclusive.cpp"
PLATFORM_HEADERS = {
    "jni.h", "linux/usbdevice_fs.h", "sys/ioctl.h", "sys/stat.h", "sys/sysmacros.h",
    "dirent.h", "fcntl.h", "poll.h", "unistd.h",
}


def find_compiler(override):
    if override is not None:
        selection = shutil.which(override)
        if selection:
            return selection
        raise ValueError(f"Compiler not found: {override}")
    for candidate in ("clang++", "g++"):
        selection = shutil.which(candidate)
        if selection:
            return selection
    if os.name == "nt" and os.environ.get("ProgramFiles"):
        rocm = Path(os.environ["ProgramFiles"]) / "AMD/ROCm"
        for candidate in sorted(rocm.glob("*/bin/clang++.exe"), reverse=True):
            if candidate.is_file():
                return str(candidate)
    raise ValueError("A C++23 clang++ or g++ is required. Set CXX or pass --compiler.")


def expose_product_source(source, output):
    """Supply host stand-ins for headers that require an Android compiler."""
    pattern = re.compile(r"\s*#\s*include\s*<([^>]+)>\s*")
    product = source.read_text(encoding="utf8")
    seen = set()
    lines = []
    for line in product.splitlines(keepends=True):
        match = pattern.fullmatch(line)
        if match and match[1] in PLATFORM_HEADERS:
            seen.add(match[1])
            lines.append("\n")
        else:
            lines.append(line)
    if seen != PLATFORM_HEADERS:
        raise ValueError(f"USB platform includes changed: {', '.join(sorted(PLATFORM_HEADERS ^ seen))}")
    name = source.resolve().as_posix().replace('"', '\\"')
    output.write_text(f'#line 1 "{name}"\n' + "".join(lines), encoding="utf8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--compiler", help="clang++ or g++ executable (defaults to CXX or discovery)")
    parser.add_argument("--source", type=Path, default=USB_SOURCE,
                        help="alternate usb_exclusive.cpp, for example a regression negative control")
    args = parser.parse_args()
    try:
        compiler = find_compiler(args.compiler or os.environ.get("CXX"))
        temp_root = Path(__file__).resolve().parents[1] / ".tools" / "tmp"
        temp_root.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=temp_root, prefix="rlp-usb-urb-") as temp:
            build = Path(temp)
            expose_product_source(args.source, build / "usb_exclusive_under_test.inc")
            exe = build / ("usb_urb_replay.exe" if os.name == "nt" else "usb_urb_replay")
            flags = ["-std=gnu++23", "-O2"] + ([] if os.name == "nt" else ["-pthread"])
            env = dict(os.environ, TEMP=temp, TMP=temp, TMPDIR=temp)
            subprocess.run([compiler, *flags, "-I", str(build), str(TESTS / "UsbUrbReplay.cpp"),
                            "-o", str(exe)], check=True, timeout=90, env=env)
            return subprocess.run([str(exe)], timeout=35, env=env).returncode
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"USB replay could not complete: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
