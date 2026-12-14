#!/usr/bin/env python3
"""Convert a PyTorch SRVGGNetCompact 2x .safetensors model into d3_sr2x.bin (packed FP16)."""
import argparse
import json
import struct
import sys
from pathlib import Path
import numpy as np


def load_safetensors(path: Path) -> dict[str, np.ndarray]:
    with path.open('rb') as f:
        hlen = struct.unpack('<Q', f.read(8))[0]
        hdr = json.loads(f.read(hlen))
        base = 8 + hlen
        out = {}
        for k, meta in hdr.items():
            if k == '__metadata__':
                continue
            dt = meta['dtype']
            shape = meta['shape']
            off0, off1 = meta['data_offsets']
            f.seek(base + off0)
            raw = f.read(off1 - off0)
            np_dt = {'F16': np.float16, 'F32': np.float32}[dt]
            arr = np.frombuffer(raw, dtype=np_dt).reshape(shape).astype(np.float16)
            out[k] = arr
        return out


def export_sr2x(src: Path, dst: Path) -> None:
    t = load_safetensors(src)
    w0 = t['body.0.weight']  # [num_feat, 3, 3, 3]
    num_feat = int(w0.shape[0])
    # Count mid blocks (conv + prelu pairs until last conv.bias of len 12)
    num_conv = 0
    while f'body.{2 + 2 * num_conv + 1}.weight' in t:
        num_conv += 1
    last_idx = 2 + 2 * num_conv
    w_last = t[f'body.{last_idx}.weight']
    b_last = t[f'body.{last_idx}.bias']
    assert w_last.shape == (12, num_feat, 3, 3), f'Unexpected last weight shape {w_last.shape}'
    assert b_last.shape == (12,), f'Unexpected last bias shape {b_last.shape}'

    buf = bytearray()
    # Header: 8 x uint32 (32 bytes): magic 'SR2X', version=1, num_feat, num_conv, upscale=2, 3x reserved
    buf += struct.pack('<8I', 0x58325253, 1, num_feat, num_conv, 2, 0, 0, 0)

    def append_f16(arr: np.ndarray):
        a = np.ascontiguousarray(arr, dtype=np.float16)
        assert np.all(np.isfinite(a.astype(np.float32))), 'Non-finite weight!'
        buf.extend(a.tobytes())

    # First conv: pad in_c 3 -> 4, layout [out_c, ky, kx, in_c]
    w0_pad = np.zeros((num_feat, 4, 3, 3), dtype=np.float16)
    w0_pad[:, :3, :, :] = w0
    append_f16(np.transpose(w0_pad, (0, 2, 3, 1)))  # [out_c, 3, 3, 4]
    append_f16(t['body.0.bias'])
    append_f16(t['body.1.weight'])

    # Mid convs: [out_c, ky, kx, in_c]
    for i in range(num_conv):
        ci = 2 + 2 * i
        w = t[f'body.{ci}.weight']  # [num_feat, num_feat, 3, 3]
        assert w.shape == (num_feat, num_feat, 3, 3)
        append_f16(np.transpose(w, (0, 2, 3, 1)))
        append_f16(t[f'body.{ci}.bias'])
        append_f16(t[f'body.{ci + 1}.weight'])

    # Last conv: [12, 3, 3, num_feat] + bias padded to 16 halfs for 32-bit word alignment
    append_f16(np.transpose(w_last, (0, 2, 3, 1)))
    b_last_pad = np.zeros((16,), dtype=np.float16)
    b_last_pad[:12] = b_last
    append_f16(b_last_pad)

    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(bytes(buf))
    print(f'Exported {dst} ({len(buf)} bytes): num_feat={num_feat}, num_conv={num_conv}, upscale=2')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('src', type=Path)
    ap.add_argument('dst', type=Path)
    args = ap.parse_args()
    export_sr2x(args.src, args.dst)


if __name__ == '__main__':
    main()
