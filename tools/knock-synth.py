#!/usr/bin/env python3
"""Synthesise the app's tier 1 reminder sound, app/src/main/res/raw/knock.wav.

Why this file exists
--------------------
Two knock sounds have already failed on a real phone, in two different ways, and both failures
were invisible in the code.

Version 1 was a ~120 Hz body with a fast decay. Measured afterwards, every joule of its energy sat
at 120-200 Hz and there was nothing above 1 kHz. A phone loudspeaker rolls off below roughly 400 Hz
and spends that energy on cone movement instead of sound, and the 1-5 kHz region - where human
hearing is most sensitive and where a phone driver has any gain at all - was empty. Its owner felt
the vibration and heard nothing at a normal alarm volume, and only heard it at maximum.

Version 2 tried to add a 2.9 kHz component with a two-pole resonator. At 44.1 kHz sample rate, 2.9 kHz
is eight half-cycles per sample, the filter's poles sit nearly on top of its own zeros and cancel,
and the band quietly failed to build at all. The output looked correct and measured as low-frequency
noise again.

So the rules, all of them measured rather than assumed:

  * Each hit is built as an explicit decaying burst at a stated frequency, not through a filter whose
    behaviour at high frequencies has to be trusted. The main partial sits at 2.6 kHz with a wooden
    secondary at 1.7 kHz; a quiet 150 Hz thud stays purely so the sound is still a knock rather than
    a beep, on equipment that can play it.
  * Loudness is measured **inside the hits**, in short windows, and separately from the whole file.
    Peak-normalising a transient leaves whole-file RMS near -21 dBFS because most of the file is
    silence between hits, which is how a file can measure "loud" on its loudest sample and play
    quietly. The number that decides whether a person hears it is the burst loudness.
  * Long enough to read as a deliberate knock rather than a tick, and uneven: raps, a small gap,
    then a heavier one. It stays nothing like the alarm tone on the higher rungs, which is the sound
    that wakes a person out of sleep and remains deliberately off this channel.

The script refuses to leave a file in place that fails its own measurements, so it cannot silently
regress back into something nobody can hear:

    python3 tools/knock-synth.py                  # firm - the shipped tier 1 default
    python3 tools/knock-synth.py --level soft
    python3 tools/knock-synth.py --level insistent

Keep the output in sync with build.gradle's noCompress ("wav"), or the file gets deflated in the APK
and cannot be streamed as a notification sound.
"""

import argparse
import math
import os
import random
import struct
import wave

RATE = 44100
OUT_DIR = os.path.normpath(os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res", "raw"))

# Partials per hit: (Hz, amplitude, decay seconds to -60 dB, noise amount). The top two are the
# reminder - they live where a phone speaker has gain and where the ear is most sensitive. The
# bottom one is identity, deliberately 8x quieter than the loud partial.
PARTIALS = (
    (2600.0, 1.00, 0.070, 0.55),
    (1700.0, 0.42, 0.085, 0.65),
    (150.0, 0.12, 0.110, 0.05),
)

# Uneven on purpose: two quick raps, a third, a small gap, then the heavier one. That is what a
# person does at a door when nobody answers. A metronome reads as a machine and gets ignored the
# way a machine gets ignored.
PATTERN = {
    "soft": dict(hits=[(0.00, 1.00), (0.26, 0.92)], length=0.66, peak_db=-3.0, drive=1.0, expo=1.0,
                 burst_loud_db=-20.0),
    "firm": dict(hits=[(0.00, 1.00), (0.155, 0.90), (0.31, 0.80), (0.62, 1.18)], length=0.92,
                 peak_db=-1.5, drive=1.6, expo=0.85, burst_loud_db=-16.5),
    "insistent": dict(hits=[(0.00, 1.00), (0.135, 0.95), (0.27, 0.92), (0.405, 0.88), (0.68, 1.22),
                            (0.815, 1.08)], length=1.24, peak_db=-0.8, drive=2.2, expo=0.75,
                      burst_loud_db=-14.5),
}

ATTACK = 0.0006  # seconds; a knock is an attack, and a soft attack reads as a tap instead of a rap


def render(cfg, rng):
    n = int(RATE * cfg["length"])
    buf = [0.0] * n
    for hit_t, hit_gain in cfg["hits"]:
        start = int(hit_t * RATE)
        # White noise, shared by the partials of this hit so the burst is one impact, not three hiss
        noises = {int(f): [rng.uniform(-1.0, 1.0) for _ in range(n - start if start < n else 0)]
                  for f, _, _, _ in PARTIALS}
        for freq, amp, decay, noise_amount in PARTIALS:
            span = min(n - start, int(6.9 * decay * RATE) + 8)
            phase = rng.uniform(0.0, 2 * math.pi)
            noise = noises[int(freq)]
            lp = 0.0  # one-pole low-pass on the noise: a wooden knock is not a cymbal
            for i in range(span):
                t = i / RATE
                env = (1.0 - math.exp(-t / ATTACK)) * math.exp(-3.45 * t / decay)
                lp += 0.35 * ((noise[i] if i < len(noise) else 0.0) - lp)
                tone = math.sin(2 * math.pi * freq * t + phase)
                burst = lp * (0.6 + 0.4 * tone)
                j = start + i
                if 0 <= j < n:
                    buf[j] += amp * env * ((1.0 - noise_amount) * tone + noise_amount * burst) * hit_gain
    return buf


def shape(buf, cfg):
    """Gentle limiting, then set the peak. Soft by design: this is a knock, not a brick wall.

    The lift (`expo` below 1) raises the tails of the bursts so the sound keeps body while it dies
    away, which is what makes it register a moment later rather than as a single tick.
    """
    peak = max(abs(v) for v in buf) or 1.0
    d = cfg["drive"]
    buf = [math.tanh(d * v / peak) for v in buf]
    peak = max(abs(v) for v in buf) or 1.0
    buf = [math.copysign(abs(v / peak) ** cfg["expo"], v) for v in buf]
    want = 10 ** (cfg["peak_db"] / 20.0)
    peak = max(abs(v) for v in buf) or 1.0
    buf = [v * want / peak for v in buf]
    fade = int(0.015 * RATE)
    for i in range(fade):
        k = len(buf) - fade + i
        if 0 <= k < len(buf):
            buf[k] *= 1.0 - i / fade
    return buf


def write(buf, name):
    frames = [max(-32768, min(32767, int(round(v * 32767)))) for v in buf]
    path = os.path.join(OUT_DIR, name)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(struct.pack("<%dh" % len(frames), *frames))
    return path, frames


def burst_loudness(x, window_s=0.05):
    """Short-term RMS in dBFS, at the 95th percentile - the level of the hits themselves.

    Whole-file RMS is a fine number for a sustained sound and a misleading one for a transient,
    because the gaps between hits count as silence. This is the number that predicts whether a
    person notices it.
    """
    win = max(1, int(window_s * RATE))
    acc = 0.0
    out = []
    for i in range(0, len(x) - win, win // 2):
        chunk = x[i:i + win]
        out.append(math.sqrt(sum(v * v for v in chunk) / len(chunk)))
    out.sort()
    return 20 * math.log10(max(out[int(0.95 * (len(out) - 1))], 1e-9)) if out else -180.0


def report(path, frames, cfg):
    x = [v / 32767 for v in frames]
    peak = max(abs(v) for v in x)
    rms = math.sqrt(sum(v * v for v in x) / len(x))
    db = lambda v: 20 * math.log10(max(v, 1e-9))
    loud = burst_loudness(x)
    print(f"{os.path.basename(path)}  {len(x) / RATE:.3f}s @ {RATE} Hz mono")
    print(f"peak {db(peak):+.1f} dBFS   whole-file rms {db(rms):+.1f} dBFS   "
          f"loudness inside the hits {loud:+.1f} dBFS")

    def band(f0, bw=400):
        lo = max(1, int((f0 - bw / 2) * len(x) / RATE))
        hi = int((f0 + bw / 2) * len(x) / RATE)
        bins = list(range(lo, max(lo + 1, hi), max(1, (hi - lo) // 24)))
        N, tot = len(x), 0.0
        for k in bins:
            ww = 2 * math.cos(2 * math.pi * k / N)
            s1 = s2 = 0.0
            for v in x:
                s0 = v + ww * s1 - s2
                s2, s1 = s1, s0
            tot += max(0.0, s1 * s1 + s2 * s2 - ww * s1 * s2)
        return tot / len(bins) / N / N

    bands = [120, 250, 600, 1000, 1800, 2600, 3500, 5000]
    pw = {f: band(f) for f in bands}
    mx = max(pw.values())
    print("relative spectrum (a phone speaker rolls off below ~400 Hz):")
    for f in bands:
        d = 10 * math.log10(pw[f] / mx) if pw[f] else -120
        print(f"  {f:5d} Hz {d:7.1f} dB " + "#" * max(0, int((d + 60) / 1.6)))
    audible = sum(pw[f] for f in (1800, 2600, 3500, 5000))
    sub = sum(pw[f] for f in (120, 250, 600))
    share = 100 * audible / (audible + sub)
    print(f"share of energy where a phone can play it and an ear hears it (1.8-5 kHz): {share:.0f}%")

    problems = []
    if loud < cfg["burst_loud_db"]:
        problems.append(f"hits measure {loud:+.1f} dBFS, below the {cfg['burst_loud_db']:+.1f} dBFS "
                        "this level promises")
    if peak > 0.995:
        problems.append("peak at full scale, will clip in the decoder")
    if share < 45:
        problems.append("too little energy above 1.8 kHz - a phone speaker will not reproduce it")
    if problems:
        os.remove(path)
        raise SystemExit("REJECTED (nothing left in place): " + "; ".join(problems))
    print("OK: inside the envelope a phone speaker can actually play.")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--level", choices=sorted(PATTERN), default="firm")
    args = ap.parse_args()
    cfg = PATTERN[args.level]
    rng = random.Random(7)  # deterministic: rebuilding must produce the identical file
    name = "knock.wav" if args.level == "firm" else f"knock_{args.level}.wav"
    report(*write(shape(render(cfg, rng), cfg), name), cfg=cfg)
