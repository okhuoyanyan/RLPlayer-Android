"""Loopback-only fixtures for the QA build. No audio leaves the device except digital silence."""
import argparse
import hashlib
import io
import json
import os
import re
import struct
import subprocess
import threading
import wave
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit, parse_qs

def chunk(name,data):
    return struct.pack(">I",len(data))+name+data+struct.pack(">I",zlib.crc32(name+data))

cover=(b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">2I5B",128,128,8,2,0,0,0))+
       chunk(b"IDAT",zlib.compress((b"\0"+b"\xa1\x5f\x83"*128)*128))+chunk(b"IEND",b""))
pcm=io.BytesIO()
with wave.open(pcm,"wb") as w:
    w.setparams((2,2,44100,0,"NONE","not compressed"))
    w.writeframes(bytes(44100*6*4))
audio=pcm.getvalue()
albums=[dict(Id=str(i),id=str(i),Name="测试专辑",name="测试专辑") for i in range(251)]
songs=[dict(Id=i,id=i,Name="同名曲目", title="同名曲目",suffix="wav",Container="wav",size=len(audio),Size=len(audio),
            sampleRate=44100,samplingRate=44100,bitDepth=16,MediaStreams=[dict(SampleRate=44100,Type="Audio",BitDepth=16)],
            duration=6,RunTimeTicks=60000000,album="测试专辑",Album="测试专辑") for i in ("a","b")]

class Server(BaseHTTPRequestHandler):
    def log_message(self,*args):pass
    def data(self,obj,kind="application/json",status=200):
        blob=json.dumps(obj,ensure_ascii=False).encode() if isinstance(obj,dict) else obj
        total=len(blob)
        r=re.fullmatch(r"bytes=(\d+)-(\d+)",self.headers.get("Range",""))
        if r and status==200 and kind=="audio/wav":
            a,b=map(int,r.groups())
            assert 0<=a<=b<total
            self.send_response(206)
            self.send_header("Content-Range",f"bytes {a}-{b}/{total}")
            blob=blob[a:b+1]
        else:self.send_response(status)
        self.send_header("Content-Length",str(len(blob)))
        self.send_header("Content-Type",kind)
        self.end_headers()
        self.wfile.write(blob)

    def do_POST(self):
        n=int(self.headers.get("Content-Length",0))
        if not 0<n<4096:return self.data({},status=400)
        values=json.loads(self.rfile.read(n))
        if self.path.startswith("/api/"):
            if self.path=="/api/auth/login":
                if values.get("username")!="test" or values.get("password")!="fixture":
                    return self.data(dict(code=401))
                return self.data(dict(code=200,data=dict(token="synthetic")))
            if self.headers.get("Authorization")!="synthetic":return self.data(dict(code=401))
            song=dict(name="云端🎧.wav",size=len(audio),is_dir=False,modified="2026-01-01T00:00:00Z")
            location=values.get("path","")
            if self.path=="/api/fs/list" and location=="/音乐":
                return self.data(dict(code=200,data=dict(total=1,content=[song])))
            if self.path=="/api/fs/get" and location=="/音乐":
                return self.data(dict(code=200,data=dict(name="音乐",is_dir=True)))
            if self.path=="/api/fs/get" and location=="/音乐/"+song["name"]:
                return self.data(dict(code=200,data=dict(**song,raw_url="/test-download")))
            return self.data(dict(code=404))
        if self.path!="/Users/AuthenticateByName":return self.data({},status=400)
        if values.get("Username")!="test" or values.get("Pw")!="fixture" or not self.headers.get("X-Emby-Authorization"):
            return self.data({},status=401)
        return self.data({"User":{"Id":"1234"},"AccessToken":"loopbackonly"})
    def do_GET(self):
        if self.path=="/test-download":
            assert not self.headers.get("Authorization")
            return self.data(audio,"audio/wav")
        u=urlsplit(self.path)
        path=u.path
        par={k:v[0] for k,v in parse_qs(u.query).items()}
        if path.startswith("/rest/"):
            if (par.get("u")!="test" or not par.get("s") or par.get("t")!=hashlib.md5(("fixture"+par["s"]).encode()).hexdigest()):
                return self.data({"subsonic-response":{"status":"failed"}})
            out={"status":"ok"}
            if path=="/rest/getAlbumList2.view":
                n=int(par["offset"]);out["albumList2"]={"album":albums[n:n+int(par["size"])]}
            elif path=="/rest/getAlbum.view":out["album"]={"song":songs,"coverArt":"cover"}
            elif path=="/rest/download.view":return self.data(audio,"audio/wav")
            elif path=="/rest/getCoverArt.view":return self.data(cover,"image/png")
            elif path!="/rest/ping.view":return self.data({},status=404)
            return self.data({"subsonic-response":out})
        if self.headers.get("X-Emby-Token")!="loopbackonly":return self.data({},status=401)
        if path=="/Users/1234/Views":
            return self.data(dict(Items=[dict(Id="library1",Name="音乐",CollectionType="music"),
                                        dict(Id="movies",Name="影片",CollectionType="movies")]))
        if path=="/Users/1234/Items":
            arr=albums if par.get("IncludeItemTypes")=="MusicAlbum" else songs
            n=int(par["StartIndex"])
            return self.data(dict(Items=arr[n:n+int(par["Limit"])],TotalRecordCount=len(arr)))
        if path.endswith("/Images/Primary"):return self.data(cover,"image/png")
        if re.fullmatch(r"/Items/[ab]/File",path):return self.data(audio,"audio/wav")
        self.data({},status=404)

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("adb")
    parser.add_argument("--openlist",action="store_true")
    parser.add_argument("--serial", help="ADB identifier of an isolated QA device or emulator")
    parser.add_argument("--offline-restart",action="store_true",
                        help="Run with an empty QA library. Disconnect the OpenList fixture before resuming.")
    args=parser.parse_args()
    adb=[args.adb]+(["-s",args.serial] if args.serial else ["-d"])

    def check(mode):
        cmd=adb+["shell","am","instrument","-w","-e","network_accounts",mode,
                 "org.rlplayer.android.qa.test/org.rlplayer.android.DeviceChecks"]
        p=subprocess.run(cmd,stdout=subprocess.PIPE,timeout=210,check=True)
        print(p.stdout.decode("utf8",errors="replace"))
        if b"PASS: QA_ACCOUNTS_PASS" not in p.stdout:raise SystemExit(1)
    with ThreadingHTTPServer(("127.0.0.1",0),Server) as server:
        port=str(server.server_port)
        rule="tcp:"+port
        subprocess.run(adb+["reverse","--no-rebind",rule,rule],check=True)
        threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            prefix="prepare-offline-" if args.offline_restart else "openlist-" if args.openlist else ""
            check(prefix+port)
        finally:
            server.shutdown()
            subprocess.run(adb+["reverse","--remove",rule],check=True)
    if args.offline_restart:
        subprocess.run(adb+["shell","am","force-stop","org.rlplayer.android.qa"],check=True)
        check("verify-offline-"+port)
if __name__=="__main__":main()
