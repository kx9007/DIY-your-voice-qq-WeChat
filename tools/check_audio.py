#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
check_audio.py —— 发不出语音时，先搞清楚"这个文件到底是什么"。

模块 1.0.7 起在手机上就会做同样的判定，但如果你手上有一堆素材、
想先在电脑上挑一遍，用这个更快（不用装手机、不用看 logcat）。

用法（三选一）：

    python tools/check_audio.py 可疑文件.mp3
    python tools/check_audio.py 目录/            # 批量，只看有问题的
    python tools/check_audio.py *.mp3 *.wav      # 通配符由 shell 展开

判定逻辑与 app/src/main/java/com/kx/voicehook/audio/AudioDecoder.java#sniff 一致，
两边改动要同步。
"""

import os
import struct
import sys


def sniff_head(h: bytes) -> str:
    n = len(h)
    if n == 0:
        return "空文件"
    if h.startswith(b"#!SILK") or (n > 10 and h[0] == 0x02 and h[1:].startswith(b"#!SILK")):
        return "SILK 语音（微信/QQ 专用格式）"
    if n >= 12 and h[0:4] == b"RIFF" and h[8:12] == b"WAVE":
        return "WAV"
    if h[0:4] == b"fLaC":
        return "FLAC"
    if h[0:4] == b"OggS":
        return "OGG / Opus"
    if n >= 8 and h[4:8] == b"ftyp":
        brand = h[8:12].decode("ascii", "replace").strip() if n >= 12 else ""
        return "M4A / MP4" + (" [%s]" % brand if brand else "")
    if h.startswith(b"#!AMR"):
        return "AMR"
    if h.startswith(b"ID3"):
        return "MP3"
    if n >= 2 and h[0] == 0xFF and (h[1] & 0xE0) == 0xE0:
        return "AAC（ADTS 裸流）" if (h[1] & 0x06) == 0 else "MP3"
    if h[0:4] == b"MAC ":
        return "APE"
    if n >= 4 and h[0:4] == bytes([0x30, 0x26, 0xB2, 0x75]):
        return "WMA / ASF"
    if n >= 4 and h[0] == 0x89 and h[1:4] == b"PNG":
        return "PNG 图片"
    if n >= 3 and h[0:3] == b"\xff\xd8\xff":
        return "JPEG 图片"
    if h[0:4] == b"GIF8":
        return "GIF 图片"
    if h[0:2] == b"PK":
        return "ZIP / APK 压缩包"
    text = h[:16].decode("ascii", "replace").strip().lower()
    if text.startswith(("<!doctype", "<html", "<?xml")):
        return "网页 HTML（多半是下载失败，拿到的是错误页）"
    if text.startswith(("{", "[")):
        return "JSON 文本（接口返回的错误信息，不是音频）"
    return "未知格式"


def wav_detail(path: str):
    """对 WAV 再往前一步：位深/声道/采样率，以及模块能不能自己解"""
    try:
        with open(path, "rb") as f:
            data = f.read(4096)
        if len(data) < 12 or data[0:4] != b"RIFF" or data[8:12] != b"WAVE":
            return None
        p = 12
        fmt = ch = rate = bits = None
        while p + 8 <= len(data):
            cid = data[p:p + 4]
            size = struct.unpack("<I", data[p + 4:p + 8])[0]
            body = data[p + 8:p + 8 + size]
            if cid == b"fmt " and len(body) >= 16:
                fmt, ch, rate = struct.unpack("<HHI", body[0:8])
                bits = struct.unpack("<H", body[14:16])[0]
                if fmt == 0xFFFE and len(body) >= 40:
                    fmt = struct.unpack("<H", body[24:26])[0]
            if cid == b"data":
                break
            p += 8 + size + (size & 1)
        name = {1: "PCM", 3: "IEEE float", 0xFFFE: "EXTENSIBLE", 6: "A-law", 7: "µ-law"}.get(fmt, str(fmt))
        ok = (fmt in (1, 3) and bits in (8, 16, 24, 32) and not (fmt == 3 and bits != 32))
        return "%s %dbit %dch %dHz%s" % (name, bits or 0, ch or 0, rate or 0,
                                        "  ← 模块自己解" if ok else "  ← 交给系统解码器")
    except Exception:
        return None


VERDICT = {
    "WAV": ("✅", "能发。1.0.7 起自己解析，改名成 .mp3 也认"),
    "MP3": ("✅", "能发（系统解码器）"),
    "M4A / MP4": ("✅", "能发（系统解码器），只要里面有音频轨"),
    "AAC（ADTS 裸流）": ("✅", "一般能发"),
    "FLAC": ("⚠️", "多数机型能发，个别 ROM 裁掉了 flac 解码器"),
    "OGG / Opus": ("⚠️", "多数机型能发，个别 ROM 裁掉了 opus 解码器"),
    "AMR": ("✅", "能发 —— 但如果提示 extractor 失败，说明这其实不是 AMR，看文件头"),
    "SILK 语音（微信/QQ 专用格式）": ("❌", "系统解码器永远不认。先转成 wav/mp3（或模块带 libsilk_codec.so 时可自动转）"),
    "PNG 图片": ("❌", "这是图片，走发图通道"),
    "JPEG 图片": ("❌", "这是图片，走发图通道"),
    "GIF 图片": ("❌", "这是图片，走发图通道"),
    "网页 HTML（多半是下载失败，拿到的是错误页）": ("❌", "下载链接返回了网页 —— 检查 URL / Referer / UA / 是否需要登录"),
    "JSON 文本（接口返回的错误信息，不是音频）": ("❌", "接口返回的是 JSON 错误，不是音频字节"),
    "ZIP / APK 压缩包": ("❌", "这是个压缩包，先解压"),
    "空文件": ("❌", "0 字节，下载或导出没成功"),
    "未知格式": ("❌", "不认识 —— 大概率不是音频，或者文件被截断"),
}


def check(path: str) -> bool:
    """返回 True 表示看起来能发"""
    size = os.path.getsize(path)
    try:
        with open(path, "rb") as f:
            head = f.read(32)
    except Exception as e:
        print("%-42s 读取失败: %s" % (os.path.basename(path), e))
        return False

    kind = sniff_head(head)
    key = kind.split(" [")[0]
    mark, advice = VERDICT.get(key, VERDICT["未知格式"])
    extra = wav_detail(path) if key == "WAV" else None

    print("%s %-42s %8d B  %s" % (mark, os.path.basename(path), size, kind))
    if extra:
        print("   └ %s" % extra)
    print("   └ %s" % advice)
    if key == "未知格式" and size:
        print("   └ 头 16 字节: %s" % head[:16].hex(" "))
    return mark == "✅"


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 1
    targets = []
    for arg in argv[1:]:
        if os.path.isdir(arg):
            for root, _, files in os.walk(arg):
                for fn in files:
                    if fn.lower().endswith((".mp3", ".wav", ".m4a", ".aac", ".amr", ".flac",
                                            ".ogg", ".opus", ".silk", ".slk", ".wma", ".ape",
                                            ".bin", ".dat", ".html", ".json")):
                        targets.append(os.path.join(root, fn))
        elif os.path.isfile(arg):
            targets.append(arg)
        else:
            print("跳过（不存在）:", arg)

    if not targets:
        print("没有可检查的文件")
        return 1

    bad = 0
    for t in targets:
        if not check(t):
            bad += 1
        print()

    print("------")
    print("共 %d 个文件，%d 个有问题" % (len(targets), bad))
    if bad:
        print("有问题的文件：模块会在状态栏写明判定结果；能转的就转成 wav（16bit PCM）最稳。")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
