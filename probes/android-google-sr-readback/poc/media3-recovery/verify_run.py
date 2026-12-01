"""Check independently decoded content against the saved playback clock. Run offline."""
import argparse, hashlib, json, subprocess, sys
from pathlib import Path

ap=argparse.ArgumentParser()
ap.add_argument('run',type=Path);ap.add_argument('--reader',type=Path,required=True)
a=ap.parse_args(); d=a.run
load=lambda n:json.loads((d/n).read_text())
h=load('host.json');t=load('terminal.json')
events=[json.loads(l) for l in (d/'events.jsonl').read_text().splitlines()]
assert h['runId']==t['runId'] and all(e['runId']==t['runId'] and e['mode']==h['mode'] for e in events)
assert all(e['elapsedMs']<=f['elapsedMs'] for e,f in zip(events,events[1:]))
def pick(action,cond=lambda e:True):
    found=[e for e in events if e['action']==action and cond(e)]
    if len(found)!=1:raise ValueError((action,len(found)))
    return found[0]
checks={};samples={}
for key in ['before','resume','advanced']:
    p=d/(key+'.png')
    assert hashlib.sha256(p.read_bytes()).hexdigest()==h['artifacts'][p.name]
    result=json.loads(subprocess.check_output([sys.executable,a.reader,'read','--png',p],stderr=subprocess.DEVNULL))
    ev=pick('capture_success',lambda e:('-'+key+'.png') in e.get('details',''))
    n=result.get('frame_id')
    samples[key]={'valid':result.get('valid',False),'frameId':n,'positionMs':ev['positionMs'],'elapsedMs':ev['elapsedMs'],'generation':ev['generation'],'reasonIfInvalid':result.get('error')}
    checks[key+'FrameMatchesPosition']=bool(result.get('valid') and abs(n-ev['positionMs']*30/1000)<=3)
before,resume,advanced=(samples[k] for k in ('before','resume','advanced'))
checks['validResumeFromCheckpoint']=bool(all(s['valid'] for s in [before,resume,advanced]) and abs(before['frameId']-resume['frameId'])<=3 and advanced['frameId']-resume['frameId']>=30)
checks['restoredRequestedCheckpoint']=t['checkpointMs']>=3000 and resume['positionMs']==t['checkpointMs']
checks['ended']=t['reason']=='STATE_ENDED' and t['positionAtEnd']==30000
checks['releaseCountsMatch']=t['releaseCount']==t['generationCount']==(3 if h['mode']=='attempt' else 2)
fs=[e for e in events if e['action']=='fallback']
checks['routeAndFailure']=len(fs)==t['fallbackCount']==(1 if h['mode']=='attempt' else 0)
if fs:checks['expectedDeviceError']='ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED' in fs[0].get('details','') and 'Device not supported' in fs[0].get('causeChain','')
checks['replacedGeneration']=resume['generation']==advanced['generation'] and before['generation']<resume['generation']
first=pick('first_frame_replacement')
checkpoint=pick('checkpoint_saved')
output={'criteriaMet':all(checks.values()),'checks':checks,'samples':samples,'firstFrameEventMinusCheckpointMs':first['elapsedMs']-checkpoint['elapsedMs'],'firstFrameEventMinusBeforeCaptureDoneMs':first['elapsedMs']-before['elapsedMs'],'timingScope':'Wall clock: app events, includes rebuilding and test readback. Not physical freeze, audio gap or enhancement latency.','deviceReason':fs[0].get('causeChain') if fs else None,'newPlayerGenerations':t['generationCount'],'closedPlayers':t['releaseCount']}
with (d/'visual-acceptance.json').open('x') as f:f.write(json.dumps(output,indent=2)+'\n')
print(h['mode'],output['criteriaMet'],[s['frameId'] for s in (before,resume,advanced)],{k:v for k,v in checks.items() if not v})
