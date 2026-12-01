#!/usr/bin/env python3
"""
Validation fixture generator and reader for video super-resolution study.
Embeds presentation-order content frame IDs (0..899) as top-left visual barcodes
into a 30s 960x540 30fps H.264/AAC video fixture, and decodes frame IDs from captured PNGs.

Diagnostic asset for frame identification only; not for quality measurement or physical timing.
"""

import argparse
import hashlib
import json
import os
import subprocess
import sys
from PIL import Image, ImageDraw

BASE_WIDTH = 960
BASE_HEIGHT = 540
TOTAL_FRAMES = 900
INSET_X = 16
INSET_Y = 16
CELL_WIDTH = 20
CELL_HEIGHT = 24

# Barcode schema:
# Cell 0: Guard Black (0)
# Cell 1: Guard White (1)
# Cell 2..5: Asymmetric sync pattern [1, 1, 0, 1]
# Cell 6..15: 10 payload bits (MSB first, representing frame 0..899)
# Cell 16..25: 10 bitwise complement bits
# Cell 26: Guard Black (0)
SYNC_BITS = [1, 1, 0, 1]
TOTAL_CELLS = 1 + 1 + len(SYNC_BITS) + 10 + 10 + 1  # 27 cells


def compute_sha256(filepath: str) -> str:
    h = hashlib.sha256()
    with open(filepath, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def probe_metadata(filepath: str) -> dict:
    cmd = [
        "ffprobe", "-v", "error",
        "-show_entries", "stream=index,codec_name,codec_type,width,height,r_frame_rate,avg_frame_rate,nb_frames",
        "-show_entries", "format=duration,nb_streams",
        "-of", "json", filepath
    ]
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if res.returncode != 0:
        raise RuntimeError(f"ffprobe failed: {res.stderr.strip()}")
    return json.loads(res.stdout)


def count_video_frames(filepath: str) -> int:
    cmd = [
        "ffprobe", "-v", "error", "-count_frames",
        "-select_streams", "v:0",
        "-show_entries", "stream=nb_read_frames",
        "-of", "csv=p=0", filepath
    ]
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if res.returncode != 0 or not res.stdout.strip().isdigit():
        raise RuntimeError(f"Failed to count frames: {res.stderr.strip()}")
    return int(res.stdout.strip())


def probe_first_packet_pts(filepath: str) -> str:
    cmd = [
        "ffprobe", "-v", "error",
        "-select_streams", "v:0",
        "-show_entries", "packet=pts_time,dts_time",
        "-read_intervals", "%+1",
        "-of", "json", filepath
    ]
    res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if res.returncode == 0:
        data = json.loads(res.stdout)
        pkts = data.get("packets", [])
        if pkts:
            return str(pkts[0].get("pts_time", "0.000000"))
    return "0.000000"


def encode_frame_bits(frame_id: int) -> list:
    payload = [(frame_id >> (9 - i)) & 1 for i in range(10)]
    complement = [1 - b for b in payload]
    return [0, 1] + SYNC_BITS + payload + complement + [0]


def generate_fixture(input_path: str, out_path: str) -> None:
    from fractions import Fraction
    import hashlib
    import json
    import os
    import subprocess
    import tempfile

    if not os.path.exists(input_path):
        raise FileNotFoundError(f"Input file not found: {input_path}")
    if os.path.exists(out_path):
        raise FileExistsError(f"Output file already exists, will not overwrite: {out_path}")
    if os.path.abspath(input_path) == os.path.abspath(out_path):
        raise ValueError("Output file path cannot be identical to input file path")

    def probe_streams(filepath: str) -> dict:
        cmd = [
            "ffprobe", "-v", "error",
            "-show_entries", "stream=index,codec_name,codec_type,width,height,pix_fmt,color_space,color_primaries,color_transfer,time_base,r_frame_rate,avg_frame_rate,nb_frames",
            "-of", "json",
            filepath
        ]
        res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=60)
        if res.returncode != 0:
            raise RuntimeError(f"ffprobe streams failed: {res.stderr.strip()}")
        return json.loads(res.stdout)

    def probe_video_frames(filepath: str, v_tb: Fraction) -> list:
        cmd = [
            "ffprobe", "-v", "error",
            "-select_streams", "v:0",
            "-show_frames",
            "-show_entries", "frame=best_effort_timestamp",
            "-of", "json",
            filepath
        ]
        res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=120)
        if res.returncode != 0:
            raise RuntimeError(f"ffprobe video frames failed: {res.stderr.strip()}")
        data = json.loads(res.stdout)
        frames = data.get("frames", [])
        pts_list = []
        for f in frames:
            ts = f.get("best_effort_timestamp")
            if ts is None:
                raise ValueError(f"Frame missing best_effort_timestamp in {filepath}")
            pts_list.append(Fraction(int(ts)) * v_tb)
        return pts_list

    def probe_aac_packets(filepath: str, a_tb: Fraction):
        cmd = [
            "ffprobe", "-v", "error",
            "-select_streams", "a:0",
            "-show_packets",
            "-show_data_hash", "sha256",
            "-of", "json",
            filepath
        ]
        res = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=60)
        if res.returncode != 0:
            raise RuntimeError(f"ffprobe aac packets failed: {res.stderr.strip()}")
        data = json.loads(res.stdout)
        packets = data.get("packets", [])
        if not packets:
            raise ValueError(f"No audio packets found in {filepath}")
        hashes = []
        times = []
        for p in packets:
            h = p.get("data_hash")
            if not h:
                raise ValueError(f"Audio packet missing data_hash in {filepath}")
            hashes.append(h)
            if "pts" in p and p["pts"] is not None:
                times.append(Fraction(int(p["pts"])) * a_tb)
            elif "pts_time" in p and p["pts_time"] is not None:
                times.append(Fraction(p["pts_time"]))
        return hashes, times

    src_meta = probe_streams(input_path)
    streams = src_meta.get("streams", [])
    v_streams = [s for s in streams if s.get("codec_type") == "video"]
    a_streams = [s for s in streams if s.get("codec_type") == "audio"]

    if len(v_streams) != 1:
        raise ValueError(f"Input must have exactly one video stream, found {len(v_streams)}")
    if len(a_streams) != 1:
        raise ValueError(f"Input must have exactly one audio stream, found {len(a_streams)}")

    v_stream = v_streams[0]
    a_stream = a_streams[0]

    if v_stream.get("codec_name") != "h264":
        raise ValueError(f"Input video codec must be h264, found {v_stream.get('codec_name')}")
    if int(v_stream.get("width", 0)) != BASE_WIDTH or int(v_stream.get("height", 0)) != BASE_HEIGHT:
        raise ValueError(
            f"Input dimensions must be {BASE_WIDTH}x{BASE_HEIGHT}, found {v_stream.get('width')}x{v_stream.get('height')}"
        )
    if v_stream.get("pix_fmt") != "yuv420p":
        raise ValueError(f"Input pixel format must be yuv420p, found {v_stream.get('pix_fmt')}")

    col_prim = v_stream.get("color_primaries")
    col_trc = v_stream.get("color_transfer") or v_stream.get("color_trc")
    col_space = v_stream.get("color_space")

    if col_prim != "bt709":
        raise ValueError(f"Input color primaries must be bt709, found {col_prim}")
    if col_trc != "bt709":
        raise ValueError(f"Input color transfer must be bt709 (SDR), found {col_trc}")
    if col_space != "bt709":
        raise ValueError(f"Input color space must be bt709, found {col_space}")

    if a_stream.get("codec_name") != "aac":
        raise ValueError(f"Input audio codec must be aac, found {a_stream.get('codec_name')}")

    v_time_base_str = v_stream.get("time_base")
    if not v_time_base_str:
        raise ValueError("Input video stream missing time_base")
    v_time_base = Fraction(v_time_base_str)

    a_time_base_str = a_stream.get("time_base")
    if not a_time_base_str:
        raise ValueError("Input audio stream missing time_base")
    a_time_base = Fraction(a_time_base_str)

    in_video_pts = probe_video_frames(input_path, v_time_base)
    if len(in_video_pts) != TOTAL_FRAMES:
        raise ValueError(f"Invalid input frame count: {len(in_video_pts)}, expected {TOTAL_FRAMES}")

    for idx, pts in enumerate(in_video_pts):
        expected_pts = Fraction(idx, 30)
        if pts != expected_pts:
            raise ValueError(f"Input video frame {idx} PTS mismatch: expected {expected_pts}, got {pts}")

    in_aac_hashes, in_aac_times = probe_aac_packets(input_path, a_time_base)
    src_hash = compute_sha256(input_path)

    # Build drawbox filter chain operating directly in YUV
    # 1. Base black stripe covering all 27 cells (Cell 0..26)
    drawbox_filters = [
        f"drawbox=x={INSET_X}:y={INSET_Y}:w={TOTAL_CELLS * CELL_WIDTH}:h={CELL_HEIGHT}:color=black:t=fill"
    ]

    # 2. Static white cells
    # Cell 1: Guard White (1)
    drawbox_filters.append(
        f"drawbox=x={INSET_X + CELL_WIDTH}:y={INSET_Y}:w={CELL_WIDTH}:h={CELL_HEIGHT}:color=white:t=fill"
    )

    # Cells 2..5: SYNC_BITS = [1, 1, 0, 1]
    for i, bit in enumerate(SYNC_BITS):
        if bit == 1:
            c_idx = 2 + i
            drawbox_filters.append(
                f"drawbox=x={INSET_X + c_idx * CELL_WIDTH}:y={INSET_Y}:w={CELL_WIDTH}:h={CELL_HEIGHT}:color=white:t=fill"
            )

    # 3. Dynamic payload cells (Cells 6..15, MSB first)
    for i in range(10):
        c_idx = 6 + i
        mask = 1 << (9 - i)
        x = INSET_X + c_idx * CELL_WIDTH
        drawbox_filters.append(
            f"drawbox=x={x}:y={INSET_Y}:w={CELL_WIDTH}:h={CELL_HEIGHT}:color=white:t=fill:enable='bitand(n,{mask})'"
        )

    # 4. Dynamic bitwise complement cells (Cells 16..25)
    for i in range(10):
        c_idx = 16 + i
        mask = 1 << (9 - i)
        x = INSET_X + c_idx * CELL_WIDTH
        drawbox_filters.append(
            f"drawbox=x={x}:y={INSET_Y}:w={CELL_WIDTH}:h={CELL_HEIGHT}:color=white:t=fill:enable='eq(bitand(n,{mask}),0)'"
        )

    # Cell 26: Guard Black (0) remains black from base stripe
    vf_str = ",".join(drawbox_filters)

    out_dir = os.path.dirname(os.path.abspath(out_path))
    if not os.path.exists(out_dir):
        raise FileNotFoundError(f"Output directory does not exist: {out_dir}")

    with tempfile.TemporaryDirectory(dir=out_dir) as tmp_dir:
        tmp_out = os.path.join(tmp_dir, "fixture_tmp.mp4")
        enc_cmd = [
            "ffmpeg", "-v", "error", "-n",
            "-i", input_path,
            "-vf", vf_str,
            "-map", "0:v:0",
            "-map", "0:a:0",
            "-c:v", "libx264",
            "-crf", "18",
            "-preset", "medium",
            "-pix_fmt", "yuv420p",
            "-color_primaries", "bt709",
            "-color_trc", "bt709",
            "-colorspace", "bt709",
            "-c:a", "copy",
            "-frames:v", str(TOTAL_FRAMES),
            tmp_out
        ]

        enc_res = subprocess.run(enc_cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=300)
        if enc_res.returncode != 0:
            raise RuntimeError(f"FFmpeg encoding failed: {enc_res.stderr.strip()}")

        # Verify output streams and metadata
        out_meta = probe_streams(tmp_out)
        out_v_streams = [s for s in out_meta.get("streams", []) if s.get("codec_type") == "video"]
        out_a_streams = [s for s in out_meta.get("streams", []) if s.get("codec_type") == "audio"]

        if len(out_v_streams) != 1:
            raise ValueError(f"Output must have exactly one video stream, found {len(out_v_streams)}")
        if len(out_a_streams) != 1:
            raise ValueError(f"Output must have exactly one audio stream, found {len(out_a_streams)}")

        out_v_stream = out_v_streams[0]
        out_a_stream = out_a_streams[0]

        if out_v_stream.get("codec_name") != "h264":
            raise ValueError(f"Output video codec must be h264, found {out_v_stream.get('codec_name')}")
        if int(out_v_stream.get("width", 0)) != BASE_WIDTH or int(out_v_stream.get("height", 0)) != BASE_HEIGHT:
            raise ValueError(
                f"Output dimensions must be {BASE_WIDTH}x{BASE_HEIGHT}, found {out_v_stream.get('width')}x{out_v_stream.get('height')}"
            )
        if out_v_stream.get("pix_fmt") != "yuv420p":
            raise ValueError(f"Output pixel format must be yuv420p, found {out_v_stream.get('pix_fmt')}")

        out_col_prim = out_v_stream.get("color_primaries")
        out_col_trc = out_v_stream.get("color_transfer") or out_v_stream.get("color_trc")
        out_col_space = out_v_stream.get("color_space")

        if out_col_prim != "bt709":
            raise ValueError(f"Output color primaries must be bt709, found {out_col_prim}")
        if out_col_trc != "bt709":
            raise ValueError(f"Output color transfer must be bt709 (SDR), found {out_col_trc}")
        if out_col_space != "bt709":
            raise ValueError(f"Output color space must be bt709, found {out_col_space}")

        if out_a_stream.get("codec_name") != "aac":
            raise ValueError(f"Output audio codec must be aac, found {out_a_stream.get('codec_name')}")

        out_v_tb = Fraction(out_v_stream.get("time_base", v_time_base_str))
        out_video_pts = probe_video_frames(tmp_out, out_v_tb)

        if len(out_video_pts) != TOTAL_FRAMES:
            raise ValueError(f"Output frame count mismatch: got {len(out_video_pts)}, expected {TOTAL_FRAMES}")

        for idx, (in_pts, out_pts_val) in enumerate(zip(in_video_pts, out_video_pts)):
            if out_pts_val != in_pts:
                raise ValueError(f"Output frame {idx} PTS mismatch: expected {in_pts}, got {out_pts_val}")

        out_a_tb = Fraction(out_a_stream.get("time_base", a_time_base_str))
        out_aac_hashes, out_aac_times = probe_aac_packets(tmp_out, out_a_tb)

        if len(out_aac_hashes) != len(in_aac_hashes):
            raise ValueError(
                f"Output AAC packet count mismatch: got {len(out_aac_hashes)}, expected {len(in_aac_hashes)}"
            )

        if out_aac_hashes != in_aac_hashes:
            raise ValueError("Output AAC packet payload hashes do not match input AAC packets")

        if out_aac_times != in_aac_times:
            raise ValueError("Output AAC packet timestamps do not match input AAC packet timestamps")

        out_hash = compute_sha256(tmp_out)
        out_pts_start = probe_first_packet_pts(tmp_out)

        # Atomic installation via hardlink under same parent directory
        try:
            os.link(tmp_out, out_path)
        except FileExistsError:
            raise FileExistsError(f"Output file already exists, will not overwrite: {out_path}")

    receipt = {
        "status": "success",
        "disclaimer": "Diagnostic asset for frame identification only; not for quality measurement or physical timing.",
        "source": {
            "path": os.path.abspath(input_path),
            "sha256": src_hash,
            "width": BASE_WIDTH,
            "height": BASE_HEIGHT,
            "frame_count": TOTAL_FRAMES,
            "fps": 30.0
        },
        "output": {
            "path": os.path.abspath(out_path),
            "sha256": out_hash,
            "width": BASE_WIDTH,
            "height": BASE_HEIGHT,
            "frames_written": TOTAL_FRAMES,
            "pts_start": out_pts_start,
            "pts_sanity": "verified_30hz_sequence",
            "audio_preserved": True
        }
    }
    print(json.dumps(receipt, indent=2))


def read_framecode(png_path: str) -> dict:
    if not os.path.exists(png_path):
        return {
            "valid": False,
            "error": "file_not_found",
            "details": f"File does not exist: {png_path}"
        }

    try:
        img = Image.open(png_path)
        img.load()
    except Exception as e:
        return {
            "valid": False,
            "error": "unreadable_image",
            "details": str(e)
        }

    w, h = img.size
    if h == 0 or w == 0:
        return {
            "valid": False,
            "error": "empty_image",
            "details": f"Zero dimension: {w}x{h}"
        }

    aspect = w / h
    if abs(aspect - (16.0 / 9.0)) > 0.02:
        return {
            "valid": False,
            "error": "odd_aspect_ratio",
            "details": f"Expected 16:9 aspect ratio, got {w}x{h} (ratio {aspect:.4f})"
        }

    scale = w / BASE_WIDTH
    inset_x = int(round(INSET_X * scale))
    inset_y = int(round(INSET_Y * scale))
    cell_w = CELL_WIDTH * scale
    cell_h = CELL_HEIGHT * scale

    gray = img.convert("L")
    cell_means = []

    for i in range(TOTAL_CELLS):
        x_start = inset_x + i * cell_w
        x_end = inset_x + (i + 1) * cell_w
        y_start = inset_y
        y_end = inset_y + cell_h

        # Central 50% spatial sampling to reject edge transition blur
        cx0 = int(round(x_start + 0.25 * cell_w))
        cx1 = int(round(x_end - 0.25 * cell_w))
        cy0 = int(round(y_start + 0.25 * cell_h))
        cy1 = int(round(y_end - 0.25 * cell_h))

        if cx1 <= cx0:
            cx1 = cx0 + 1
        if cy1 <= cy0:
            cy1 = cy0 + 1

        if cx1 > w or cy1 > h or cx0 < 0 or cy0 < 0:
            return {
                "valid": False,
                "error": "out_of_bounds",
                "details": f"Barcode coordinates extend outside image: ({cx0},{cy0})-({cx1},{cy1})"
            }

        crop = gray.crop((cx0, cy0, cx1, cy1))
        pixels = list(crop.getdata())
        cell_means.append(sum(pixels) / len(pixels))

    black_level = cell_means[0]
    white_level = cell_means[1]
    contrast = white_level - black_level

    if white_level < 35.0 and black_level < 35.0:
        return {
            "valid": False,
            "error": "black_frame",
            "details": f"All-black capture detected: black={black_level:.1f}, white={white_level:.1f}"
        }

    if contrast < 50.0:
        return {
            "valid": False,
            "error": "insufficient_contrast",
            "details": f"Contrast {contrast:.1f} < 50.0 (black={black_level:.1f}, white={white_level:.1f})"
        }

    threshold = (black_level + white_level) / 2.0
    bits = [1 if m >= threshold else 0 for m in cell_means]

    extracted_sync = bits[2:6]
    if extracted_sync != SYNC_BITS:
        return {
            "valid": False,
            "error": "sync_mismatch",
            "details": f"Expected sync {SYNC_BITS}, got {extracted_sync}"
        }

    payload = bits[6:16]
    complement = bits[16:26]
    for idx in range(10):
        if payload[idx] == complement[idx]:
            return {
                "valid": False,
                "error": "complement_mismatch",
                "details": f"Bit {idx} complement failed: payload={payload[idx]}, complement={complement[idx]}"
            }

    end_guard = bits[26]
    if end_guard != 0:
        return {
            "valid": False,
            "error": "corrupted_end_guard",
            "details": f"Expected end guard 0, got {end_guard}"
        }

    frame_id = 0
    for b in payload:
        frame_id = (frame_id << 1) | b

    if not (0 <= frame_id < TOTAL_FRAMES):
        return {
            "valid": False,
            "error": "out_of_range",
            "details": f"Decoded frame ID {frame_id} outside valid range [0, {TOTAL_FRAMES - 1}]"
        }

    return {
        "valid": True,
        "frame_id": frame_id,
        "payload_binary": "".join(str(b) for b in payload),
        "contrast": round(contrast, 2),
        "black_level": round(black_level, 2),
        "white_level": round(white_level, 2),
        "threshold": round(threshold, 2)
    }


def main():
    parser = argparse.ArgumentParser(
        description="Host-side validation fixture tool for video super-resolution frame tracking."
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    gen_parser = subparsers.add_parser("generate", help="Generate fixture video with embedded framecodes")
    gen_parser.add_argument("--input", required=True, help="Input 960x540 30fps H264 AAC 900-frame video path")
    gen_parser.add_argument("--out", required=True, help="Output MP4 path")

    read_parser = subparsers.add_parser("read", help="Read embedded framecode from captured PNG")
    read_parser.add_argument("--png", required=True, help="Path to captured PNG image")

    args = parser.parse_args()

    if args.command == "generate":
        generate_fixture(args.input, args.out)
    elif args.command == "read":
        result = read_framecode(args.png)
        print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
