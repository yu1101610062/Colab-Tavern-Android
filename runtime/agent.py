"""Run inside an assigned Colab kernel. No credentials in code or files."""
import concurrent.futures as futures
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess as sp
import sys
import tarfile
import threading
import time
from urllib.parse import quote

import requests

G = 1024 ** 3
M = 1024 ** 2
API = "https://www.googleapis.com/drive/v3"
MODEL = "TheDrummer/GLM-Steam-320B-A18B-v2"
LOCAL = "http://127.0.0.1:18080"
RELEASE = "https://github.com/ggml-org/llama.cpp/releases/download/b13171/"
ENGINE = {
    "llama-b13171-bin-ubuntu-cuda-12.8-x64.tar.gz": "cf3216ad10c759152cefae78fd99ed06c3463a0fbe0ca90d03acf237cf666742",
    "cudart-llama-b13171-bin-ubuntu-cuda-12.8-x64.tar.gz": "ae71fc04fd352174d58f64280ffec8fef0b082e78abab54cf32b711581878699",
}

# Separate from IPython. It can still unassign if the kernel stops running.
GUARD = """
import time,sys
from pathlib import Path
p=Path(sys.argv[1])
while True:
    try:
        if time.time()-p.stat().st_mtime >= 180:
            break
    except OSError:
        break
    time.sleep(5)
for _ in range(10):
    try:
        from google.colab import runtime
        runtime.unassign()
    except Exception:
        pass
    time.sleep(15)
"""


def spawn(fn, *args):
    threading.Thread(target=fn, args=args, daemon=True).start()


def hardware():
    import psutil
    ram = psutil.virtual_memory()
    disks = [Path("/content"), Path("/tmp"), Path("/scratch"), Path("/local_ssd")]
    disks += list(Path("/mnt/disks").glob("*"))
    disk = max((d for d in disks if d.is_dir() and os.access(d, os.W_OK)),
               key=lambda d: shutil.disk_usage(d).free)
    info = dict(ram=ram.total, avail=ram.available, vram=0, gpuUsed=0, gpu="CPU",
                disk=str(disk), diskFree=shutil.disk_usage(disk).free,
                threads=max(4, min(24, psutil.cpu_count(logical=False) or 4)),
                avx="avx512f" in Path("/proc/cpuinfo").read_text())
    if shutil.which("nvidia-smi"):
        row = sp.check_output(["nvidia-smi", "--query-gpu=name,memory.total,memory.used",
                               "--format=csv,noheader,nounits"], timeout=7, text=True).splitlines()[0]
        name, total, used = row.split(",")
        info.update(gpu=name, vram=int(total)*M, gpuUsed=int(used)*M)
    return info


def plan(files, hw, ctx=65536, cap=None):
    # Pinned GLM architecture, 45 transformer blocks, one unused MTP block, F16 MLA.
    kv = 45 * (512 + 64) * ctx * 2
    cpu = max(0, sum(f["size"] for f in files)*45/46 - max(0, hw["vram"]-3*G-kv))
    avail = hw["avail"]
    margin = avail - cpu - 7.2*G
    direct = cpu <= 4*G or (margin >= 10*G and (hw["avx"] or margin >= 30*G))
    budget = min(avail * .86, margin) if direct else min(avail * .8, avail - 26*G)
    budget = max(0, min(budget, cap if cap is not None else budget))
    # IQ4_XS has five shards. Exact subset search, no rounding at the RAM boundary.
    combinations = [[]]
    for index, f in enumerate(files):
        combinations.extend([items + [index] for items in combinations
                             if sum(files[i]["size"] for i in items) + f["size"] <= budget])
    picked = max(combinations, key=lambda group: sum(files[i]["size"] for i in group))
    shm = sum(files[i]["size"] for i in picked)
    disk = sum(f["size"] for f in files)-shm
    if disk+4*G > hw["diskFree"]:
        raise ValueError("磁盘空间不足")
    return dict(mode="none" if direct else "auto", kv=kv, cpu=int(cpu), shm=shm,
                diskBytes=disk, picked=picked, layout="C" if not shm else "B" if disk else "A")


def digest(path, expected):
    git = expected.startswith("git:")
    h = hashlib.sha1() if git else hashlib.sha256()
    if git:
        h.update(f"blob {path.stat().st_size}\0".encode())
    with path.open("rb") as f:
        for part in iter(lambda: f.read(4*M), b""):
            h.update(part)
    return h.hexdigest() == expected.split(":")[-1]


def checked(response):
    if not 200 <= response.status_code < 300:
        raise RuntimeError(f"远端服务返回 HTTP {response.status_code}")
    return response


class Drive:
    """Only accepts short-lived drive.file access. No refresh credentials."""
    def __init__(self, agent):
        self.agent = agent
        self.token = None
        self.refreshed = threading.Event()
        self.lock = threading.Lock()

    def request(self, method, url, **kw):
        if not url.startswith("https://www.googleapis.com/"):
            raise ValueError("云盘地址无效")
        for retry in range(2):
            token = self.token
            if not token:
                raise RuntimeError("需要云盘授权")
            resp = requests.request(method, url, timeout=(10, 90), allow_redirects=False,
                                    headers=dict(kw.get("headers", {}), Authorization="Bearer "+token),
                                    **{k: v for k,v in kw.items() if k != "headers"})
            if resp.status_code != 401 or retry:
                return resp
            resp.close()
            with self.lock:
                if token == self.token:
                    self.refreshed.clear()
                    self.agent.emit("reauth")
                    if not self.refreshed.wait(75):
                        raise RuntimeError("云盘授权已过期，请重新授权")

    def upload(self, path, folder, file):
        meta = dict(name=file["name"], parents=[folder], appProperties={"source":file["digest"]})
        start = checked(self.request("POST", "https://www.googleapis.com/upload/drive/v3/files",
                        params={"uploadType":"resumable","fields":"id,name,size,sha256Checksum"},
                        json=meta, headers={"X-Upload-Content-Length":str(file["size"])}))
        target = start.headers["Location"]
        size = file["size"]
        offset = 0
        failures = 0
        with path.open("rb") as src:
            while failures < 6:
                self.agent.check()
                src.seek(offset)
                data = src.read(32*M)
                try:
                    r = self.request("PUT", target, data=data, headers={
                        "Content-Range": f"bytes {offset}-{offset+len(data)-1}/{size}"})
                    if r.status_code >= 500 or r.status_code in (429,403):
                        raise requests.ConnectionError()
                except requests.RequestException:
                    failures += 1
                    time.sleep(2*failures)
                    try:
                        r = self.request("PUT", target, data=b"", headers={"Content-Range":f"bytes */{size}"})
                    except requests.RequestException:
                        continue
                if r.status_code == 308:
                    pos = int(r.headers["Range"].split("-")[-1])+1 if "Range" in r.headers else 0
                    if pos > offset:
                        self.agent.increment(file, pos-offset, "upload")
                        failures = 0
                    else:
                        failures += 1
                    offset = pos
                    continue
                result = checked(r).json()
                if int(result["size"]) != size or (result.get("sha256Checksum") and
                        not file["digest"].startswith("git:") and result["sha256Checksum"] != file["digest"]):
                    raise ValueError("云盘校验失败")
                self.agent.increment(file, size-offset, "upload")
                return result["id"]
        raise RuntimeError("云盘断点续传失败")


class Agent:
    def __init__(self, catalog, runtime_id, ip):
        self.catalog = catalog
        self.comm = None
        self.ip = ip
        from tornado.ioloop import IOLoop
        self.loop = IOLoop.current()
        self.base = Path("/content") / runtime_id
        self.base.mkdir(exist_ok=True)
        self.beat = self.base / ".lease"
        self.beat.touch()
        self.guard = sp.Popen([sys.executable, "-c", GUARD, str(self.beat)],
                              start_new_session=True, stdout=sp.DEVNULL, stderr=sp.DEVNULL)
        self.halted = threading.Event()
        self.drive = Drive(self)
        self.status = dict(phase="waiting", message="等待任务", progress={}, logs=[])
        self.last = time.monotonic()
        self.lock = threading.RLock()
        self.started = False
        self.server = None
        self.inflight = {}
        self.generation = threading.Lock()
        self.last_use = time.monotonic()
        self.idle = 30
        ip.kernel.comm_manager.register_target("colab_tavern", self.attach)
        spawn(self.monitor)

    def emit(self, event, **fields):
        link = self.comm
        def deliver():
            if link is not None and self.comm is link:
                try:
                    link.send(dict(event=event, **fields))
                except Exception:
                    pass
        self.loop.add_callback(deliver)

    def snapshot(self):
        with self.lock:
            self.emit("state", state=json.loads(json.dumps(self.status)))

    def update(self, phase, text, **fields):
        with self.lock:
            self.status.update(phase=phase, message=text, **fields)
            self.status["logs"] = (self.status["logs"] + [time.strftime("%H:%M:%S")+"  "+text])[-40:]
            self.last = time.monotonic()
            self.snapshot()

    def check(self):
        if self.halted.is_set():
            raise InterruptedError()

    def attach(self, comm, msg):
        self.comm = comm
        comm.on_msg(lambda m: self.handle(m["content"]["data"]) if self.comm is comm else None)
        self.snapshot()

    def handle(self, cmd):
        action = cmd.get("action")
        if action == "ping":
            if not self.halted.is_set():
                self.beat.touch()
                self.idle = max(0, min(1440, int(cmd.get("idle", 30))))
            self.emit("pong")
        elif action == "start" and not self.started:
            self.started = True
            self.drive.token = cmd.pop("token", None)
            spawn(self.deploy, cmd)
        elif action == "drive":
            self.drive.token = cmd["token"]
            self.drive.refreshed.set()
        elif action == "generate":
            spawn(self.generate, cmd)
        elif action == "cancel":
            entry = self.inflight.get(cmd.get("id"))
            if entry:
                entry.set()
        elif action == "stop":
            self.close()

    def close(self):
        self.halted.set()
        if self.server and self.server.poll() is None:
            self.server.terminate()
        self.beat.unlink(missing_ok=True)

    def fail(self, reason):
        self.update("failed", reason)
        self.close()

    def monitor(self):
        while not self.halted.wait(2):
            now = time.monotonic()
            phase = self.status["phase"]
            if self.guard.poll() is not None:
                self.fail("断联保护异常")
                return
            if phase == "ready":
                if self.server.poll() is not None:
                    self.fail("推理服务意外退出")
                    return
                if self.inflight:
                    self.last_use = now
                left = int(self.idle*60 - (now-self.last_use))
                self.status["idleLeft"] = max(0, left) if self.idle else -1
                if self.idle and left <= 0:
                    self.fail("空闲时间已到，正在释放")
                    return
            elif now-self.last > (1200 if phase == "loading" else 600):
                self.fail("部署超时")
                return
            if int(now) % 6 < 2:
                try:
                    self.status["hw"] = hardware()
                except Exception:
                    pass
            self.snapshot()

    def increment(self, file, diff, kind="download"):
        with self.lock:
            p = self.status["progress"].setdefault(file["name"], dict(download=0, upload=0, total=file["size"]))
            p[kind] += diff
            self.last = time.monotonic()

    def download(self, file, path, repo, drive_id=None):
        size = file["size"]
        hf = f"https://huggingface.co/{repo['repo']}/resolve/{repo['rev']}/" + quote(file["src"])
        path.parent.mkdir(parents=True, exist_ok=True)
        self.increment(file, 0)
        for origin in ([drive_id, None] if drive_id else [None]):
            def block(start):
                end = min(start + 64*M, size)-1
                offset = start
                for retry in range(6):
                    self.check()
                    headers = {"Range":f"bytes={offset}-{end}", "Accept-Encoding":"identity"}
                    try:
                        if origin:
                            r = self.drive.request("GET", API+"/files/"+quote(origin, safe=""),
                                                   params={"alt":"media"}, headers=headers, stream=True)
                        else:
                            r = requests.get(hf, headers=headers, stream=True, timeout=(10, 75))
                        with r:
                            if r.status_code != 206 and not (r.status_code == 200 and offset == 0 and end == size-1):
                                raise RuntimeError("分段下载失败")
                            if r.status_code == 206 and not r.headers.get("Content-Range","").startswith(f"bytes {offset}-"):
                                raise RuntimeError("分片位置不匹配")
                            with path.open("r+b") as out:
                                out.seek(offset)
                                for chunk in r.iter_content(M):
                                    self.check()
                                    if offset + len(chunk) > end+1:
                                        raise RuntimeError("分片长度异常")
                                    out.write(chunk)
                                    offset += len(chunk)
                                    self.increment(file, len(chunk))
                            if offset == end+1:
                                return
                    except (requests.RequestException, RuntimeError):
                        pass
                    time.sleep(1 + retry)
                raise RuntimeError("下载失败")

            try:
                with path.open("wb") as out:
                    out.truncate(size)
                with futures.ThreadPoolExecutor(max_workers=8) as pool:
                    list(pool.map(block, range(0, size, 64*M)))
                self.check()
                if digest(path, file["digest"]):
                    return
                raise RuntimeError("模型哈希校验失败")
            except RuntimeError:
                if not origin:
                    raise
                self.status["progress"][file["name"]]["download"] = 0
                self.update("transfer", "云盘分片异常，改从 Hugging Face 拉取 " + file["name"])

    def deploy(self, cmd):
        try:
            preset = cmd["preset"]
            stage = cmd["mode"] == "stage"
            if not stage and preset != "iq4_xs":
                raise ValueError("当前仅支持 IQ4_XS 推理")
            repo = self.catalog[preset]
            files = repo["files"]
            hw = hardware()
            self.update("hardware", "断联保护已启动，检测硬件", hw=hw, preset=preset, mode=cmd["mode"])
            cache = cmd.get("cache", {})
            folder = cmd.get("folder")
            disk = Path(hw["disk"]) / self.base.name / "weights"
            disk.mkdir(parents=True, exist_ok=True)
            if stage:
                if not folder:
                    raise ValueError("未指定云盘目录")
                missing = [f for f in files if f["name"] not in cache]
                if any(f["size"]+4*G > hw["diskFree"] for f in missing):
                    raise ValueError("磁盘不足以缓存单个分片")
                for file in missing:
                    path = disk / file["name"]
                    self.update("transfer", "下载并校验 " + path.name)
                    self.download(file, path, repo)
                    self.update("transfer", "上传至 Google Drive " + path.name)
                    self.drive.upload(path, folder, file)
                    path.unlink()
                self.drive.token = None
                self.update("complete", "云盘预存完成")
                self.close()
                return

            if hw["vram"] < 80*G:
                raise ValueError("没有找到足够显存的 CUDA 设备")
            shm = Path("/dev/shm") / self.base.name
            storage = plan(files, hw)
            if storage["shm"] + 4*G > shutil.disk_usage(shm.parent).free:
                n = min(int(.88*hw["ram"]/G), math.ceil(storage["shm"]/G)+5)
                sp.run(["mount", "-o", f"remount,size={n}G", str(shm.parent)], capture_output=True)
                storage = plan(files, hw, cap=shutil.disk_usage(shm.parent).free - 4*G)
            self.update("transfer", f"方案 {storage['layout']} · 拉取并校验权重", plan=storage)
            merged = self.base / "model"
            merged.mkdir(exist_ok=True)

            def fetch(i):
                f = files[i]
                path = (shm if i in storage["picked"] else disk) / f["name"]
                self.download(f, path, repo, cache.get(f["name"]))
                (merged / f["name"]).symlink_to(path)

            with futures.ThreadPoolExecutor(max_workers=5) as pool:
                list(pool.map(fetch, range(len(files))))
            self.drive.token = None
            self.check()
            self.update("engine", "安装并校验 llama.cpp b13171")
            bin_dir = self.base / "bin"
            bin_dir.mkdir(exist_ok=True)
            env = dict(os.environ, CUDA_VISIBLE_DEVICES="0",
                       LD_LIBRARY_PATH=f"{bin_dir}:/usr/lib64-nvidia:"+os.environ.get("LD_LIBRARY_PATH",""))
            for name, sha in ENGINE.items():
                archive = self.base / name
                with requests.get(RELEASE+name, stream=True, timeout=(10,90)) as response:
                    with archive.open("wb") as out:
                        for part in checked(response).iter_content(M):
                            self.check()
                            out.write(part)
                if not digest(archive, sha):
                    raise ValueError("推理引擎校验失败")
                with tarfile.open(archive) as tar:
                    for item in tar:
                        if not item.isfile() or not item.name:
                            continue
                        target = bin_dir / Path(item.name).name
                        with tar.extractfile(item) as src, target.open("wb") as out:
                            shutil.copyfileobj(src, out)
                        target.chmod(0o755)
                    # GGML libraries include versioned symlinks.
                    for item in tar.getmembers():
                        if item.issym() or item.islnk():
                            link = bin_dir / Path(item.name).name
                            if not link.is_symlink() and not link.exists():
                                link.symlink_to(Path(item.linkname).name)
                archive.unlink()
                libs = list(bin_dir.glob("libggml-cuda.so*"))
                if libs and "not found" not in sp.run(["ldd",str(libs[0])], env=env, capture_output=True, text=True).stdout:
                    break
            exe = str(bin_dir / "llama-server")
            listing = sp.run([exe, "--list-devices"], env=env, capture_output=True, text=True, timeout=30)
            if listing.returncode or "CUDA" not in listing.stdout + listing.stderr:
                raise ValueError("llama.cpp 未识别 CUDA")
            self.update("loading", "模型载入显存与内存，请稍候")
            args = [exe, "-m", str(merged / files[0]["name"]), "--alias", MODEL, "--host", "127.0.0.1",
                    "--port", "18080", "--ctx-size", "65536", "--parallel", "1", "-t", str(hw["threads"]),
                    "-fa", "on", "--load-mode", storage["mode"], "--jinja", "--reasoning-format", "deepseek",
                    "--fit", "on", "--fit-target", "2048", "-ctk", "f16", "-ctv", "f16", "--metrics"]
            self.check()
            with (self.base / "server.log").open("wb") as log:
                self.server = sp.Popen(args, stdout=log, stderr=sp.STDOUT, env=env, start_new_session=True)
            while self.server.poll() is None:
                self.check()
                try:
                    if requests.get(LOCAL+"/health", timeout=3).ok and requests.get(LOCAL+"/v1/models", timeout=3).ok:
                        break
                except requests.RequestException:
                    pass
                time.sleep(2)
            else:
                raise ValueError("推理进程退出，请检查 CUDA 与内存")
            self.last_use = time.monotonic()
            self.update("ready", "模型就绪")
            if storage["mode"] == "none" and shm.is_dir():
                time.sleep(3)
                for proc in Path("/proc").glob("[0-9]*"):
                    try:
                        if str(shm) in (proc/"maps").read_text() or any(
                            str(f.resolve()).startswith(str(shm)+"/") for f in (proc/"fd").iterdir()):
                            return
                    except FileNotFoundError:
                        continue
                    except OSError:
                        return
                shutil.rmtree(shm, ignore_errors=True)
        except Exception as e:
            self.drive.token = None
            message = str(e) if type(e) in (ValueError, RuntimeError) else type(e).__name__
            if not self.halted.is_set():
                self.fail("部署失败 · " + message[:120])

    def generate(self, cmd):
        rid = cmd["id"]
        if self.status["phase"] != "ready" or not self.generation.acquire(False):
            self.emit("error", id=rid, message="模型尚未就绪或正在忙")
            return
        cancel = self.inflight[rid] = threading.Event()
        self.last_use = time.monotonic()
        try:
            data = cmd["body"]
            endpoint = "/v1/completions" if cmd.get("completion") else "/v1/chat/completions"
            data["model"] = MODEL
            with requests.post(LOCAL+endpoint, json=data, stream=True, timeout=(8, 300)) as r:
                if not r.ok:
                    self.emit("error", id=rid, message="推理请求失败 HTTP "+str(r.status_code))
                    return
                if data.get("stream"):
                    for line in r.iter_lines(chunk_size=1):
                        if cancel.is_set() or self.halted.is_set() or line == b"data: [DONE]":
                            break
                        if line.startswith(b"data:"):
                            self.emit("chunk", id=rid, value=json.loads(line[5:]))
                else:
                    self.emit("chunk", id=rid, value=r.json())
            self.emit("done", id=rid)
        except Exception:
            self.emit("error", id=rid, message="推理响应中断")
        finally:
            self.last_use = time.monotonic()
            self.inflight.pop(rid, None)
            self.generation.release()
