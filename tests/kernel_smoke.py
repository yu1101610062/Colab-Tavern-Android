"""Exercise the mobile kernel messages on an isolated local Jupyter process without a runtime."""
from pathlib import Path
from tempfile import TemporaryDirectory
import json, base64, time, gzip, uuid
from jupyter_client import KernelManager
source = Path("runtime/agent.py").read_text(encoding="utf8")
catalog = Path("runtime/catalog.json").read_text(encoding="utf8")
if 'self.base = Path("/content") / runtime_id' not in source:
    raise RuntimeError("Runtime path changed, update the isolated test first")

with TemporaryDirectory() as d:
    src=source.replace('self.base = Path("/content") / runtime_id', "self.base = Path("+repr(d)+") / runtime_id")
    src+="""
GUARD = 'import time,sys,os\\nwhile os.path.exists(sys.argv[1]): time.sleep(.1)'
Agent.monitor = lambda self: None
def offline(self, task):
    self.update('ready','ok')
Agent.deploy = offline
def reply(self,cmd):
    self.emit('chunk',id=cmd['id'],value={'answer':'hello'})
    self.emit('done',id=cmd['id'])
Agent.generate = reply
"""
    src+="_tavern_agent = Agent(json.loads("+json.dumps(catalog)+"), 'ct-test', get_ipython())\n"
    encoded=base64.b64encode(gzip.compress(src.encode())).decode()
    code="import gzip,base64\nif '_tavern_agent' not in globals():\n    exec(gzip.decompress(base64.b64decode('"+encoded+"')))"
    km=KernelManager(kernel_name="python3", ip="127.0.0.1")
    km.start_kernel(cwd=d)
    try:
        c=km.blocking_client()
        c.start_channels()
        c.wait_for_ready(timeout=30)
        mid=c.execute(code,silent=True,store_history=False,allow_stdin=False,stop_on_error=True)
        while True:
            m=c.get_shell_msg(timeout=15)
            if m.get('parent_header',{}).get('msg_id')==mid:
                assert m["content"]["status"]=="ok",m["content"].get("ename")
                break
        def packet(kind,content):
            c.shell_channel.send(c.session.msg(kind,content))
        def receive(event):
            deadline=time.monotonic()+8
            while time.monotonic()<deadline:
                m=c.get_iopub_msg(timeout=8)
                v=m["content"]
                if v.get("comm_id")!=cid: continue
                if m["msg_type"]=="comm_close": raise RuntimeError("comm closed")
                if v["data"]["event"]==event: return v["data"]
            raise RuntimeError("timeout: "+event)
        def post(**data):
            packet("comm_msg",dict(comm_id=cid,data=data))
        for i in range(2):
            cid=str(uuid.uuid4())
            packet("comm_open",dict(comm_id=cid,target_name="colab_tavern",data={}))
            phase=receive("state")["state"]["phase"]
            print("attach",i,phase)
            assert phase==("waiting" if not i else "ready")
            post(action="ping",idle=30)
            receive("pong")
            if not i:
                post(action="start",mode="serve",preset="iq4_xs")
                assert receive("state")["state"]["phase"]=="ready"
            post(action="generate",id="req",body={"stream":True})
            assert receive("chunk")["value"]["answer"]=="hello"
            assert receive("done")["id"]=="req"
        post(action="stop")
        time.sleep(.5)
        assert not (Path(d)/"ct-test/.lease").exists()
        print("PASS real IPython execute, comm_open, ping, state, stream events, reconnect and stop. Cloud effects mocked.")
    finally:
        km.shutdown_kernel(now=True)
        if "c" in globals(): c.stop_channels()
