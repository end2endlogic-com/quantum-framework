#!/usr/bin/env python3
"""Exercise Maven HTTP retries against an isolated loopback repository.

Requires Maven 3.9.6+; creates no external requests or persistent Maven cache.
Run with python3 scripts/check_maven_retries.py (about 20 seconds).
"""
import hashlib,json,os,shutil,subprocess,tempfile,threading,time
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
PARENT=b'<project><modelVersion>4.0.0</modelVersion><groupId>retry.probe</groupId><artifactId>parent</artifactId><version>1</version><packaging>pom</packaging></project>'
results=[]
for codes,success in [([429,503,200],True),([401],False)]:
 events=[]
 class Handler(BaseHTTPRequestHandler):
  def log_message(self,*args):pass
  def do_GET(self):
   if self.path.endswith('.sha1'):
    self.send_response(200);self.end_headers();self.wfile.write(hashlib.sha1(PARENT).hexdigest().encode());return
   if self.path.endswith('.pom'):
    index=len(events);code=codes[min(index,len(codes)-1)];events.append((code,time.monotonic()))
    self.send_response(code)
    if code==503:self.send_header('Retry-After','1')
    self.end_headers()
    if code==200:self.wfile.write(PARENT)
    return
   self.send_response(404);self.end_headers()
 server=ThreadingHTTPServer(('127.0.0.1',0),Handler)
 threading.Thread(target=server.serve_forever,daemon=True).start()
 with tempfile.TemporaryDirectory() as td:
  root=Path(td);(root/'.mvn').mkdir();shutil.copy(ROOT/'.mvn/maven.config',root/'.mvn/maven.config')
  (root/'pom.xml').write_text('<project><modelVersion>4.0.0</modelVersion><parent><groupId>retry.probe</groupId><artifactId>parent</artifactId><version>1</version><relativePath/></parent><artifactId>child</artifactId><packaging>pom</packaging></project>')
  (root/'settings.xml').write_text(f'<settings><mirrors><mirror><id>probe</id><mirrorOf>*</mirrorOf><url>http://127.0.0.1:{server.server_port}/</url></mirror></mirrors></settings>')
  p=subprocess.run(['mvn','-B','-ntp','-s',str(root/'settings.xml'),f'-Dmaven.repo.local={root}/repository','validate'],cwd=root,capture_output=True,text=True,timeout=90)
  assert (p.returncode==0)==success,p.stdout+p.stderr
  assert [x[0] for x in events]==codes,events
  delays=[round(events[i][1]-events[i-1][1],2) for i in range(1,len(events))]
  if success:assert delays[0]>=14 and 0.9<=delays[1]<5,delays
  results.append({'responses':codes,'success':success,'delays_seconds':delays})
 server.shutdown();server.server_close()
print(json.dumps(results,indent=2))
