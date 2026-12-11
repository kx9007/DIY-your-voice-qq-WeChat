#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
SILK v3 容器检查工具。

用途：拿到任何 .silk（自己的编码产物 / 别人的语音包 / 远端转码服务返回的数据）
先跑一遍，确认微信、QQ 能不能吃。不需要解码，只看容器与分帧。

    python tools/silk-info.py samples/funbox-voice.silk
    python tools/silk-info.py out1.silk out2.silk

检查项：
  1. 头部：可选 0x02 前缀 + "#!SILK_V3"
  2. 分帧：每帧 2 字节小端长度 + 负载（长度不含这 2 字节）
  3. 时长：帧数 × 20ms
  4. 尾部：是否有多余字节 / 末帧长度越界（这俩是"能发但对方听不到"的典型原因）
  5. 码率：与 24kHz 单声道 SILK 的常见区间（约 20~30kbps）比对
"""

import os
import struct
import sys

HEADER = b"#!SILK_V3"
FRAME_MS = 20


def analyse(path):
    with open(path, "rb") as f:
        data = f.read()

    print("=" * 62)
    print(f"文件: {path}  ({len(data)} 字节)")

    pos = 0
    prefix = ""
    if data[:1] == b"\x02":
        prefix = "0x02 "
        pos = 1
    if data[pos:pos + len(HEADER)] != HEADER:
        head = data[:16].hex(" ")
        print(f"  ✗ 不是 SILK 容器：头部为 {head}")
        print("     期望  '#!SILK_V3'  或  02 '#!SILK_V3'")
        return False
    pos += len(HEADER)
    print(f"  ✓ 头部: {prefix}{HEADER.decode()}  (偏移 {pos})")

    frames = []
    truncated = False
    while pos + 2 <= len(data):
        (n,) = struct.unpack_from("<h", data, pos)
        pos += 2
        if n < 0:
            print(f"  ! 第 {len(frames) + 1} 帧长度为 {n}（非法），按结束处理")
            break
        if n == 0:
            # DTX 静音帧：合法，占 20ms 时长、0 字节负载（FunBox 对比实证我们样本
            # 含 588 个，旧逻辑把它当结束导致「末尾剩余/数据异常」误报）
            frames.append(0)
            continue
        if pos + n > len(data):
            print(f"  ✗ 第 {len(frames) + 1} 帧声明 {n} 字节，但只剩 {len(data) - pos}")
            truncated = True
            break
        frames.append(n)
        pos += n

    if not frames:
        print("  ✗ 没有任何有效帧")
        return False

    dtx = sum(1 for n in frames if n == 0)
    voiced = [n for n in frames if n > 0]
    total = sum(frames)
    dur = len(frames) * FRAME_MS
    kbps = total * 8 / (dur / 1000) / 1000
    print(f"  ✓ 帧数: {len(frames)} (其中 DTX 静音帧 {dtx})"
          f"   时长: {dur / 1000:.2f}s   负载: {total} 字节")
    if voiced:
        print(f"     有声帧 min/avg/max: {min(voiced)} / {sum(voiced) / len(voiced):.1f}"
              f" / {max(voiced)} 字节")
    print(f"     平均码率: {kbps:.1f} kbps（含 DTX 静音帧摊薄）", end="")

    if 15 <= kbps <= 35:
        print("  (24kHz 单声道 SILK 的正常区间)")
    else:
        print("  ← 不在常见区间（编码码率偏低、DTX 帧多、或采样率不是 24k）")

    tail = len(data) - pos
    ok = True
    if truncated:
        ok = False
    elif tail > 0:
        print(f"  ! 末尾剩余 {tail} 字节未消费（可能被截断或带附加数据）")
        print(f"     尾部: {data[pos:pos + min(tail, 12)].hex(' ')}")

    if dur > 60000:
        print("  ! 超过 60 秒，微信/QQ 语音上限是 60s，需要用 SilkUtil.trim 裁剪")

    print("  结论:", "容器合格，宿主可直接接收" if ok and not truncated else "有问题，见上面 ✗/!")
    return ok


def main(argv):
    targets = argv[1:] or ["samples/funbox-voice.silk"]
    results = [analyse(t) for t in targets if os.path.isfile(t)]
    if len(results) != len(targets):
        print("有文件不存在，已跳过")
    return 0 if all(results) else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
