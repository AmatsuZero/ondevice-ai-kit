#!/usr/bin/env python3
"""Offline OpenVoice streaming C-ABI regression test and benchmark; stdlib only."""
import argparse
import ctypes
import hashlib
import os
import sys
import time
import wave

OUT_RATE = 22050
VOICES = ("voiceA", "voiceB", "voiceC")

OVEmit = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.POINTER(ctypes.c_int16), ctypes.c_size_t)


def fail(msg):
    print("FAIL: " + msg, file=sys.stderr)
    raise SystemExit(1)


class StreamLib:
    def __init__(self, path):
        self.lib = ctypes.CDLL(path)

        self.create = self.lib.openvoice_stream_create
        self.create.argtypes = [ctypes.c_char_p, ctypes.POINTER(ctypes.c_void_p)]
        self.create.restype = ctypes.c_int

        self.begin = self.lib.openvoice_stream_begin
        self.begin.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int]
        self.begin.restype = ctypes.c_int

        self.push = self.lib.openvoice_stream_push
        self.push.argtypes = [
            ctypes.c_void_p,
            ctypes.POINTER(ctypes.c_int16),
            ctypes.c_size_t,
            OVEmit,
            ctypes.c_void_p,
        ]
        self.push.restype = ctypes.c_int

        self.finish = self.lib.openvoice_stream_finish
        self.finish.argtypes = [ctypes.c_void_p, OVEmit, ctypes.c_void_p]
        self.finish.restype = ctypes.c_int

        self.abort = self.lib.openvoice_stream_abort
        self.abort.argtypes = [ctypes.c_void_p]
        self.abort.restype = None

        self.destroy = self.lib.openvoice_stream_destroy
        self.destroy.argtypes = [ctypes.c_void_p]
        self.destroy.restype = None


class ManagedStream:
    def __init__(self, lib, assets_bytes):
        self.lib = lib
        self.assets_bytes = assets_bytes
        self.ptr = ctypes.c_void_p()
        self.create_sec = 0.0

    def __enter__(self):
        t0 = time.monotonic()
        rc = self.lib.create(self.assets_bytes, ctypes.byref(self.ptr))
        self.create_sec = time.monotonic() - t0
        if rc != 0 or not self.ptr.value:
            if self.ptr.value:
                self.lib.destroy(self.ptr)
                self.ptr = ctypes.c_void_p()
            fail("openvoice_stream_create failed: rc=%d" % rc)
        return self

    def __exit__(self, exc_type, exc, tb):
        if self.ptr.value:
            self.lib.destroy(self.ptr)
            self.ptr = ctypes.c_void_p()


class EmitCollector:
    def __init__(self):
        self.chunks = []
        self.total_frames = 0
        self.block_count = 0
        self.nonzero_blocks = 0
        self.first_nonzero_block = None
        self.first_nonzero_wall = None
        self.first_nonzero_frames = 0
        self.first_nonzero_input_sec = None
        self._current_input_sec = 0.0
        self._cb = OVEmit(self._on_emit)

    @property
    def callback(self):
        return self._cb

    def set_input_sec(self, sec):
        self._current_input_sec = sec

    def _on_emit(self, _ctx, pcm_ptr, frames):
        if not pcm_ptr or frames == 0:
            return
        raw = ctypes.string_at(pcm_ptr, frames * 2)
        self.chunks.append(raw)
        self.total_frames += frames
        if any(raw):
            self.nonzero_blocks += 1
            if self.first_nonzero_block is None:
                self.first_nonzero_block = self.block_count
                self.first_nonzero_wall = time.monotonic()
                self.first_nonzero_frames = self.total_frames
                self.first_nonzero_input_sec = self._current_input_sec
        self.block_count += 1

    def pcm_bytes(self):
        return b"".join(self.chunks)


def read_wav_mono16(path):
    with wave.open(path, "rb") as w:
        n = w.getnframes()
        ch = w.getnchannels()
        sw = w.getsampwidth()
        fr = w.getframerate()
        data = w.readframes(n)
    if ch != 1 or sw != 2 or fr <= 0 or n <= 0:
        fail("speech wav must be PCM16 mono with >0 frames, got ch=%d sw=%d fr=%d n=%d" % (ch, sw, fr, n))
    if not any(data):
        fail("speech wav PCM is all-zero")
    return fr, n, data


def repeat_pcm_to_seconds(pcm_bytes, src_rate, seconds):
    target_frames = int(round(seconds * src_rate))
    if target_frames <= 0:
        fail("target_frames must be > 0")
    target_bytes = target_frames * 2
    if len(pcm_bytes) >= target_bytes:
        return pcm_bytes[:target_bytes]
    reps = (target_bytes + len(pcm_bytes) - 1) // len(pcm_bytes)
    return (pcm_bytes * reps)[:target_bytes]


def run_stream_pass(lib, stream_ptr, voice, src_rate, pcm_bytes, chunk_frames, pace=False, window_sec=5.0):
    total_frames = len(pcm_bytes) // 2
    arr = (ctypes.c_int16 * total_frames).from_buffer_copy(pcm_bytes)
    base_addr = ctypes.addressof(arr)
    collector = EmitCollector()

    t_start = time.monotonic()
    rc = lib.begin(stream_ptr, voice.encode("utf-8"), src_rate)
    if rc != 0:
        fail("openvoice_stream_begin(%s) failed: rc=%d" % (voice, rc))
    begin_dt = time.monotonic() - t_start

    cap_sec = 0.0
    sim_proc_sec = 0.0
    max_push_sec = 0.0
    peak_backlog_sec = 0.0

    win_idx = 0
    win_audio_sec = 0.0
    win_wall_sec = 0.0
    win_max_push_sec = 0.0
    win_peak_backlog_sec = 0.0
    win_prev_frames = 0
    windows = []

    offset = 0
    while offset < total_frames:
        n = min(chunk_frames, total_frames - offset)
        chunk_dur = n / float(src_rate)
        cap_sec += chunk_dur
        if pace:
            target_wall = t_start + cap_sec
            now = time.monotonic()
            if now < target_wall:
                time.sleep(target_wall - now)
        collector.set_input_sec(cap_sec)

        ptr = ctypes.cast(base_addr + offset * 2, ctypes.POINTER(ctypes.c_int16))
        t0 = time.monotonic()
        rc = lib.push(stream_ptr, ptr, n, collector.callback, None)
        dt = time.monotonic() - t0
        if rc != 0:
            fail("openvoice_stream_push(%s) failed at frame %d: rc=%d" % (voice, offset, rc))

        sim_proc_sec = max(sim_proc_sec, cap_sec) + dt
        backlog_sec = max(0.0, sim_proc_sec - cap_sec)
        if dt > max_push_sec:
            max_push_sec = dt
        if backlog_sec > peak_backlog_sec:
            peak_backlog_sec = backlog_sec

        win_audio_sec += chunk_dur
        win_wall_sec += dt
        if dt > win_max_push_sec:
            win_max_push_sec = dt
        if backlog_sec > win_peak_backlog_sec:
            win_peak_backlog_sec = backlog_sec

        offset += n
        if win_audio_sec >= window_sec or offset >= total_frames:
            emitted = collector.total_frames - win_prev_frames
            windows.append({
                "start_s": win_idx * window_sec,
                "end_s": cap_sec,
                "audio_s": win_audio_sec,
                "wall_s": win_wall_sec,
                "max_push_ms": win_max_push_sec * 1000.0,
                "peak_backlog_s": win_peak_backlog_sec,
                "emitted_frames": emitted,
            })
            win_idx += 1
            win_audio_sec = 0.0
            win_wall_sec = 0.0
            win_max_push_sec = 0.0
            win_peak_backlog_sec = 0.0
            win_prev_frames = collector.total_frames

    pre_finish_nonzero = collector.first_nonzero_block is not None
    pre_finish_frames = collector.total_frames
    pre_finish_input_sec = collector.first_nonzero_input_sec
    pre_finish_wall_sec = (
        (collector.first_nonzero_wall - t_start) if collector.first_nonzero_wall is not None else None
    )

    t_fin0 = time.monotonic()
    rc = lib.finish(stream_ptr, collector.callback, None)
    fin_dt = time.monotonic() - t_fin0
    if rc != 0:
        fail("openvoice_stream_finish(%s) failed: rc=%d" % (voice, rc))

    total_wall = time.monotonic() - t_start
    end_backlog_sec = max(0.0, (sim_proc_sec + fin_dt) - cap_sec)
    if end_backlog_sec > peak_backlog_sec:
        peak_backlog_sec = end_backlog_sec

    out_pcm = collector.pcm_bytes()
    if not out_pcm or not any(out_pcm):
        fail("%s produced empty or all-zero output" % voice)
    expected_out_frames = int(round(total_frames * float(OUT_RATE) / float(src_rate)))
    if abs(collector.total_frames - expected_out_frames) > 1:
        fail(
            "%s output length mismatch: got=%d expected=%d (+/-1)"
            % (voice, collector.total_frames, expected_out_frames)
        )

    return {
        "voice": voice,
        "input_sec": cap_sec,
        "begin_ms": begin_dt * 1000.0,
        "finish_ms": fin_dt * 1000.0,
        "total_wall_s": total_wall,
        "rtf": total_wall / cap_sec if cap_sec > 0 else 0.0,
        "max_push_ms": max_push_sec * 1000.0,
        "peak_backlog_s": peak_backlog_sec,
        "end_backlog_s": end_backlog_sec,
        "pre_finish_nonzero": pre_finish_nonzero,
        "pre_finish_frames": pre_finish_frames,
        "pre_finish_input_s": pre_finish_input_sec,
        "pre_finish_wall_s": pre_finish_wall_sec,
        "total_out_frames": collector.total_frames,
        "sha256": hashlib.sha256(out_pcm).hexdigest()[:16],
        "pcm": out_pcm,
        "windows": windows,
    }


def print_pass_report(label, res):
    if not res["pre_finish_nonzero"]:
        fail("%s: no nonzero block emitted before finish()" % label)
    print(
        "%s voice=%s in=%.2fs wall=%.3fs rtf=%.3f begin=%.1fms finish=%.1fms "
        "high_water=%.2fms peak_backlog=%.3fs end_backlog=%.3fs "
        "pre_finish_nz=@%.2fs(%.3fs wall, %d pre_frames) out_frames=%d(%dHz) sha=%s"
        % (
            label,
            res["voice"],
            res["input_sec"],
            res["total_wall_s"],
            res["rtf"],
            res["begin_ms"],
            res["finish_ms"],
            res["max_push_ms"],
            res["peak_backlog_s"],
            res["end_backlog_s"],
            res["pre_finish_input_s"],
            res["pre_finish_wall_s"],
            res["pre_finish_frames"],
            res["total_out_frames"],
            OUT_RATE,
            res["sha256"],
        )
    )
    for i, w in enumerate(res["windows"]):
        w_rtf = w["wall_s"] / w["audio_s"] if w["audio_s"] > 0 else 0.0
        print(
            "  win %.1f-%.1fs wall=%.3fs rtf=%.3f high_water=%.2fms backlog=%.3fs frames=%d"
            % (
                w["start_s"],
                w["end_s"],
                w["wall_s"],
                w_rtf,
                w["max_push_ms"],
                w["peak_backlog_s"],
                w["emitted_frames"],
            )
        )
        if i > 0 and w["audio_s"] >= 5.0 - 1e-6 and w["emitted_frames"] <= 0:
            fail("%s: window %.1f-%.1fs emitted 0 samples" % (label, w["start_s"], w["end_s"]))


def check_all_voices(lib, stream_ptr, src_rate, short_pcm, chunk_frames):
    outputs = {}
    for v in VOICES:
        res = run_stream_pass(lib, stream_ptr, v, src_rate, short_pcm, chunk_frames, pace=False, window_sec=10.0)
        if res["pcm"] == short_pcm:
            fail("%s output identical to source PCM" % v)
        outputs[v] = res
        print(
            "voice_check %s frames=%d sha=%s wall=%.3fs"
            % (v, res["total_out_frames"], res["sha256"], res["total_wall_s"])
        )
    for i in range(len(VOICES)):
        for j in range(i + 1, len(VOICES)):
            va, vb = VOICES[i], VOICES[j]
            if outputs[va]["pcm"] == outputs[vb]["pcm"]:
                fail("outputs for %s and %s are identical" % (va, vb))


def check_tiny_last_partial(lib, stream_ptr, src_rate, src_pcm, chunk_frames):
    base_pcm = repeat_pcm_to_seconds(src_pcm, src_rate, 1.0)
    partial_frames = 7
    tiny_pcm = base_pcm + src_pcm[: partial_frames * 2]
    total_frames = len(tiny_pcm) // 2
    arr = (ctypes.c_int16 * total_frames).from_buffer_copy(tiny_pcm)
    base_addr = ctypes.addressof(arr)
    collector = EmitCollector()

    rc = lib.begin(stream_ptr, b"voiceA", src_rate)
    if rc != 0:
        fail("tiny_partial begin failed: rc=%d" % rc)

    offset = 0
    while offset < total_frames:
        n = min(chunk_frames, total_frames - offset)
        if offset + chunk_frames >= total_frames and total_frames - offset > partial_frames:
            n = total_frames - offset - partial_frames
        ptr = ctypes.cast(base_addr + offset * 2, ctypes.POINTER(ctypes.c_int16))
        rc = lib.push(stream_ptr, ptr, n, collector.callback, None)
        if rc != 0:
            fail("tiny_partial push failed at %d (n=%d): rc=%d" % (offset, n, rc))
        offset += n

    rc = lib.finish(stream_ptr, collector.callback, None)
    if rc != 0:
        fail("tiny_partial finish failed: rc=%d" % rc)
    out_pcm = collector.pcm_bytes()
    if not out_pcm or not any(out_pcm):
        fail("tiny_partial produced empty or all-zero output")
    expected_out_frames = int(round(total_frames * float(OUT_RATE) / float(src_rate)))
    if abs(collector.total_frames - expected_out_frames) > 1:
        fail(
            "tiny_partial output length mismatch: got=%d expected=%d (+/-1)"
            % (collector.total_frames, expected_out_frames)
        )
    print("tiny_last_partial OK (tail=%d frames, out_frames=%d)" % (partial_frames, collector.total_frames))


def check_short_subwindow_utterance(lib, stream_ptr, src_rate, src_pcm, chunk_frames):
    short_pcm = repeat_pcm_to_seconds(src_pcm, src_rate, 0.12)
    res = run_stream_pass(lib, stream_ptr, "voiceA", src_rate, short_pcm, chunk_frames, pace=False, window_sec=5.0)
    if res["pre_finish_nonzero"]:
        fail("short_subwindow: unexpected nonzero audio before finish() (pre_frames=%d)" % res["pre_finish_frames"])
    print(
        "short_subwindow OK (in=%.2fs out_frames=%d finish=%.1fms)"
        % (res["input_sec"], res["total_out_frames"], res["finish_ms"])
    )


def check_silence_pause_recovery(lib, stream_ptr, src_rate, src_pcm, chunk_frames):
    speech_seg = repeat_pcm_to_seconds(src_pcm, src_rate, 1.0)
    silence_seg = b"\x00" * (src_rate * 2)
    collector = EmitCollector()

    rc = lib.begin(stream_ptr, b"voiceA", src_rate)
    if rc != 0:
        fail("silence_recovery begin failed: rc=%d" % rc)

    def push_segment(seg_bytes):
        nf = len(seg_bytes) // 2
        arr = (ctypes.c_int16 * nf).from_buffer_copy(seg_bytes)
        base = ctypes.addressof(arr)
        off = 0
        while off < nf:
            n = min(chunk_frames, nf - off)
            ptr = ctypes.cast(base + off * 2, ctypes.POINTER(ctypes.c_int16))
            r = lib.push(stream_ptr, ptr, n, collector.callback, None)
            if r != 0:
                fail("silence_recovery push failed: rc=%d" % r)
            off += n

    push_segment(speech_seg)
    push_segment(silence_seg)
    nz_before_resume = collector.nonzero_blocks
    push_segment(speech_seg)
    rc = lib.finish(stream_ptr, collector.callback, None)
    if rc != 0:
        fail("silence_recovery finish failed: rc=%d" % rc)

    if collector.nonzero_blocks <= nz_before_resume:
        fail("silence_recovery: no nonzero blocks emitted after silence pause")
    print(
        "silence_pause_recovery OK (nz_blocks before_resume=%d total=%d out_frames=%d)"
        % (nz_before_resume, collector.nonzero_blocks, collector.total_frames)
    )


def check_abort_then_reuse(lib, stream_ptr, src_rate, src_pcm, chunk_frames):
    seg = repeat_pcm_to_seconds(src_pcm, src_rate, 0.5)
    nf = len(seg) // 2
    arr = (ctypes.c_int16 * nf).from_buffer_copy(seg)
    collector_aborted = EmitCollector()

    rc = lib.begin(stream_ptr, b"voiceA", src_rate)
    if rc != 0:
        fail("abort_reuse initial begin failed: rc=%d" % rc)
    rc = lib.push(stream_ptr, ctypes.cast(ctypes.addressof(arr), ctypes.POINTER(ctypes.c_int16)), nf, collector_aborted.callback, None)
    if rc != 0:
        fail("abort_reuse initial push failed: rc=%d" % rc)
    lib.abort(stream_ptr)

    reuse_pcm = repeat_pcm_to_seconds(src_pcm, src_rate, 1.0)
    res = run_stream_pass(lib, stream_ptr, "voiceB", src_rate, reuse_pcm, chunk_frames, pace=False, window_sec=5.0)
    print("abort_then_reuse OK (reused out_frames=%d sha=%s)" % (res["total_out_frames"], res["sha256"]))


def check_missing_assets(lib):
    ptr = ctypes.c_void_p()
    rc = lib.create(b"/nonexistent/openvoice_missing_assets_dir", ctypes.byref(ptr))
    if ptr.value:
        lib.destroy(ptr)
        fail("missing_assets: create returned non-null stream")
    if rc == 0:
        fail("missing_assets: create unexpectedly succeeded")
    print("missing_assets OK (rc=%d)" % rc)


def parse_args():
    p = argparse.ArgumentParser(description="OpenVoice streaming C-ABI regression test and benchmark")
    p.add_argument("native_lib", help="Path to native OpenVoice shared library")
    p.add_argument("assets_dir", help="Path to OpenVoice assets directory")
    p.add_argument("speech_wav", help="Path to mono PCM16 speech WAV fixture")
    p.add_argument("--chunk-ms", type=int, default=100, help="Push chunk size in ms (default: 100)")
    p.add_argument("--pace", action="store_true", help="Pace pushes in real time")
    return p.parse_args()


def main():
    args = parse_args()
    for label, p in (("native-lib", args.native_lib), ("assets", args.assets_dir), ("speech-wav", args.speech_wav)):
        if not os.path.exists(p):
            fail("%s missing: %s" % (label, p))

    lib = StreamLib(args.native_lib)
    check_missing_assets(lib)

    src_rate, _, src_pcm = read_wav_mono16(args.speech_wav)
    chunk_frames = max(1, int(src_rate * args.chunk_ms / 1000))
    pcm_30s = repeat_pcm_to_seconds(src_pcm, src_rate, 30.0)
    pcm_short = repeat_pcm_to_seconds(src_pcm, src_rate, 2.0)

    with ManagedStream(lib, os.fsencode(args.assets_dir)) as stream:
        print("stream_create %.3fs" % stream.create_sec)
        cold = run_stream_pass(lib, stream.ptr, "voiceA", src_rate, pcm_30s, chunk_frames, pace=args.pace, window_sec=5.0)
        print_pass_report("cold_30s", cold)

        warm = run_stream_pass(lib, stream.ptr, "voiceA", src_rate, pcm_30s, chunk_frames, pace=args.pace, window_sec=5.0)
        print_pass_report("warm_30s", warm)

        if not args.pace:
            for label, res in (("cold_30s", cold), ("warm_30s", warm)):
                if res["peak_backlog_s"] >= 3.0:
                    fail("%s: peak modeled backlog %.3fs >= 3.0s" % (label, res["peak_backlog_s"]))

        check_all_voices(lib, stream.ptr, src_rate, pcm_short, chunk_frames)
        check_tiny_last_partial(lib, stream.ptr, src_rate, src_pcm, chunk_frames)
        check_short_subwindow_utterance(lib, stream.ptr, src_rate, src_pcm, chunk_frames)
        check_silence_pause_recovery(lib, stream.ptr, src_rate, src_pcm, chunk_frames)
        check_abort_then_reuse(lib, stream.ptr, src_rate, src_pcm, chunk_frames)

    print("OK")


if __name__ == "__main__":
    main()
