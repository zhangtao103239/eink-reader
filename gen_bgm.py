# -*- coding: utf-8 -*-
"""生成内置背景音乐（纯音乐氛围垫乐）app/src/main/res/raw/bgm_loop.wav
可自由替换为任意 mp3/wav（保持文件名 bgm_loop.* 即可，同时改代码里的 R.raw.bgm_loop 引用）。
生成：22.05kHz / 单声道 / 16bit / 32 秒可循环的柔和铺底音乐。
"""
import math, struct, wave, os

SR = 22050
DUR = 32.0
N = int(SR * DUR)

def note_hz(name):
    # 简化：给定频率
    return name

# 和弦进行（每 8 秒一个，氛围垫乐）: Dmaj9 -> Bm7 -> Gmaj7 -> A6
chords = [
    [(73.42, 1.0), (110.0, .8), (185.00, .6), (220.0, .5), (369.99, .35), (440.0, .25)],   # D A F# A ...
    [(123.47, .8), (185.00, .6), (246.94, .55), (293.66, .45), (440.0, .2)],               # B F# B D A
    [(98.0, .9), (146.83, .7), (246.94, .5), (369.99, .4), (493.88, .2)],                  # G D B F#
    [(110.0, .9), (164.81, .7), (246.94, .5), (277.18, .45), (329.63, .35)],               # A E B C# E
]

samples = [0.0] * N
seg = int(DUR / len(chords) * SR)
for ci, chord in enumerate(chords):
    start = ci * seg
    end = min(N, start + seg + int(1.2 * SR))  # 让尾音轻微交叠
    for fi, (f, amp) in enumerate(chord):
        # 每音轻微 detune 产生暖度 + 慢呼吸调制
        for det, w in ((1.0, 1.0), (1.0015, 0.6), (0.9985, 0.6)):
            fr = f * det
            ph0 = 2 * math.pi * (ci * 0.37 + fi * 0.11)
            for n in range(start, end):
                t = (n - start) / SR
                total = seg / SR
                # 慢起音 / 慢释放
                env = min(1.0, t / 1.8) * min(1.0, max(0.0, (total + 1.2 - t) / 2.0))
                breath = 0.85 + 0.15 * math.sin(2 * math.pi * t / 7.0 + fi)
                v = math.sin(2 * math.pi * fr * (n - start) / SR + ph0) * amp * env * breath * w
                v += 0.22 * math.sin(4 * math.pi * fr * (n - start) / SR + ph0) * amp * env * w  # 二次谐波
                samples[n] += v

peak = max(max(samples), -min(samples)) or 1.0
scale = 0.42 / peak * 32767.0
# 首尾各 1s 淡入淡出，避免循环接缝爆音
fade = int(SR * 1.0)
out = bytearray()
for i, v in enumerate(samples):
    g = 1.0
    if i < fade:
        g = i / fade
    elif i > N - fade:
        g = (N - i) / fade
    s = int(max(-32767, min(32767, v * scale * g)))
    out += struct.pack('<h', s)

dst = os.path.join('app', 'src', 'main', 'res', 'raw', 'bgm_loop.wav')
os.makedirs(os.path.dirname(dst), exist_ok=True)
with wave.open(dst, 'wb') as w:
    w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
    w.writeframes(bytes(out))
print('written', dst, os.path.getsize(dst), 'bytes')
