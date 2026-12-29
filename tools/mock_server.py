"""MusicCloudLite 本地联调服务：复刻只读分析得到的 MusicCloud API 子集。

仅用于本地/模拟器验收，不连接真实数据库，也不包含任何生产凭据。
用法：
    python tools/mock_server.py --port 18080
账号：lite / test1234

测试用接口（不属于 MusicCloud 正式协议）：
    GET  /mock/state          查看令牌与请求计数
    POST /mock/expire-access  让当前 access token 立即失效（验证自动 refresh）
    POST /mock/expire-all     让 access 与 refresh 都失效（验证回登录页）
"""
from __future__ import annotations

import argparse
import json
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT / "mock_assets"
RANGE_CHUNK = 2 * 1024 * 1024
QUALITY_KEYS = ["original", "hires", "lossless", "high", "standard"]
QUALITY_MIME = {
    "original": None,
    "hires": "audio/flac",
    "lossless": "audio/flac",
    "high": "audio/mpeg",
    "standard": "audio/mp4",
}
QUALITY_FILE = {
    "hires": "hi.flac",
    "lossless": "lossless.flac",
    "high": "mp3_320.mp3",
    "standard": "aac_120.m4a",
}
SOURCE_INFO = {
    "wav": {"codec_name": "wav", "sample_rate": 44100, "bit_rate": 1411200, "bits_per_sample": 16, "is_lossless": True},
    "hi": {"codec_name": "flac", "sample_rate": 96000, "bit_rate": 4608000, "bits_per_sample": 24, "is_lossless": True},
    "lossless": {"codec_name": "flac", "sample_rate": 44100, "bit_rate": 1411200, "bits_per_sample": 16, "is_lossless": True},
    "mp3": {"codec_name": "mp3", "sample_rate": 44100, "bit_rate": 320000, "bits_per_sample": 0, "is_lossless": False},
}
SOURCE_FILE = {"wav": "original.wav", "hi": "hi.flac", "lossless": "lossless.flac", "mp3": "mp3_320.mp3"}

SONGS = [
    {
        "SongID": 101, "Title": "晨雾", "Artists": ["林间电台"], "Album": "清晨", "Duration": 8,
        "CoverPath": "/covers/cover_101.png", "Folder": "清晨", "source": "hi",
        "qualities": ["original", "hires", "lossless", "high", "standard"],
    },
    {
        "SongID": 102, "Title": "夜航", "Artists": ["北岸"], "Album": "潮汐", "Duration": 8,
        "CoverPath": "/covers/cover_102.png", "Folder": "潮汐", "source": "lossless",
        "qualities": ["original", "lossless", "high", "standard"],
    },
    {
        "SongID": 103, "Title": "雨落窗台", "Artists": ["苏木"], "Album": "小站", "Duration": 8,
        "CoverPath": "/covers/cover_103.png", "Folder": "小站", "source": "mp3",
        "qualities": ["original", "high", "standard"],
    },
    {
        "SongID": 104, "Title": "旧磁带", "Artists": ["慢车"], "Album": "旧物", "Duration": 8,
        "CoverPath": "/covers/cover_104.png", "Folder": "旧物", "source": "lossless",
        "qualities": ["original", "standard"],
    },
    {
        "SongID": 105, "Title": "褪色照片", "Artists": ["远山"], "Album": "回声", "Duration": 8,
        "CoverPath": "/covers/cover_105.png", "Folder": "回声", "source": "wav",
        "qualities": ["original", "high", "standard"],
        "fail_qualities": ["high"],
    },
    {
        "SongID": 106, "Title": "清晨收音机", "Artists": ["林间电台"], "Album": "清晨", "Duration": 8,
        "CoverPath": "/covers/cover_106.png", "Folder": "清晨", "source": "lossless",
        "qualities": ["original", "lossless", "high", "standard"],
    },
    {
        "SongID": 107, "Title": "无封面的电台转录", "Artists": ["慢车"], "Album": "旧物", "Duration": 8,
        "CoverPath": None, "Folder": "旧物", "source": "mp3",
        "qualities": ["original", "standard"],
    },
    {
        "SongID": 108, "Title": "沿着海岸线一直走到信号消失的地方（现场版）", "Artists": ["北岸", "林间电台"],
        "Album": "潮汐 · 现场录音", "Duration": 8, "CoverPath": "/covers/cover_108.png", "Folder": "潮汐",
        "source": "hi", "qualities": ["original", "hires", "lossless", "high", "standard"],
    },
]
SONG_BY_ID = {song["SongID"]: song for song in SONGS}

# 仅用于异常/歌词/断网回退测试的额外曲目：不出现在 /api/songs 列表里，避免改变既有 8 首曲库断言。
EXTRA_TEST_SONGS = [
    {
        "SongID": 109, "Title": "异常音质", "Artists": ["测试"], "Album": "异常", "Duration": 8,
        "CoverPath": "/covers/cover_101.png", "Folder": "异常", "source": "wav",
        "qualities": ["original"], "wrong_quality_header": "high",
    },
    {
        "SongID": 110, "Title": "缺少音质头", "Artists": ["测试"], "Album": "异常", "Duration": 8,
        "CoverPath": "/covers/cover_101.png", "Folder": "异常", "source": "wav",
        "qualities": ["original"], "omit_quality_header": True,
    },
    {
        "SongID": 111, "Title": "缺少长度", "Artists": ["测试"], "Album": "异常", "Duration": 8,
        "CoverPath": "/covers/cover_101.png", "Folder": "异常", "source": "wav",
        "qualities": ["original"], "omit_content_length": True,
    },
    {
        "SongID": 112, "Title": "非音频响应", "Artists": ["测试"], "Album": "异常", "Duration": 8,
        "CoverPath": "/covers/cover_101.png", "Folder": "异常", "source": "wav",
        "qualities": ["original"], "non_audio_mime": "text/plain",
    },
    {
        "SongID": 113, "Title": "截断响应", "Artists": ["测试"], "Album": "异常", "Duration": 8,
        "CoverPath": "/covers/cover_101.png", "Folder": "异常", "source": "wav",
        "qualities": ["original"], "truncate_body": 100,
    },
    {
        "SongID": 114, "Title": "慢速失败", "Artists": ["测试"], "Album": "异常", "Duration": 8,
        "CoverPath": None, "Folder": "异常", "source": "wav",
        "qualities": ["original"], "slow_fail_ms": 700, "slow_fail_status": 503,
    },
    {
        "SongID": 115, "Title": "在线切换测试", "Artists": ["测试"], "Album": "异常", "Duration": 8,
        "CoverPath": "/covers/cover_102.png", "Folder": "异常", "source": "wav",
        "qualities": ["original", "high"],
        "quality_files": {"high": "original.wav"}, "quality_mime": {"high": "audio/wav"},
    },
]
SONG_BY_ID.update({song["SongID"]: song for song in EXTRA_TEST_SONGS})

LYRICS = {
    101: (
        450,
        "[ti:晨雾]\n[ar:林间电台]\n[offset:0]\n"
        "[00:00.00]晨雾漫过山脊\n"
        "[00:00.60][00:02.00]风从林间来\n"
        "[00:01.00]第一缕光落在窗台\n"
        "[00:03.50]远方传来回声\n"
        "[00:05.00]慢慢走，别回头\n"
        "[00:05.80]露水打湿了鞋尖\n"
        "[00:06.30]山路弯弯\n"
        "[00:06.80]鸟鸣渐远\n"
        "[00:07.20]晨雾散去\n",
    ),
    102: (0, "夜航\n船灯在海上摇晃\n我们数着浪花\n"),
    103: (0, None),
    104: (0, "[offset:500]\r\n[00:01.00]旧磁带\r\n[00:03.00]慢慢转\r\n[00:05.500]沙沙作响\r\n"),
    105: (0, "[00:00.00]褪色照片\n[00:00:02.250]旧时光\n[00:04.10]远山回声\n"),
    106: (0, "[00:01.00]清晨收音机\n[00:03.00]调准频率\n[00:05.00]听见远方\n"),
    108: (
        30,
        "[00:00.00]沿着海岸线一直走\n[00:01.50]直到信号消失的地方\n"
        "[00:03.00]潮汐把名字带走\n[00:05.00]只剩下风还在唱\n",
    ),
}


class State:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.serial = 1
        self.access = "lite-access-token-1"
        self.refresh = "lite-refresh-token-1"
        self.access_exp = time.time() + 3600
        self.refresh_exp = time.time() + 7 * 86400
        self.requests = 0
        self.streams = 0
        self.refreshes = 0
        self.slow_ms = 0
        self.lyrics_delay_ms = 0
        self.stream_log: list[dict] = []
        self.lyrics_requests = 0

    def issue(self) -> dict:
        self.serial += 1
        self.access = f"lite-access-token-{self.serial}"
        self.refresh = f"lite-refresh-token-{self.serial}"
        self.access_exp = time.time() + 3600
        self.refresh_exp = time.time() + 7 * 86400
        return {"access_token": self.access, "refresh_token": self.refresh, "token_type": "bearer", "role": "User"}

    def check_access(self, token: str | None) -> bool:
        return bool(token) and token == self.access and time.time() < self.access_exp

    def check_refresh(self, token: str | None) -> bool:
        return bool(token) and token == self.refresh and time.time() < self.refresh_exp


STATE = State()


def public_song(song: dict) -> dict:
    return {
        "SongID": song["SongID"],
        "Title": song["Title"],
        "AddedAt": 1766900000000 + song["SongID"],
        "Album": song["Album"],
        "Duration": song["Duration"],
        "CoverPath": song["CoverPath"],
        "DefaultCoverPath": song["CoverPath"],
        "HasCustomCover": False,
        "HasCustomLyrics": False,
        "Bitrate": SOURCE_INFO[song["source"]]["bit_rate"],
        "SampleRate": SOURCE_INFO[song["source"]]["sample_rate"],
        "Folder": song["Folder"],
        "Artists": song["Artists"],
    }


class Handler(BaseHTTPRequestHandler):
    server_version = "MusicCloudLiteMock/1.0"
    protocol_version = "HTTP/1.0"

    def log_message(self, fmt: str, *args) -> None:  # noqa: A003 - 标准库签名
        # 默认访问日志带 query（可能含测试 token），统一关闭，由 log_request 输出脱敏摘要。
        pass

    # ───────────── 基础工具 ─────────────

    def send_json(self, status: int, payload: object) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def read_json(self) -> dict:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > 64 * 1024:
            return {}
        try:
            value = json.loads(self.rfile.read(length).decode("utf-8"))
            return value if isinstance(value, dict) else {}
        except (ValueError, UnicodeDecodeError):
            return {}

    def bearer_token(self) -> str | None:
        header = self.headers.get("Authorization", "")
        if header.startswith("Bearer "):
            return header[7:].strip()
        return None

    def query_token(self, query: dict) -> str | None:
        values = query.get("token")
        return values[0] if values else None

    def note(self, method: str, path: str, status: int, extra: str = "") -> None:
        # 永不打印 token 或完整查询串。
        print(f"[mock] {time.strftime('%H:%M:%S')} {method} {path} -> {status} {extra}".rstrip(), flush=True)

    def require_bearer(self) -> bool:
        token = self.bearer_token()
        if not token:
            self.send_json(401, {"detail": "Missing authorization header"})
            return False
        if not STATE.check_access(token):
            self.send_json(401, {"detail": "Invalid token"})
            return False
        return True

    def require_query_token(self, query: dict) -> bool:
        token = self.query_token(query)
        if not token:
            self.send_json(401, {"detail": "Missing media token"})
            return False
        if not STATE.check_access(token):
            self.send_json(401, {"detail": "Invalid token"})
            return False
        return True

    # ───────────── 路由 ─────────────

    def do_GET(self) -> None:  # noqa: N802 - 标准库约定
        parsed = urlparse(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)
        with STATE.lock:
            STATE.requests += 1
        if path == "/mock/state":
            with STATE.lock:
                self.send_json(200, {
                    "serial": STATE.serial,
                    "access_expired": time.time() >= STATE.access_exp,
                    "refresh_expired": time.time() >= STATE.refresh_exp,
                    "requests": STATE.requests,
                    "streams": STATE.streams,
                    "refreshes": STATE.refreshes,
                    "lyrics_requests": STATE.lyrics_requests,
                    "lyrics_delay_ms": STATE.lyrics_delay_ms,
                    "stream_log": list(STATE.stream_log),
                })
            return
        if path == "/api/songs":
            self.handle_songs()
            return
        if path.startswith("/api/song_info/"):
            self.handle_song_info(path, query)
            return
        if path.startswith("/api/stream/"):
            self.handle_stream(path, query)
            return
        if path.startswith("/api/lyrics/"):
            self.handle_lyrics(path)
            return
        if path == "/api/users/me":
            self.handle_me()
            return
        if path.startswith("/covers/"):
            self.handle_cover(path)
            return
        self.send_json(404, {"detail": "Not Found"})
        self.note("GET", path, 404)

    def do_POST(self) -> None:  # noqa: N802
        parsed = urlparse(self.path)
        path = parsed.path
        with STATE.lock:
            STATE.requests += 1
        if path == "/api/auth/login":
            self.handle_login()
            return
        if path == "/api/auth/refresh":
            self.handle_refresh()
            return
        if path == "/mock/expire-access":
            with STATE.lock:
                STATE.access_exp = 0
            self.send_json(200, {"detail": "access expired"})
            self.note("POST", path, 200)
            return
        if path == "/mock/expire-all":
            with STATE.lock:
                STATE.access_exp = 0
                STATE.refresh_exp = 0
            self.send_json(200, {"detail": "all tokens expired"})
            self.note("POST", path, 200)
            return
        if path == "/mock/restore":
            with STATE.lock:
                STATE.issue()
            self.send_json(200, {"detail": "tokens rotated"})
            return
        if path == "/mock/slow":
            body = self.read_json()
            try:
                ms = int(body.get("ms", 0))
            except (TypeError, ValueError):
                ms = 0
            with STATE.lock:
                STATE.slow_ms = max(0, min(5000, ms))
            self.send_json(200, {"slow_ms": STATE.slow_ms})
            return
        if path == "/mock/lyrics-delay":
            body = self.read_json()
            try:
                ms = int(body.get("ms", 0))
            except (TypeError, ValueError):
                ms = 0
            with STATE.lock:
                STATE.lyrics_delay_ms = max(0, min(5000, ms))
            self.send_json(200, {"lyrics_delay_ms": STATE.lyrics_delay_ms})
            return
        self.send_json(404, {"detail": "Not Found"})
        self.note("POST", path, 404)

    def do_HEAD(self) -> None:  # noqa: N802
        self.send_json(404, {"detail": "Not Found"})

    def handle_login(self) -> None:
        body = self.read_json()
        if body.get("username") == "lite" and body.get("password") == "test1234":
            with STATE.lock:
                payload = STATE.issue()
            self.send_json(200, payload)
            self.note("POST", "/api/auth/login", 200, "user=lite")
        else:
            self.send_json(401, {"detail": "Invalid username or password"})
            self.note("POST", "/api/auth/login", 401, "invalid")

    def handle_refresh(self) -> None:
        body = self.read_json()
        with STATE.lock:
            if not STATE.check_refresh(body.get("refresh_token")):
                self.send_json(401, {"detail": "Invalid or expired refresh token"})
                self.note("POST", "/api/auth/refresh", 401)
                return
            payload = STATE.issue()
            STATE.refreshes += 1
        self.send_json(200, payload)
        self.note("POST", "/api/auth/refresh", 200, "rotated")

    def handle_me(self) -> None:
        if not self.require_bearer():
            self.note("GET", "/api/users/me", 401)
            return
        self.send_json(200, {
            "UserID": 42,
            "Username": "lite",
            "Nickname": "Lite Tester",
            "Role": "User",
            "IsActive": True,
        })
        self.note("GET", "/api/users/me", 200)

    def handle_lyrics(self, path: str) -> None:
        if not self.require_bearer():
            self.note("GET", path, 401)
            return
        raw = path.rsplit("/", 1)[-1]
        if not raw.isdigit() or int(raw) not in SONG_BY_ID:
            self.send_json(404, {"detail": "Song not found"})
            self.note("GET", path, 404)
            return
        song_id = int(raw)
        with STATE.lock:
            STATE.lyrics_requests += 1
            extra_delay_ms = STATE.lyrics_delay_ms
        if song_id == 107:
            self.send_json(500, {"detail": "lyrics temporarily unavailable"})
            self.note("GET", path, 500)
            return
        delay_ms, text = LYRICS.get(song_id, (0, None))
        delay_ms += extra_delay_ms
        if delay_ms > 0:
            time.sleep(delay_ms / 1000.0)
        self.send_json(200, {
            "song_id": song_id,
            "lyrics": text,
            "source": "custom" if song_id == 104 else "default",
        })
        self.note("GET", path, 200, f"song={song_id} has_lyrics={text is not None}")

    def handle_songs(self) -> None:
        if not self.require_bearer():
            self.note("GET", "/api/songs", 401)
            return
        self.send_json(200, [public_song(song) for song in SONGS])
        self.note("GET", "/api/songs", 200, f"songs={len(SONGS)}")

    def handle_song_info(self, path: str, query: dict) -> None:
        if not self.require_query_token(query):
            self.note("GET", path, 401)
            return
        raw = path.rsplit("/", 1)[-1]
        if not raw.isdigit() or int(raw) not in SONG_BY_ID:
            self.send_json(404, {"detail": "Song not found"})
            self.note("GET", path, 404)
            return
        song = SONG_BY_ID[int(raw)]
        payload = dict(SOURCE_INFO[song["source"]])
        payload["available_qualities"] = ["original"] + [q for q in QUALITY_KEYS if q != "original" and q in song["qualities"]]
        self.send_json(200, payload)
        self.note("GET", path, 200, f"song={song['SongID']}")

    def handle_cover(self, path: str) -> None:
        name = path[len("/covers/"):]
        if not re.fullmatch(r"cover_10[1-8]\.png", name):
            self.send_json(404, {"detail": "Not Found"})
            self.note("GET", path, 404)
            return
        file = ASSETS / name
        if not file.is_file():
            self.send_json(404, {"detail": "Not Found"})
            return
        body = file.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", "image/png")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "public, max-age=3600")
        self.end_headers()
        self.wfile.write(body)
        self.note("GET", path, 200, f"bytes={len(body)}")

    def handle_stream(self, path: str, query: dict) -> None:
        raw = path.rsplit("/", 1)[-1]
        quality = (query.get("quality") or ["original"])[0]
        range_header = self.headers.get("Range")
        if quality not in QUALITY_KEYS:
            self.send_json(422, {"detail": [{"loc": ["query", "quality"], "msg": "invalid quality"}]})
            self.note("GET", path, 422, f"quality={quality}")
            return
        if not self.require_query_token(query):
            self.note("GET", path, 401, f"quality={quality}")
            return
        if not raw.isdigit() or int(raw) not in SONG_BY_ID:
            self.send_json(404, {"detail": "Song not found"})
            self.note("GET", path, 404, f"quality={quality}")
            return
        song = SONG_BY_ID[int(raw)]
        requested = quality
        slow_fail_ms = song.get("slow_fail_ms")
        if slow_fail_ms:
            time.sleep(slow_fail_ms / 1000.0)
            status = int(song.get("slow_fail_status", 503))
            detail = "Audio quality is temporarily unavailable" if status == 503 else "Mock stream failure"
            self.send_json(status, {"detail": detail})
            with STATE.lock:
                STATE.stream_log.append({"song": song["SongID"], "requested": requested,
                                         "actual": None, "status": status})
                del STATE.stream_log[:-100]
            self.note("GET", path, status, f"song={song['SongID']} requested={requested} slow_fail")
            return
        if quality in song.get("fail_qualities", []):
            self.send_json(503, {"detail": "Audio quality is temporarily unavailable"})
            self.note("GET", path, 503, f"song={song['SongID']} quality={quality}")
            return
        if quality != "original" and quality not in song["qualities"]:
            quality = "original"
        actual = quality
        if quality == "original":
            file = ASSETS / SOURCE_FILE[song["source"]]
            mime = None
        else:
            file = ASSETS / song.get("quality_files", {}).get(quality, QUALITY_FILE[quality])
            mime = song.get("quality_mime", {}).get(quality, QUALITY_MIME[quality])
        if not file.is_file():
            self.send_json(500, {"detail": "Mock asset missing"})
            self.note("GET", path, 500, f"missing={file.name}")
            return
        size = file.stat().st_size
        status = 200
        start, end = 0, size - 1
        if range_header:
            match = re.fullmatch(r"bytes=(\d*)-(\d*)", range_header.strip(), re.IGNORECASE)
            if not match or not any(match.groups()):
                self.send_json(416, {"detail": "Range not satisfiable"})
                return
            first, last = match.groups()
            if first:
                start = int(first)
                end = int(last) if last else min(size - 1, start + RANGE_CHUNK - 1)
            else:
                start = max(0, size - int(last))
            end = min(end, size - 1)
            if start > end or start >= size:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                self.note("GET", path, 416, f"song={song['SongID']} requested={requested}")
                return
            status = 206
        length = end - start + 1
        self.send_response(status)
        fallback_mime = {".m4a": "audio/mp4", ".mp3": "audio/mpeg", ".wav": "audio/wav"}.get(file.suffix, "audio/flac")
        content_type = song.get("non_audio_mime") or mime or fallback_mime
        self.send_header("Content-Type", content_type)
        if not song.get("omit_content_length"):
            self.send_header("Content-Length", str(length))
        self.send_header("Accept-Ranges", "bytes")
        if not song.get("omit_quality_header"):
            header_quality = song.get("wrong_quality_header") or actual
            self.send_header("X-MusicCloud-Quality", header_quality)
        self.send_header("Cache-Control", "no-store")
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        with STATE.lock:
            STATE.streams += 1
            STATE.stream_log.append({"song": song["SongID"], "requested": requested,
                                     "actual": actual, "status": status})
            del STATE.stream_log[:-100]
        self.note("GET", path, status, f"song={song['SongID']} requested={requested} actual={actual} range={start}-{end}/{size}")
        try:
            with file.open("rb") as stream:
                stream.seek(start)
                remaining = length
                truncate = int(song.get("truncate_body", 0) or 0)
                if truncate > 0:
                    remaining = max(0, remaining - truncate)
                while remaining > 0:
                    chunk = stream.read(min(32 * 1024, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
                    if STATE.slow_ms > 0:
                        time.sleep(STATE.slow_ms / 1000.0)
                if truncate > 0:
                    self.close_connection = True
        except (BrokenPipeError, ConnectionResetError):
            # 客户端切歌、取消缓存或清空缓存时会主动断开；这是正常情况。
            pass


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--throttle-ms", type=int, default=0, help="每个 32KiB 分片后的休眠毫秒数，用于观察进度/取消")
    args = parser.parse_args()
    STATE.slow_ms = max(0, args.throttle_ms)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.daemon_threads = True
    print(f"[mock] MusicCloudLite mock server on http://{args.host}:{args.port}/  user=lite password=test1234", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
