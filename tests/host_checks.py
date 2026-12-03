"""Run offline JVM checks after compiling the debug app. Never use phone accounts."""
from pathlib import Path
import hashlib
import os
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1]
json_jar = Path(sys.argv[1]).resolve()
assert hashlib.sha256(json_jar.read_bytes()).hexdigest() == "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed"
classes = root / "app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
android = Path(os.environ["ANDROID_HOME"]) / "platforms/android-35/android.jar"
java = Path(os.environ["JAVA_HOME"]) / "bin"
assert classes.is_dir() and android.is_file()
tests = [
    "OpenListGrantChecks", "LocalLyricsContract", "CueTimelineContract", "EqPresetTextChecks",
    "QueueTransitionContract", "RlNetFramesChecks", "SharedOutputClockContract",
    "DspHintSessionContract", "ProcessedDsdStartupPolicyContract",
    "HeadphoneCatalogContract", "DspHintGpuStartupContract", "ReceiverSoapChecks", "BatchFilesChecks",
]
scratch = root / ".tools/tmp"
assert scratch.resolve() == scratch
scratch.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(dir=scratch, prefix="host-checks-") as out:
    cp = os.pathsep.join(map(str, (out, classes, json_jar, android)))
    subprocess.run([java/"javac", "-encoding", "UTF-8", "-cp", cp, "-d", out]
                   + [root/"tests"/(t+".java") for t in tests], check=True, cwd=root)
    for name in tests:
        args = [root/"app/src/main/assets/headphone-opra"] if name == "HeadphoneCatalogContract" else []
        subprocess.run([java/"java", "-ea", "-cp", cp, "org.rlplayer.android."+name, *args],
                       check=True, cwd=root)
print("PASS", len(tests), "offline JVM checks")
