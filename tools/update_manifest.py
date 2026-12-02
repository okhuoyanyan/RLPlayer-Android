"""Create android.json next to a signed APK. Never uploads or signs anything."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess


def check_project_path(apk):
    if os.name != "nt" or apk.drive.lower() != "d:":
        return
    checkout = Path(__file__).resolve().parents[1]
    if checkout != Path(checkout.anchor) and apk.is_relative_to(checkout):
        return
    if len(checkout.parents) >= 2:
        project = checkout.parents[1]
        candidates = project / "候选版本"
        if (project != Path(project.anchor) and (project / "AGENTS.md").is_file()
                and candidates.is_dir() and candidates.resolve() == candidates):
            for output in (candidates, project / ".tools"):
                if output.resolve() == output and apk.is_relative_to(output):
                    return
    raise ValueError("D: 上的 APK 必须位于仓库、项目候选版本目录或项目工具目录内")


def certificate_digest(value):
    if not re.fullmatch(r"[0-9a-fA-F]{64}|(?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2}", value):
        raise argparse.ArgumentTypeError("请提供 SHA-256 证书指纹，使用 64 个十六进制字符")
    return value.replace(":", "").lower()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("--test-package", action="store_true")
    parser.add_argument("--release-cert-sha256", type=certificate_digest,
                        help="已发布 APK 的签名证书 SHA-256 指纹")
    args = parser.parse_args()
    if not args.test_package and args.release_cert_sha256 is None:
        parser.error("正式包须提供 --release-cert-sha256")

    apk = args.apk.resolve(strict=True)
    check_project_path(apk)
    size = apk.stat().st_size
    if (not apk.is_file() or not 1 <= size <= 256 * 1024**2
            or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,96}\.apk", apk.name)):
        raise ValueError("Unsupported APK name or size")

    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "35.0.0"
    suffix = ".exe" if os.name == "nt" else ""
    java = Path(os.environ["JAVA_HOME"]) / "bin" / ("java" + suffix)
    report = subprocess.check_output(
        [java, "-jar", tools / "lib" / "apksigner.jar", "verify", "--print-certs",
         "--min-sdk-version", "26", apk.name], cwd=apk.parent
    )
    signers = re.findall(rb"^Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})\r?$",
                         report, re.MULTILINE)
    if len(signers) != 1:
        raise ValueError("APK must have exactly one signing certificate")
    if not args.test_package and b"Android Debug" in report:
        raise ValueError("Release APK must be signed with a release key")
    if args.release_cert_sha256 is not None and signers[0].decode("ascii").lower() != args.release_cert_sha256:
        raise ValueError("APK signing certificate does not match the expected fingerprint")

    metadata = subprocess.check_output(
        [tools / ("aapt" + suffix), "dump", "badging", apk.name], cwd=apk.parent
    ).decode("utf8", "replace")
    package = re.match(r"package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']*)'", metadata)
    allowed = {"org.rlplayer.android.qa", "org.rlplayer.android.dev"} if args.test_package else {"org.rlplayer.android"}
    if not package or package[1] not in allowed:
        raise ValueError("Wrong package")
    version_code = int(package[2])
    version_name = package[3]
    if not 1 <= version_code <= 2_147_483_647 or not re.fullmatch(r"[A-Za-z0-9._+-]{1,60}", version_name):
        raise ValueError("Unsupported APK version code or version name")
    if not args.test_package and "application-debuggable" in metadata:
        raise ValueError("Cannot publish a debuggable release")

    with apk.open("rb") as f:
        digest = hashlib.file_digest(f, "sha256").hexdigest()
    data = dict(packageName=package[1], versionCode=version_code, versionName=version_name,
                apk=apk.name, size=size, sha256=digest)
    output = apk.parent / "android.json"
    with output.open("x", encoding="utf8") as f:
        json.dump(data, f, indent=2)
        f.write("\n")
    print(output)


if __name__ == "__main__":
    main()
