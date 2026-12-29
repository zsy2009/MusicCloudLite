"""生成 MusicCloudLite 联调用的短音频与封面（仅测试用途，不随 APK 打包）。

用法：
    python tools/make_mock_assets.py --ffmpeg "C:\\path\\to\\ffmpeg.exe"

输出到 tools/mock_assets/：original.wav、hi.flac（96kHz/24bit）、lossless.flac（44.1kHz/16bit）、
mp3_320.mp3、aac_120.m4a 与 cover_101..108.png。
"""
from __future__ import annotations

import argparse
import colorsys
import shutil
import subprocess
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT / "mock_assets"
DURATION = 8
COVER_COUNT = 8


def run(cmd: list[str]) -> None:
    result = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if result.returncode != 0:
        sys.stderr.write(result.stderr[-3000:])
        raise SystemExit(f"ffmpeg failed: {' '.join(cmd)}")


def make_audio(ffmpeg: str) -> None:
    ASSETS.mkdir(parents=True, exist_ok=True)
    common = ["-hide_banner", "-loglevel", "error", "-y"]
    tone = ["-f", "lavfi", "-i", f"sine=frequency=440:duration={DURATION}:sample_rate=96000"]
    # 两个正弦波混合成双声道，避免单声道文件掩盖声道问题。
    stereo = ["-filter_complex", "[0:a]asplit=2[a0][a1];[a1]volume=0.55[a2];[a0][a2]amerge=inputs=2[a]", "-map", "[a]"]
    targets = [
        ("original.wav", ["-c:a", "pcm_s16le", "-ar", "44100", "-ac", "2"]),
        ("hi.flac", ["-c:a", "flac", "-ar", "96000", "-sample_fmt", "s32", "-bits_per_raw_sample", "24", "-ac", "2"]),
        ("lossless.flac", ["-c:a", "flac", "-ar", "44100", "-sample_fmt", "s16", "-ac", "2"]),
        ("mp3_320.mp3", ["-c:a", "libmp3lame", "-b:a", "320k", "-ar", "44100", "-ac", "2"]),
        ("aac_120.m4a", ["-c:a", "aac", "-b:a", "120k", "-ar", "44100", "-ac", "2", "-movflags", "+faststart"]),
    ]
    for name, options in targets:
        run([ffmpeg, *common, *tone, *stereo, *options, str(ASSETS / name)])


def make_covers() -> None:
    ASSETS.mkdir(parents=True, exist_ok=True)
    size = 360
    for index in range(1, COVER_COUNT + 1):
        hue = (0.10 + index * 0.097) % 1.0
        image = Image.new("RGB", (size, size))
        pixels = image.load()
        for y in range(size):
            for x in range(size):
                t = (x / size * 0.55 + y / size * 0.45)
                r, g, b = colorsys.hsv_to_rgb(hue, 0.32 + 0.25 * t, 0.94 - 0.30 * t)
                pixels[x, y] = (int(r * 255), int(g * 255), int(b * 255))
        draw = ImageDraw.Draw(image, "RGBA")
        # 叠几层半透明圆与斜带，让不同封面在缩略图里也能区分。
        for i in range(3):
            offset = 45 + i * 62
            draw.ellipse((offset, offset, offset + 190 - i * 18, offset + 190 - i * 18),
                         outline=(255, 255, 255, 80), width=10)
        draw.polygon([(0, 290), (360, 150), (360, 230), (0, 360)], fill=(255, 255, 255, 48))
        try:
            font = ImageFont.truetype("arialbd.ttf", 112)
        except OSError:
            font = ImageFont.load_default()
        draw.text((34, 26), chr(ord("A") + index - 1), font=font, fill=(255, 255, 255, 225))
        image.save(ASSETS / f"cover_10{index}.png", "PNG", optimize=True)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--ffmpeg", default=shutil.which("ffmpeg") or "ffmpeg")
    args = parser.parse_args()
    make_audio(args.ffmpeg)
    make_covers()
    total = sum(p.stat().st_size for p in ASSETS.iterdir() if p.is_file())
    print(f"mock assets ready: {ASSETS} ({total / 1024:.0f} KiB)")
    for file in sorted(ASSETS.iterdir()):
        if file.is_file():
            print(f"  {file.name:18s} {file.stat().st_size:>9,d} B")


if __name__ == "__main__":
    main()
