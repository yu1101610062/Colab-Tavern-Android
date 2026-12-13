"""Maintainer tool. Pin public HF blob metadata only. Never uses local credentials."""
import json
import re
from pathlib import Path
from urllib.request import urlopen

REPOS = [
    ("bartowski/TheDrummer_GLM-Steam-320B-A18B-v2-GGUF", "edf3dfdf9e97855a2875c5a5c56be7ceb4797c4c", ["iq4_xs", "iq3_xxs", "iq2_m", "iq2_xxs"]),
    ("VRAMPoor/GLM-Steam-320B-A18B-v2-exl3", "dcb10aa1c73daf85a48a903caa313dc6be62cc12", ["exl3_2bpw"]),
    ("MikeRoz/GLM-Steam-320B-A18B-v2-3.14bpw-h6-sc-exl3", "5e053ade869e80119bc83d5337242370a1e0651c", ["exl3_3bpw"]),
    ("MikeRoz/GLM-Steam-320B-A18B-v2-4.10bpw-h6-sc-exl3", "0b51df1b0749f076ec9f8653a8991a06b03660b6", ["exl3_4bpw"]),
]
catalog = {}
for repo, ref, presets in REPOS:
    with urlopen(f"https://huggingface.co/api/models/{repo}/revision/{ref}?blobs=true", timeout=30) as response:
        data = json.load(response)
    assert data["sha"] == ref and not data["gated"] and not data["private"]
    for name in presets:
        files = []
        for f in data["siblings"]:
            src = f["rfilename"]
            if name.startswith("iq"):
                if not re.search(f"-{name.upper()}/.*-{name.upper()}-\\d+-of-\\d+\\.gguf$", src):
                    continue
            elif not src.endswith((".safetensors", ".json", ".model", ".tiktoken", ".jinja", ".txt")):
                continue
            digest = f.get("lfs", {}).get("sha256") or "git:" + f["blobId"]
            files.append(dict(src=src, name=src.rsplit("/", 1)[-1], size=f["size"], digest=digest))
        assert files and len({f["name"] for f in files}) == len(files)
        print(name, len(files), round(sum(f["size"] for f in files) / 2**30, 2))
        catalog[name] = dict(repo=repo, rev=ref, files=files)
out = Path(__file__).resolve().parents[1] / "runtime/catalog.json"
out.parent.mkdir(exist_ok=True)
out.write_text(json.dumps(catalog, indent=2) + "\n", encoding="utf-8")
