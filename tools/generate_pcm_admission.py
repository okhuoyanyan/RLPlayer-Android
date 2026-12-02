"""Generate the PCM admission header from completed two-signal Android reports."""
import argparse
import json
from pathlib import Path

from verify_pcm_mega import PAIRS

BASE_PAIRS = ((44100, 88200), (48000, 96000), (44100, 176400), (48000, 192000),
              (44100, 352800), (48000, 384000), (88200, 176400), (96000, 192000),
              (88200, 352800), (96000, 384000), (176400, 352800), (192000, 384000))


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def atomic_text(path, text):
    pending = path.with_suffix(".writing")
    pending.write_text(text, encoding="utf-8")
    pending.replace(path)


def main():
    arg = argparse.ArgumentParser(description=__doc__)
    for key in ("base", "high-source", "header", "summary"):
        arg.add_argument(f"--{key}", type=Path, required=True)
    arg.add_argument("reports", nargs="+", type=Path)
    args = arg.parse_args()
    base = load(args.base)
    high = load(args.high_source)
    names = base["catalog"]
    assert names == high["catalog"] and len(set(names)) == 79
    policies = {f"{a}:{b}": base["admissionByOutputRate"][str(b)] for a, b in BASE_PAIRS[:6]}
    policies.update(high["admission"])
    for report in args.reports:
        source = load(report)
        assert source["catalog"] == names
        for pair, policy in source["admission"].items():
            if pair in policies:
                raise RuntimeError(f"Duplicate rate pair {pair}")
            _in, _out = map(int, pair.split(":"))
            rows = [r for r in source["measurements"] if r["inputRate"] == _in and r["outputRate"] == _out]
            assert {(r["preset"], r["signal"]) for r in rows} == {(n, s) for n in names for s in (1, 2)}
            policies[pair] = policy
    for pair, values in policies.items():
        groups = [set(values[key]) for key in ("exactNames", "boundedNames", "blockedNames")]
        assert set.union(*groups) == set(names) and sum(map(len, groups)) == 79, pair
    header = ["// Verified PCM rate pairs in kRates order; bits without two-fixture evidence are zero."]
    for name in names:
        supported, exact = 0, 0
        for index, (source, target) in enumerate((*BASE_PAIRS, *PAIRS)):
            policy = policies.get(f"{source}:{target}")
            if not policy:
                continue
            if name in policy["exactNames"]:
                supported |= 1 << index
                exact |= 1 << index
            elif name in policy["boundedNames"]:
                supported |= 1 << index
        header.append(f'    {{"{name}", {supported}u, {exact}u}},')
    atomic_text(args.header, "\n".join(header) + "\n")
    summary = {pair: {label: len(values) for label, values in policy.items()} for pair, policy in policies.items()}
    atomic_text(args.summary, json.dumps({"reports": [p.name for p in args.reports], "admission": summary}, indent=2) + "\n")
    print(f"Verified admission written for {len(policies)} of {len(BASE_PAIRS)+len(PAIRS)} rate pairs")


if __name__ == "__main__":
    main()
