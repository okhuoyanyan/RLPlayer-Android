"""Create and independently check an original 44.1-family stereo DSD64 test tone."""
import argparse
import hashlib
import json
import subprocess
import tempfile
import wave
from pathlib import Path

import numpy as np
from scipy.signal import resample_poly

from verify_dsd64_android import read_dsf


def metrics(path):
    rate, channels, frames, data = read_dsf(path)
    assert rate == 2822400 and channels == 2, (rate, channels)
    assert 9.9 <= frames / rate <= 10.1
    result = {"file": path.name, "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
              "dsdRate": rate, "channels": channels, "samplesPerChannel": frames, "seconds": frames / rate,
              "fileBytes": path.stat().st_size, "padding": "zero", "analysis": []}
    for ch, freq in enumerate((997, 1499)):
        signed = data[ch].astype(np.float32) * 2 - 1
        decoded = resample_poly(signed, 1, 64, window=("kaiser", 10))
        core = decoded[44100:44100 * 9]
        t = np.arange(len(core), dtype=np.float64) / 44100
        tone = lambda f: 2 * abs(np.mean(core * np.exp(2j * np.pi * f * t)))
        fundamental = float(tone(freq))
        rejection = float(20 * np.log10(max(tone((1499, 997)[ch]), 1e-12) / fundamental))
        rms = float(20 * np.log10(np.sqrt(np.mean(core ** 2))))
        assert .025 < fundamental < .30 and rejection < -60
        result["analysis"].append({"frequencyHz": freq, "decodedAmplitudeDbFS": 20 * np.log10(fundamental),
                                   "decodedRmsDbFS": rms, "otherToneRelativeDb": rejection})
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path)
    parser.add_argument("--probe", type=Path, help="Generate with the RLPlayer C++ PCM→DSD64 probe. Omit to validate only.")
    args = parser.parse_args()
    path = args.file.resolve()
    if args.probe:
        if path.exists():
            parser.error("refusing to overwrite the existing target")
        path.parent.mkdir(parents=True, exist_ok=True)
        temp_root = Path(__file__).resolve().parents[1] / ".tools" / "tmp"
        temp_root.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=temp_root, prefix="rlplayer-dsd64-tone-") as work:
            wav = Path(work) / "tone-44k1.wav"
            rate = 44100
            n = np.arange(10 * rate)
            fade = np.sin(np.pi / 2 * np.minimum(1, np.minimum(n, len(n)-1-n)/(rate*.12))) ** 2
            phase = 2 * np.pi * n / rate
            audio = np.column_stack((.125 * np.sin(997*phase), .10 * np.sin(1499*phase))) * fade[:, None]
            with wave.open(str(wav), "wb") as stream:
                stream.setparams((2, 2, rate, 0, "NONE", "not compressed"))
                stream.writeframes(np.round(audio * 32767).astype("<i2").tobytes())
            report = subprocess.run([str(args.probe.resolve()), str(wav), str(path), "0", "poly-sinc-short-2s",
                                     "--dsd-monitor", "64", "--sdm-preset", "poly-sinc-short-2s"],
                                    capture_output=True, check=True, text=True)
            facts = json.loads(report.stdout)
            assert facts["effectiveOrder"] == 5 and facts["overloadCount"] == 0, facts
    print(json.dumps(metrics(path), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
