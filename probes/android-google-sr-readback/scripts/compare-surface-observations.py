"""Compare collected device readbacks. Requires Pillow; provides no display timing metric."""
import argparse
import json
from pathlib import Path
from PIL import Image, ImageChops, ImageStat

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("directory", type=Path)
p.add_argument("--out", type=Path, required=True)
args = p.parse_args()
d = args.directory
host = json.loads((d/"host.json").read_text())
ids = [s["runId"] for s in host["runs"]]
rows = [json.loads((d/(rid+".json")).read_text()) for rid in ids]
if len(rows) != 3 or [s["request"]["requested_mode"] for s in rows] != ["original","upscale","original"]:
    raise SystemExit("Exactly original/upscale/original required")
if [s["runId"] for s in rows] != ids: raise SystemExit("runId mismatch")
images = [Image.open(d/(rid+".png")).convert("RGB") for rid in ids]
def diff(i,j):
    if images[i].size != images[j].size: return None
    delta = ImageChops.difference(images[i],images[j])
    bands=delta.split(); anydiff=ImageChops.lighter(ImageChops.lighter(bands[0],bands[1]),bands[2])
    return {"changedRgbPixels":images[i].width*images[i].height-anydiff.histogram()[0],
            "maxChannelDelta8bit":max(hi for _,hi in delta.getextrema()),
            "meanAbsolute8bitByChannel":ImageStat.Stat(delta).mean}
aa=diff(0,2); ab=diff(0,1)
routes=[s["actual_route"] for s in rows]
paired=[(s["last_submitted_pts_us"]==s["request"]["target_pts_us"]
         and s["bitmap_sampling"].get("direct_timestamp_before_ns",s["bitmap_sampling"]["timestamp_before_ns"])==s["bitmap_sampling"].get("direct_timestamp_after_ns",s["bitmap_sampling"]["timestamp_after_ns"])==1000*s["request"]["target_pts_us"]
         and not s["bitmap_sampling"]["is_null"] and not s["bitmap_sampling"]["is_black"]) for s in rows]
samepts=len({s["request"]["target_pts_us"] for s in rows})==1
sameview=all(s["layout_view_dims"]==rows[0]["layout_view_dims"] for s in rows)
errors=[s["stage_errors"] for s in rows]
o={"runIds":ids,"actualRoutes":routes,"sourceTargetMatched":paired,"sameTarget":samepts,
   "sameReportedView":sameview,"reportedViews":[s["layout_view_dims"] for s in rows],
   "pngDimensions":[list(i.size) for i in images],"errors":errors,"A_Aprime":aa,"A_B":ab,
   "distinctUpscaleReadbackCandidate":bool(aa and ab and aa["changedRgbPixels"]==0 and ab["changedRgbPixels"]>0
       and all(paired) and samepts and sameview and not any(errors) and routes==["original","upscale","original"]),
   "scope":"Device TextureView sample; verify run options, geometry and source provenance before attribution. Difference alone does not prove a gain in detail, physical presentation cadence, power, or the algorithm's internal resolution."}
args.out.write_text(json.dumps(o,indent=2)+"\n")
print(json.dumps({k:o[k] for k in ("actualRoutes","sourceTargetMatched","A_Aprime","A_B","distinctUpscaleReadbackCandidate")}))
