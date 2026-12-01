import json
import math
import os
import sys
from PIL import Image, ImageChops, ImageStat

if len(sys.argv) != 5:
    sys.exit(1)

dir_path, cap_path, target_str, out_path = sys.argv[1:5]
if os.path.exists(out_path):
    sys.exit(1)

try:
    target = int(target_str)
    if target < 0:
        sys.exit(1)
except ValueError:
    sys.exit(1)

files = sorted(os.listdir(dir_path))
if not (1 <= len(files) <= 150) or target >= len(files):
    sys.exit(1)
for i, f in enumerate(files):
    if f != f"{i:03d}.png":
        sys.exit(1)

cap = Image.open(cap_path)
if cap.size != (1920, 1080):
    sys.exit(1)

BOX = getattr(Image, "Resampling", Image).BOX
M = (0.2126, 0.7152, 0.0722, 0)
ROI = (0, 140, 1920, 940)


def get_roi_gray(im):
    if im.size != (1920, 1080):
        sys.exit(1)
    return im.crop(ROI).convert("RGB").convert("L", M)


cap_rgba = cap.convert("RGBA")
min_alpha = cap_rgba.getchannel("A").crop(ROI).getextrema()[0]
if min_alpha < 255:
    with open(out_path, "w") as f:
        json.dump({"accepted": False, "status": "rejected", "reason": "non_opaque_video_roi", "min_alpha": int(min_alpha)}, f)
    sys.exit(0)

cap_gray = get_roi_gray(cap)
cap_thumb = cap_gray.resize((128, 64), BOX)
cap_std = ImageStat.Stat(cap_thumb).stddev[0]

scores = []
for f in files:
    with Image.open(os.path.join(dir_path, f)) as im:
        thumb = get_roi_gray(im).resize((128, 64), BOX)
        scores.append(ImageStat.Stat(ImageChops.difference(cap_thumb, thumb)).mean[0])

best_idx = int(min(range(len(scores)), key=lambda i: scores[i]))
sorted_scores = sorted(scores)
margin = sorted_scores[1] - sorted_scores[0] if len(sorted_scores) > 1 else 0.0
accepted = (best_idx == target) and (margin >= 0.2) and (scores[best_idx] <= 16) and (cap_std >= 4)

out = {
    "scores": scores,
    "best_index": best_idx,
    "margin": margin,
    "runner_up_margin": margin,
    "accepted": accepted,
    "status": "accepted" if accepted else "rejected",
}

if accepted:
    with Image.open(os.path.join(dir_path, files[target])) as im:
        diff = ImageChops.difference(cap_gray, get_roi_gray(im))
    h = diff.histogram()
    tot = sum(h)
    mae = sum(i * c for i, c in enumerate(h)) / tot
    mse = sum((i**2) * c for i, c in enumerate(h)) / tot
    out.update({
        "mae": mae,
        "psnr": 10 * math.log10(65025.0 / mse) if mse > 0 else None,
        "exact": mse == 0,
    })

with open(out_path, "w") as f:
    json.dump(out, f, indent=2)
