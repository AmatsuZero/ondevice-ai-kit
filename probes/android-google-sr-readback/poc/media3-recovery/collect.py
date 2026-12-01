"""Supervisor acceptance run: only use installed recovery APK, no cloud reservation."""
import argparse, hashlib, json, re, subprocess, time, uuid
from pathlib import Path

p=argparse.ArgumentParser()
p.add_argument('--serial',required=True)
p.add_argument('--model',required=True)
p.add_argument('--mode',choices=['control','attempt'],required=True)
p.add_argument('--out',type=Path,required=True)
a=p.parse_args()
pkg='research.vsr.recovery'
def adb(*args,timeout=10):
    return subprocess.run(['adb','-s',a.serial,*args],capture_output=True,timeout=timeout,check=True).stdout
model=adb('shell','getprop','ro.product.model').decode().strip()
if a.model!=model: raise SystemExit('Unexpected model: '+model)
a.out.mkdir(exist_ok=False,parents=True)
rid=uuid.uuid4().hex
host={'runId':rid,'mode':a.mode,'model':model,'sdk':adb('shell','getprop','ro.build.version.sdk').decode().strip()}
def save(): (a.out/'host.json').write_text(json.dumps(host,indent=2)+'\n')
save()
apkpath=adb('shell','pm','path',pkg).decode().strip()
assert apkpath.startswith('package:') and apkpath.endswith('.apk') and '\n' not in apkpath
host['installedApkSHA256']=adb('shell','sha256sum',apkpath[8:]).decode().split()[0]
assert re.fullmatch('[a-f0-9]{64}',host['installedApkSHA256']);save()
adb('shell','am','force-stop',pkg)
start=adb('shell','am','start','-W','-n',pkg+'/.RecoveryProbe','--es','runId',rid,'--es','mode',a.mode).decode();(a.out/'start.txt').write_text(start)
if 'Error' in start or 'Exception' in start:raise RuntimeError(start)
pid=adb('shell','pidof',pkg).decode().strip();assert pid.isdigit()
host['pid']=int(pid);save()
def pull(suffix):
    r=subprocess.run(['adb','-s',a.serial,'exec-out','run-as',pkg,'cat','files/'+rid+suffix],capture_output=True,timeout=8)
    if r.returncode or not r.stdout or r.stdout.startswith((b'cat:',b'run-as:')):return None
    return r.stdout
end=time.monotonic()+75;t=None
while time.monotonic()<end:
    t=pull('.terminal.json')
    if t:break
    time.sleep(.45)
host['artifacts']={}
if t:
    j=json.loads(t);assert j['runId']==rid
    (a.out/'terminal.json').write_bytes(t)
for src,dst in [('.jsonl','events.jsonl'),('-before.png','before.png'),('-resume.png','resume.png'),('-advanced.png','advanced.png')]:
    b=pull(src)
    if b:
        (a.out/dst).write_bytes(b);host['artifacts'][dst]=hashlib.sha256(b).hexdigest()
(a.out/'logcat.txt').write_bytes(adb('logcat','-d','--pid='+pid,'-t','3000'))
host['terminalRetrieved']=bool(t);save()
print(t.decode() if t else 'No terminal in window; retain runId and inspect process.',flush=True)
if not t:raise SystemExit(2)
