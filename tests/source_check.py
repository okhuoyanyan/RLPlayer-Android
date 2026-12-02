"""Check indexed source files before sharing. Never print matching content."""
from pathlib import Path
import re
import subprocess

root = Path(__file__).resolve().parents[1]
names = subprocess.check_output(["git","ls-files","-z"], cwd=root).decode("utf-8").split("\0")
forbidden = {".keystore",".jks",".pem",".p12",".pfx",".apk",".aab",".db",".sqlite",".log",".docx",".xlsx",".crt"}
credentials = re.compile(rb"(?:12[12]\.[a-f0-9]{32}\.[A-Za-z0-9_.-]{32,}|-----BEGIN (?:[A-Z ]*PRIVATE KEY)-----|gh[pousr]_[a-zA-Z0-9]{35,}|github_pat_[a-zA-Z0-9_]{60,})")
bad = []
for item in filter(None,names):
    f = root/item
    if (f.resolve() != f or f.suffix.lower() in forbidden
            or f.name in {"local.properties",".env","key.properties"}
            or f.stat().st_size >= 100*1024*1024
            or credentials.search(f.read_bytes())):
        bad.append(item)
if bad:
    raise SystemExit("Keep these files local:\n"+"\n".join(bad))
print("PASS",len(names)-1,"tracked files checked against private file types and known token formats")
