"""Offline tests only. No OAuth, external traffic, quota or model weights."""
import hashlib
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import MagicMock, patch

from runtime import agent as a


CATALOG = json.loads((Path(a.__file__).parent / "catalog.json").read_text())


class AgentTest(unittest.TestCase):
    def test_pinned_catalog(self):
        self.assertEqual(len(CATALOG), 7)
        for item in CATALOG.values():
            self.assertRegex(item["rev"], "^[a-f0-9]{40}$")
            self.assertTrue(item["files"])
            for file in item["files"]:
                self.assertEqual(Path(file["name"]).name, file["name"])
                self.assertRegex(file["digest"], r"^(git:[a-f0-9]{40}|[a-f0-9]{64})$")
        self.assertEqual(len(CATALOG["iq4_xs"]["files"]), 5)
        self.assertIn("00001-of-00005", CATALOG["iq4_xs"]["files"][0]["name"])

    def test_layout(self):
        files = CATALOG["iq4_xs"]["files"]
        hw = dict(vram=94*a.G, avail=145*a.G, avx=True, diskFree=210*a.G)
        size = sum(f["size"] for f in files)
        for cap in (0, 40*a.G, 90*a.G):
            p = a.plan(files, hw, cap=cap)
            self.assertLessEqual(p["shm"], cap)
            self.assertEqual(p["shm"]+p["diskBytes"], size)
            self.assertEqual(p["shm"], sum(files[i]["size"] for i in p["picked"]))
        self.assertEqual(a.plan(files, dict(hw, avail=300*a.G))["layout"], "A")
        self.assertEqual(a.plan(files, hw, cap=0)["layout"], "C")
        with self.assertRaises(ValueError):
            a.plan(files, dict(hw, diskFree=0))

    def test_hash_and_fallback(self):
        content = b"weights"
        file = dict(name="model", src="model", size=len(content), digest=hashlib.sha256(content).hexdigest())
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp)/"weights"
            fake = MagicMock()
            def response(data):
                r = MagicMock(status_code=200)
                r.__enter__.return_value = r
                r.iter_content.return_value = [data]
                return r
            fake.drive.request.return_value = response(b"changed")
            with patch.object(a.requests, "get", return_value=response(content)) as hf:
                a.Agent.download(fake, file, path, dict(repo="sample",rev="pinned"), "cache")
                self.assertEqual(path.read_bytes(), content)
                self.assertEqual(hf.call_count, 1)
                self.assertNotIn("Authorization", hf.call_args.kwargs["headers"])
            git = hashlib.sha1(b"blob 7\0"+content).hexdigest()
            self.assertTrue(a.digest(path, "git:"+git))

    def test_resumable_upload(self):
        fake = MagicMock()
        drive = a.Drive(fake)
        first = MagicMock(status_code=200, headers={"Location":"https://www.googleapis.com/upload"})
        mid = MagicMock(status_code=308, headers={"Range":"bytes=0-2"})
        last = MagicMock(status_code=200)
        last.json.return_value = {"id":"blob","size":"6","sha256Checksum":"test"}
        with tempfile.TemporaryDirectory() as temp, patch.object(drive,"request",side_effect=[first,mid,last]) as req:
            path = Path(temp)/"data"
            path.write_bytes(b"abcdef")
            self.assertEqual(drive.upload(path,"models",dict(name="data",digest="test",size=6)), "blob")
            self.assertEqual(req.call_args.kwargs["data"], b"def")
            self.assertEqual(req.call_args.kwargs["headers"]["Content-Range"], "bytes 3-5/6")

    def test_oauth_boundary(self):
        with self.assertRaises(ValueError):
            a.Drive(None).request("GET", "https://www.googleapis.com.invalid/upload")
        with self.assertRaises(RuntimeError):
            a.Drive(None).request("GET", "https://www.googleapis.com/drive/v3/files")

    def test_stream(self):
        fake = MagicMock()
        fake.status = {"phase":"ready"}
        fake.inflight = {}
        fake.generation = threading.Lock()
        fake.halted = threading.Event()
        with patch.object(a.requests,"post") as post:
            r = post.return_value.__enter__.return_value
            r.ok = True
            r.iter_lines.return_value = [b'data: {"x":1}', b"data: [DONE]"]
            a.Agent.generate(fake, {"id":"x","body":{"stream":True}})
            fake.emit.assert_any_call("chunk", id="x", value={"x":1})
            fake.emit.assert_called_with("done", id="x")
            self.assertFalse(fake.inflight)
            self.assertFalse(fake.generation.locked())

    def test_idle_timeout(self):
        fake = MagicMock()
        fake.status = {"phase":"ready"}
        fake.guard.poll.return_value = fake.server.poll.return_value = None
        fake.halted.wait.side_effect = [False,True]
        fake.inflight = {}
        fake.idle = 1
        fake.last_use = 0
        with patch.object(a.time,"monotonic",return_value=61):
            a.Agent.monitor(fake)
        fake.fail.assert_called_once()


if __name__ == "__main__":
    unittest.main()
