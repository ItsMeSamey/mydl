import io, os, threading, tempfile, subprocess, zipfile, tarfile, hashlib, sys, time, re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
data=os.urandom(12*1024*1024)
files={'raw.bin':data}
for name in ['bundle.zip','evil.zip']:
 b=io.BytesIO()
 with zipfile.ZipFile(b,'w',zipfile.ZIP_DEFLATED) as z:
  z.writestr('first' if name.startswith('bundle') else '../escape',b'published')
  z.writestr('dir/data',data)
 files[name]=b.getvalue()
b=io.BytesIO()
with tarfile.open(fileobj=b,mode='w:gz') as a:
 f=tarfile.TarInfo('nested/data'); f.size=len(data);a.addfile(f,io.BytesIO(data))
files['test.tar.gz']=b.getvalue()
import bz2,lzma,subprocess
sample=data[:100000]
files["block.bz2"]=bz2.compress(sample)
files["block.xz"]=lzma.compress(sample)
files["block.zst"]=subprocess.check_output(["zstd","-c"],input=sample)
ranges=[]
class Server(BaseHTTPRequestHandler):
 def log_message(self,*args): pass
 def do_HEAD(self): self.do_GET()
 def do_GET(self):
  name=self.path[1:]
  if name=='redirect':
   self.send_response(302);self.send_header('Location','/bundle.zip');self.end_headers();return
  if name not in files:self.send_error(404);return
  d=files[name];start,end=0,len(d)-1
  if 'Range' in self.headers:
   x,y=self.headers['Range'][6:].split('-');start=int(x);end=int(y or end);ranges.append((start,end))
   self.send_response(206);self.send_header('Content-Range',f'bytes {start}-{end}/{len(d)}')
  else:self.send_response(200)
  self.send_header('Content-Length',str(end-start+1));self.send_header('Accept-Ranges','bytes')
  if self.command=='HEAD':name='server-'+name
  self.send_header('Content-Type','application/octet-stream');self.send_header('Content-Disposition',f'attachment; filename="{name}"');self.end_headers()
  if self.command=="HEAD":return
  try:
   for off in range(start,end+1,65536):
    self.wfile.write(d[off:min(end+1,off+65536)]);time.sleep(.009)
  except OSError:pass
s=ThreadingHTTPServer(('127.0.0.1',int(sys.argv[1]) if len(sys.argv)>1 else 0),Server)
if len(sys.argv)>1:s.serve_forever()
threading.Thread(target=s.serve_forever,daemon=True).start()
engine=Path('target/release/mydl').resolve()
with tempfile.TemporaryDirectory() as t:
 def run(job,name,lanes=4,filename=""):
  p=Path(t)/job;p.mkdir(exist_ok=True)
  proc=subprocess.Popen([engine],stdin=subprocess.PIPE,cwd=p,env={**os.environ,'LANES':str(lanes),'UNPACK':'1','FILENAME':filename})
  proc.stdin.write(f'http://127.0.0.1:{s.server_port}/{name}'.encode());proc.stdin.close()
  return proc,p
 for lanes in [1,4]:
  start=time.monotonic();proc,p=run(str(lanes),'raw.bin',lanes);assert proc.wait(25)==0
  assert (p/'payload/raw.bin').read_bytes()==data
  print(lanes,'lanes',round(time.monotonic()-start,2),'s',len(ranges),'range requests',flush=True)
 assert ranges
 proc,p=run('resume','raw.bin',1);time.sleep(.65);(p/'pause').touch();assert proc.wait(15)!=0
 (p/'pause').unlink(); ranges.clear();proc,p=run('resume','raw.bin',1);assert proc.wait(20)==0
 assert (p/'payload/raw.bin').read_bytes()==data and any(a>0 for a,b in ranges),ranges
 for bad in ['../escape','..','x\ny','extracted','file.aria2']:
  proc,p=run('invalid','bundle.zip',filename=bad);assert proc.wait(5)!=0
 proc,p=run('named','raw.bin',filename='custom name.bin')
 assert proc.wait(20)==0 and (p/'payload/custom name.bin').read_bytes()==data
 proc,p=run('stream','bundle.zip',filename='custom.zip');time.sleep(1)
 assert (p/'unpacking/first').read_bytes()==b'published' and proc.poll() is None
 assert proc.wait(20)==0 and (p/'payload/extracted/dir/data').read_bytes()==data
 assert (p/'payload/custom.zip').read_bytes()==files['bundle.zip']
 proc,p=run('tar','test.tar.gz');assert proc.wait(20)==0 and (p/'payload/extracted/nested/data').read_bytes()==data
 proc,p=run('bad','evil.zip');assert proc.wait(20)!=0 and not (p/'escape').exists()
 for fmt in ['xz','bz2','zst']:
  proc,p=run(fmt,'block.'+fmt);assert proc.wait(10)==0 and (p/'payload/extracted/content').read_bytes()==sample
 print('PASS')
