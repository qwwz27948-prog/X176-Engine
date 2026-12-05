# -*- coding: utf-8 -*-
"""M1 基准信号定义与产物写出。

信号一旦定稿就冻结：C++ 宿主必须对同一份 npz 的 inL/inR 产出同样的 outL/outR。
新增信号只能追加，不能修改已有定义（否则历史基准失效）。
"""
from __future__ import annotations

import hashlib
import os
import struct

import numpy as np

SR = 48000
SEED = 176          # 固定种子：任何随机成分都必须可复现

# name -> (默认样本数, 说明)
SIGNALS = {
    'silence': (8192,  '全零：检查自激 / 直流偏置 / 爆音'),
    'impulse': (16384, '单样本冲激 1e-3：线性冲激响应，看延时与尾巴'),
    'sine1k':  (16384, '1 kHz -6 dBFS 正弦：稳态失真与电平'),
    'sweep':   (32768, '20 Hz→20 kHz 对数扫频：全频段响应'),
    'noise':   (16384, '白噪声 sigma=0.1：宽带压力测试'),
    'stereo':  (16384, 'L=440Hz 正弦 / R=独立噪声：声道串扰检查'),
}


def build(name: str, n: int | None = None):
    """生成一对输入信号，返回 (L, R)，均为 float64。"""
    if name not in SIGNALS:
        raise KeyError('未知信号 %r，可选：%s' % (name, ', '.join(SIGNALS)))
    if n is None:
        n = SIGNALS[name][0]
    t = np.arange(n, dtype=np.float64) / float(SR)
    rng = np.random.default_rng(SEED)

    if name == 'silence':
        L = np.zeros(n)
        R = np.zeros(n)
    elif name == 'impulse':
        L = np.zeros(n)
        R = np.zeros(n)
        L[0] = 1e-3
        R[0] = 1e-3
    elif name == 'sine1k':
        L = 0.5 * np.sin(2.0 * np.pi * 1000.0 * t)
        R = L.copy()
    elif name == 'sweep':
        # 对数扫频：f(t) = f0 * (f1/f0)^(t/T)，相位为其积分
        f0, f1 = 20.0, 20000.0
        T = n / float(SR)
        k = np.log(f1 / f0) / T
        phase = 2.0 * np.pi * f0 * (np.exp(k * t) - 1.0) / k
        L = 0.3 * np.sin(phase)
        R = L.copy()
    elif name == 'noise':
        L = 0.1 * rng.standard_normal(n)
        R = 0.1 * rng.standard_normal(n)
    elif name == 'stereo':
        L = 0.5 * np.sin(2.0 * np.pi * 440.0 * t)
        R = 0.2 * rng.standard_normal(n)
    else:                                     # pragma: no cover
        raise AssertionError(name)

    return np.asarray(L, dtype=np.float64), np.asarray(R, dtype=np.float64)


def write_wav_f32(path: str, left, right, srate: int = SR):
    """写 32-bit float WAV（格式码 3），可直接用播放器听。"""
    L = np.asarray(left, dtype=np.float32)
    R = np.asarray(right, dtype=np.float32)
    if L.size != R.size:
        raise ValueError('L/R 长度不一致')
    n = L.size
    data = np.empty(n * 2, dtype=np.float32)
    data[0::2] = L
    data[1::2] = R
    payload = data.tobytes()
    hdr = b'RIFF' + struct.pack('<I', 36 + len(payload)) + b'WAVE'
    hdr += b'fmt ' + struct.pack('<IHHIIHH', 16, 3, 2, srate, srate * 8, 8, 32)
    hdr += b'data' + struct.pack('<I', len(payload))
    with open(path, 'wb') as f:
        f.write(hdr)
        f.write(payload)


def save_vector(out_dir: str, name: str, inL, inR, outL, outR, meta: dict):
    """落盘一组基准：npz（数值权威）+ wav（试听）。返回 npz 路径。"""
    os.makedirs(out_dir, exist_ok=True)
    npz_path = os.path.join(out_dir, name + '.npz')
    np.savez_compressed(
        npz_path,
        inL=inL, inR=inR, outL=outL, outR=outR,
        srate=np.int64(meta['srate']),
        n=np.int64(len(inL)),
        src_sha256=np.array(meta['src_sha256']),
        host_version=np.array(meta['host_version']),
        signal=np.array(name),
    )
    write_wav_f32(os.path.join(out_dir, name + '.wav'), outL, outR, meta['srate'])
    return npz_path


def fingerprint(*arrays) -> str:
    h = hashlib.sha256()
    for a in arrays:
        h.update(np.asarray(a, dtype=np.float64).tobytes())
    return h.hexdigest()[:16]
