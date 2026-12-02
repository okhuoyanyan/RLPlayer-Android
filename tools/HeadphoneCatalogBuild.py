"""Build Android's offline OPRA catalog from the PC index and an explicit upstream snapshot."""
import argparse
import hashlib
import json
from collections import defaultdict
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("index", type=Path)
    parser.add_argument("snapshot", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    entries = json.loads(args.index.read_text(encoding="utf-8-sig"))
    products = {entry[0] for entry in entries}
    buckets = defaultdict(dict)
    count = 0
    with args.snapshot.open(encoding="utf-8") as upstream:
        for line in upstream:
            row = json.loads(line)
            data = row["data"]
            model = data.get("product_id")
            if row["type"] != "eq" or model not in products:
                continue
            bucket = hashlib.sha256(model.encode()).digest()[0] % 32
            presets = buckets[bucket].setdefault(model, [])
            presets.append(dict(id=row["id"], **data))
            count += 1
    args.destination.mkdir(parents=True, exist_ok=True)
    args.destination.joinpath("index.json").write_bytes(args.index.read_bytes())
    for bucket in range(32):
        text = json.dumps(buckets[bucket], ensure_ascii=False, separators=(",", ":"))
        args.destination.joinpath(f"presets-{bucket:02}.json").write_text(text, encoding="utf-8")
    print(f"{len(entries)} models, {sum(len(group) for group in buckets.values())} with profiles, {count} profiles")


if __name__ == "__main__":
    main()
