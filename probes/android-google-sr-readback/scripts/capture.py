"""Offline research operator: capture with the archived v2 driver. No reservation or release.
Usage: python3 capture.py pixel SERIAL PATH_TO_V2_DRIVER_DIR NEW_OUTPUT_DIRECTORY
Test only: replace pixel with control on an isolated read-only VsrBaselineNoGms emulator-<port>.
"""
import hashlib,json,re,sys,time,struct,subprocess as sp
from decimal import Decimal
from pathlib import Path
from PIL import Image
mode,serial,bundle,out=sys.argv[1:];bundle=Path(bundle);out=Path(out)
if not ((mode=='pixel' and re.fullmatch(r'(?:localhost|127\.0\.0\.1):[0-9]+',serial)) or (mode=='control' and re.fullmatch(r'emulator-[0-9]+',serial))):sys.exit('Wrong transport for requested mode')
adb=Path.home()/'Library/Android/sdk/platform-tools/adb'; cmd=[str(adb),'-s',serial]; deadline=time.monotonic()+240
def left():return deadline-time.monotonic()
def get(*args,cap=9):
 if left()<1:raise TimeoutError('Stop now; return device in Studio')
 return sp.check_output(cmd+list(map(str,args)),timeout=min(cap,left()),stderr=sp.STDOUT)
def txt(*args):return get(*args).decode().strip()
def save(p,obj):p.write_text(json.dumps(obj,indent=2)+'\n')
def ns(t):return int(Decimal(t)*1000000000)
def digest(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def verify_png(p):
 with Image.open(p) as im:assert im.format=='PNG';im.verify()
def poll_host(p):
 try:return json.loads(p.read_text())
 except (FileNotFoundError,json.JSONDecodeError):return {}
model=txt('shell','getprop','ro.product.model'); product=txt('shell','getprop','ro.product.device');sdk=txt('shell','getprop','ro.build.version.sdk')
if mode=='pixel':
 if (model,product,sdk)!=('Pixel 9a','tegu','35'):sys.exit('Wrong Pixel identity')
elif not (model=='Android SDK built for arm64' and sdk=='36' and txt('emu','avd','name').splitlines()[0]=='VsrBaselineNoGms' and not txt('shell','pm','list','packages','com.google.android.gms')):sys.exit('Wrong control identity')
driver=bundle/'scripts/run-natural-quality.py';apk=bundle/'poc/quality-app/quality-beta09-debug.apk'
if digest(apk)!='da4f547fa9432aaef35eca5215ce821b5c1242fe640c2fcb2e7948df75c4ec9b':sys.exit('Wrong v2 APK')
mod=bundle/'poc/google-module-install'; assert digest(mod/'module-probe-beta09-debug.apk')==json.loads((mod/'build-receipt.json').read_text())['sha256']
out.mkdir(parents=True,exist_ok=False)
save(out/'protocol.json',dict(model=model,product=product,api=sdk,apk=digest(apk),driver=digest(driver),target='motion 1000 ms / zero-based source frame 24',timeSelection='Last screenshot ending strictly before sampling end; Original: start after this run has shown a nonzero texture PTS, then verify target content independently. Upscale: start at or after the target callback. No image-based selection. Source identity, same-run view geometry and A/A-prime comparability require separate review.',runningOn=mode))
def window(receipt, requested, lines):
 end=receipt['sampling_timing_ns']['sampling_end_mono_ns'];target=receipt['request']['target_pts_us']
 assert type(end) is int and end>0 and type(target) is int and target==1000000
 if requested=='upscale':
  cb=[e['elapsed_realtime_ns'] for e in receipt['callback_events'] if e['pts_us']==target]
  floor=cb
 else:
  cb=[]
  floor=[e['elapsed_realtime_ns'] for e in receipt['observed_texture_events'] if 0<e['timestamp_ns']<=target*1000]
 assert all(type(t) is int and t>0 for t in floor)
 bounds=[]
 for i,line in enumerate(lines):
  bits=line.split()
  if not bits:continue
  if len(bits)!=3 or not bits[0].isdigit() or int(bits[0])!=len(bounds) or not all(re.fullmatch(r'[0-9]+[.][0-9]{2}',s) for s in bits[1:]):raise ValueError('Malformed screenshot interval: '+line[:90])
  start,stop=ns(bits[1]),ns(bits[2])
  assert start<=stop and (not bounds or bounds[-1][2]-10000000<=start)
  bounds.append((int(bits[0]),start,stop+10000000))
 possible=[r for r in bounds if floor and min(floor)<=r[1] and r[2]<end]
 return end,cb,bounds,possible

def arm(name,requested,provision):
 if left()<30: raise TimeoutError('Less than 30 seconds remain in local operator budget')
 root=out/name;root.mkdir();dest=root/'driver';capture=None;stream=None;caplog=None;remote=None
 launch=[sys.executable,str(driver),'--adb',str(adb),'--serial',serial,'--expect-model',model,'--out',str(dest),'--clip','motion','--target-ms','1000','--modes',requested]+(['--provision-module'] if provision else [])
 with (root/'driver.log').open('wb') as log:
  runner=sp.Popen(launch,stdout=log,stderr=sp.STDOUT)
  try:
   rid=None
   while left()>12:
    h=poll_host(dest/'host.json');runs=h.get('runs',[])
    if runs:
     assert len(runs)==1 and runs[0]['requestedMode']==requested;rid=runs[0]['runId'];assert re.fullmatch('[a-f0-9]{32}',rid);break
    if runner.poll() is not None: break
    time.sleep(.03)
   if rid is None:
    terminal=poll_host(dest/'module-terminal.json');h=poll_host(dest/'host.json')
    if terminal:assert terminal['runId']==h.get('moduleRunId')
    save(root/'selection.json',dict(captureStarted=False,playbackObserved=False,moduleState=terminal.get('state'),driverExit=runner.poll(),moduleRunId=h.get('moduleRunId')))
    return 'no-playback'
   remote='/data/local/tmp/vsr_cap_'+rid
   # Create only this exact fresh run directory; do not attach to stale data.
   get('shell','mkdir',remote)
   script=f'''cd {remote} || exit 31
i=0
while [ "$i" -lt 90 ] && [ ! -f stop ]; do
 # Stop before another ring rotation once this exact app run has published its terminal receipt.
 if run-as research.vsr.quality test -f "files/{rid}.json"; then break; fi
 read -r a rest </proc/uptime || exit 32
 screencap "$i.raw" || exit 33
 read -r b rest </proc/uptime || exit 34
 echo "$i $a $b"
 if [ "$i" -ge 24 ]; then rm -f "$((i-24)).raw" || exit 35; fi
 i=$((i+1))
 sleep 0.15
done
'''
   stream=(root/'intervals.txt').open('wb');caplog=(root/'capture.log').open('wb')
   capture=sp.Popen(cmd+['shell','sh','-s'],stdin=sp.PIPE,stdout=stream,stderr=caplog);capture.stdin.write(script.encode());capture.stdin.close()
   rc=runner.wait(timeout=max(.1,left()-12))
   # Stop observer before post-terminal controls. Never substitute a later picture.
   get('shell','touch',remote+'/stop');capture_rc=capture.wait(timeout=min(12,max(.1,left())));stream.flush();caplog.flush()
   a=poll_host(dest/(rid+'.json'))
   if a.get('runId')!=rid:
    save(root/'selection.json',dict(runId=rid,driverExit=rc,captureExit=capture_rc,captureStarted=True,result='no-same-run-playback-receipt'));return 'no-playback-receipt'
   assert a['request']['target_pts_us']==1000000 and a['request']['requested_mode']==requested
   end,cb,bounds,possible=window(a,requested,(root/'intervals.txt').read_text().splitlines())
   selected=max(possible,key=lambda r:r[2]) if possible and capture_rc==0 else None
   if selected:
    raw=root/'selected.raw'
    get('pull',remote+'/'+str(selected[0])+'.raw',raw,cap=22)
    data=raw.read_bytes();w,h,fmt=struct.unpack_from('<III',data)
    assert w>0 and h>0 and fmt in (1,2) and len(data)-w*h*4==16, 'unsupported screencap header or incomplete data'
    image=Image.frombytes('RGBA',(w,h),data[16:])
    if fmt==2:image=image.convert('RGB')
    image.save(root/'pre.png');verify_png(root/'pre.png')
   # Record geometry from this run's app specifically; do not accept a guessed crop.
   view=txt('shell','dumpsys','activity','top','-a')
   focused=view.rsplit('ACTIVITY research.vsr.quality/.SurfaceProbe',1)
   geometry=[] if len(focused)!=2 or 'View Hierarchy:' not in focused[-1] else focused[-1].split('View Hierarchy:',1)[1].split('Looper (',1)[0].strip().splitlines()
   (root/'geometry.txt').write_text('\n'.join(geometry)+'\n')
   late=txt('shell',f'cd {remote} && {{ read -r a rest </proc/uptime; screencap -p late.png && {{ read -r b rest </proc/uptime; echo "$a $b"; }}; }}').split()
   assert len(late)==2 and ns(late[0])>end;get('pull',remote+'/late.png',root/'post.png',cap=15);verify_png(root/'post.png')
   texture=dest/(rid+'.png')
   if texture.exists():verify_png(texture)
   info=dict(runId=rid,mode=requested,actualRoute=a['actual_route'],captureStarted=True,driverExit=rc,captureExit=capture_rc,stageErrors=a['stage_errors'],targetCallbackElapsedNs=cb,selected=selected,eligible=len(possible),n=len(bounds),samplingEndNs=end,postTimeNs=[ns(late[0]),ns(late[1])+10000000],preSha256=digest(root/'pre.png') if selected else None,postSha256=digest(root/'post.png'),textureSha256=digest(texture) if texture.exists() else None,textureStatus=a['bitmap_sampling']['capture_status'],geometryObserved=any('TextureView{' in line for line in geometry))
   save(root/'selection.json',info)
   print(name,requested,a['actual_route'],'selected',selected,'texture',texture.exists(),flush=True)
   if rc or capture_rc or a['actual_route']!=requested or (requested=='upscale' and (not cb or a['stage_errors'])):return 'route-or-driver-inconclusive'
   if not selected or not info['geometryObserved'] or a['stage_errors']:return 'screen-or-geometry-inconclusive'
   return 'collected'
  finally:
   if runner.poll() is None:
    runner.terminate()
    try:runner.wait(timeout=3)
    except sp.TimeoutExpired:runner.kill();runner.wait(timeout=2)
   if capture is not None and capture.poll() is None:
    try:get('shell','touch',remote+'/stop');capture.wait(timeout=5)
    except (OSError,sp.SubprocessError,TimeoutError):capture.kill();capture.wait(timeout=3)
   if stream:stream.close()
   if caplog:caplog.close()
   # Preserve the tiny bounded research scratch until Studio erases the lab device.
for name,req,prov in [('A','original',False),('B','upscale',True),('A-prime','original',False)]:
 try:status=arm(name,req,prov)
 except Exception as exc:
  status='operator-or-transport-error'; armRoot=out/name;armRoot.mkdir(exist_ok=True)
  fail=dict(status=status,error=type(exc).__name__,detail=str(exc)[:500],returnDeviceNow=True)
  save(armRoot/'error.json',fail); print(fail,flush=True)
 if status!='collected':
  save(out/'terminal.json',dict(status=status,stoppedAt=name,returnDeviceNow=True));print(name,status,'RETURN DEVICE',flush=True);sys.exit(2)
save(out/'terminal.json',dict(status='collected-for-offline-checks',returnDeviceNow=True));print('RETURN DEVICE NOW; visual/clock checks pending')
