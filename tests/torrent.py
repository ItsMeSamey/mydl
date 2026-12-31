import hashlib,tempfile,sys,os,time,threading,subprocess
from pathlib import Path
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
def encode(x):
 if isinstance(x,int):return b"i%de"%x
 if isinstance(x,bytes):return str(len(x)).encode()+b':'+x
 if isinstance(x,dict):return b'd'+b''.join(encode(k)+encode(v) for k,v in sorted(x.items()))+b'e'
data=os.urandom(16<<20)
ranges=[]
class Handler(BaseHTTPRequestHandler):
 def do_GET(self):
  if self.path.startswith('/seed.bin'):
   r=self.headers.get('Range','bytes=0-')[6:]
   x,y=r.split('-');a=int(x);b=int(y or len(data)-1);ranges.append(a)
   self.send_response(206);self.send_header('Content-Range',f'bytes {a}-{b}/{len(data)}')
   self.send_header('Content-Length',str(b-a+1));self.end_headers()
   try:
    for n in range(a,b+1,32768):
     self.wfile.write(data[n:min(n+32768,b+1)]);time.sleep(.05 if len(sys.argv)>1 else .01)
   except OSError:pass
   return
  content=torrent if self.path=='/job.torrent' else encode({b'interval':60,b'peers':b''})
  self.send_response(200);self.send_header('Content-Length',str(len(content)));self.end_headers();self.wfile.write(content)
s=ThreadingHTTPServer(('127.0.0.1',int(sys.argv[1]) if len(sys.argv)>1 else 0),Handler)
root=f'http://127.0.0.1:{s.server_port}/'.encode();size=262144
torrent=encode({b'announce':root+b'announce',b'url-list':root+b'seed.bin',b'info':{b'private':1,b'name':b'seed.bin',b'length':len(data),b'piece length':size,b'pieces':b''.join(hashlib.sha1(data[n:n+size]).digest() for n in range(0,len(data),size))}})
if len(sys.argv)>1:s.serve_forever()
threading.Thread(target=s.serve_forever,daemon=True).start()
with tempfile.TemporaryDirectory() as tmp:
 p=Path(tmp)
 def run():
  child=subprocess.Popen([Path('target/release/mydl').resolve()],cwd=p,stdin=subprocess.PIPE,env={**os.environ,'LANES':'1'})
  child.stdin.write(root+b'job.torrent');child.stdin.close()
  return child
 child=run();time.sleep(2);(p/'pause').touch();print('pause',child.wait(timeout=15),list((p/'payload').iterdir()),ranges,flush=True)
 assert (p/'payload/seed.bin.aria2').exists()
 (p/'pause').unlink();ranges.clear();child=run();assert child.wait(timeout=30)==0
 assert ranges and min(ranges)>0
 print('resume',ranges);assert (p/'payload/seed.bin').read_bytes()==data

with tempfile.TemporaryDirectory() as tmp:
 p=Path(tmp);(p/'source.torrent').write_bytes(torrent)
 subprocess.run([Path('target/release/mydl').resolve()],input=b'mydl:local.torrent',cwd=p,timeout=30,check=True)
 assert (p/'payload/seed.bin').read_bytes()==data
 print('PASS local torrent')
