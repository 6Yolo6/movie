import requests
from requests.adapters import HTTPAdapter
import re
import hashlib
import base64
import hmac
import json
import time
import os
import argparse
import html as html_lib
import threading
import queue
import signal
import pymysql
from contextlib import contextmanager
from minio import Minio
from io import BytesIO
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse, urljoin, unquote
from email.utils import parsedate_to_datetime
if __package__:
    from .service_activity import ActivityMonitor
else:
    from service_activity import ActivityMonitor

# ================= Configuration =================
# MySQL Configuration
DB_HOST = os.getenv("GYING_DB_HOST", "localhost")
DB_USER = os.getenv("GYING_DB_USER", "gying_app")
DB_PORT = int(os.getenv("GYING_DB_PORT", "3306"))
DB_PASS = os.getenv("GYING_DB_PASSWORD", "")
DB_NAME = os.getenv("GYING_DB_NAME", "gying")

# MinIO Configuration (Update these credentials)
MINIO_ENDPOINT = os.getenv("GYING_MINIO_ENDPOINT", "localhost:9000")
MINIO_ACCESS_KEY = os.getenv("GYING_MINIO_ACCESS_KEY", "")
MINIO_SECRET_KEY = os.getenv("GYING_MINIO_SECRET_KEY", "")
MINIO_BUCKET = os.getenv("GYING_MINIO_BUCKET", "gying")
POSTER_WRITE_MODE = os.getenv("GYING_POSTER_WRITE_MODE", "minio").strip().lower()
POSTER_FILES_DIRECTORY = os.getenv("GYING_POSTER_FILES_DIRECTORY", "")
_POSTER_FILE_STORE = None
_POSTER_FILE_LOCK = threading.Lock()

# Crawler Configuration
TARGET_USER = os.getenv("GYING_TARGET_USER", "救星小窝")
COOKIE_STR = os.getenv("GYING_COOKIE", "")
LOGIN_USERNAME = os.getenv("GYING_USERNAME", "")
LOGIN_PASSWORD = os.getenv("GYING_PASSWORD", "")

HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36",
    "Cookie": COOKIE_STR,
    "Referer": "https://www.xn--wcv59z.com/"
}

BASE_URL = os.getenv("GYING_BASE_URL", "https://www.xn--wcv59z.com").rstrip("/")
SESSION_HEADERS = {k: v for k, v in HEADERS.items() if k.lower() != "cookie"}
POW_MIN_SECONDS = 3
_SITE_SESSION = None
_SITE_SESSION_LOCK = threading.RLock()
_RATE_LIMIT_LOCK = threading.Lock()
_SITE_LAST_REQUEST_AT = 0.0
_SITE_POW_EPOCH = 0
_SITE_LOGIN_EPOCH = 0
_SITE_SESSION_WARMED = False
_MINIO_CLIENT = None
_MINIO_LOCK = threading.Lock()
_BUCKET_READY = False
_IMAGE_SESSION = None
_IMAGE_SESSION_LOCK = threading.Lock()
_ACCOUNT_SOURCE = "ENV"
_ACCOUNT_UPDATED_AT = None
API_TOKEN = os.getenv("GYING_SOURCE_API_TOKEN", "")
API_HOST = os.getenv("GYING_SOURCE_API_HOST", "0.0.0.0")
API_PORT = int(os.getenv("GYING_SOURCE_API_PORT", "8091"))
IMAGE_CONNECT_TIMEOUT = float(os.getenv("GYING_IMAGE_CONNECT_TIMEOUT", "5"))
IMAGE_READ_TIMEOUT = float(os.getenv("GYING_IMAGE_READ_TIMEOUT", "30"))
IMAGE_MAX_ATTEMPTS = max(int(os.getenv("GYING_IMAGE_MAX_ATTEMPTS", "3")), 1)
IMAGE_MAX_BYTES = 10 * 1024 * 1024
IMAGE_EXTENSIONS = ("avif", "webp", "jpg", "png")
SITE_REQUEST_INTERVAL_SECONDS = max(float(os.getenv("GYING_REQUEST_INTERVAL_MS", "1000")) / 1000.0, 0.0)
IMAGE_SIZES = tuple(value.strip() for value in os.getenv("GYING_IMAGE_SIZES", "384,256").split(",")
                    if value.strip().isdigit())
DB_POOL_MAX_CONNECTIONS = 6

_JSON_DECODER = json.JSONDecoder()
_RE_CN_SEASON = re.compile(r'^(.*?)\s*第([0-9一二三四五六七八九十]+)季')
_RE_EN_SEASON = re.compile(r'^(.*?)\s+(?:Season\s*|S)(\d{1,2})(?=\s|$|[:：])', re.I)
_RE_FINAL_SEASON = re.compile(r'^(.*?)\s*(?:最终季|最終季|The\s+Final\s+Season|Final\s+Season)', re.I)
_RE_PART_SUFFIX = re.compile(r'(?i)(?<![a-z])part\s*\.?\s*\d+')
_RE_INSTALLMENT = re.compile(r'^(.*?[^\d\s])\s*(\d{1,2})(?:\s*[:：]\s*.+)?$')
_RE_SHARE_PWD = re.compile(r"[?&]pwd=([^&#]+)")
_RE_SHARE_HASH = re.compile(r"#([A-Za-z0-9]{4})$")
_RE_BT_DETAIL_ID = re.compile(r"/(?:bt|torrent)/([A-Za-z0-9]+)(?:[/?#]|$)", re.IGNORECASE)
_RE_TORRENT_URL = re.compile(r"\.torrent(?:[?#]|$)", re.IGNORECASE)
_RE_HTML_MAGNET = re.compile(r"magnet:\?[^\s\"'<>]+", re.IGNORECASE)
_RE_HTML_TORRENT = re.compile(r"(?:https?://|/)[^\s\"'<>]+\.torrent(?:\?[^\s\"'<>]+)?", re.IGNORECASE)
_RE_ALNUM_ID = re.compile(r"[A-Za-z0-9]+")
_RE_HEX40 = re.compile(r"[0-9a-fA-F]{40}")
_RE_HEX40_LOWER = re.compile(r"[0-9a-f]{40}")
_RE_BT_TICKET = re.compile(r"[A-Za-z0-9_-]{1,256}")
_RE_NO_CN_SUB = re.compile(r"(?i)无中文字幕|无中字|无字幕|不含中文字幕|不带中文字幕|没有字幕|未附字幕|no[ ._-]*(?:chinese[ ._-]*)?subtitles?")
_RE_CN_SUB = re.compile(r"(?i)中文字幕|中字|简中|繁中|简繁|中英.{0,8}字幕|中英双字|简体中文.{0,4}字幕|繁体中文.{0,4}字幕|(?<![a-z])(?:chs|cht)(?![a-z])|chinese[ ._-]*subtitles?")
_RE_QUALITY_4K = re.compile(r"(?i)(?<![a-z0-9])(?:4k|2160p?)(?![a-z0-9])")
_RE_QUALITY_1080P = re.compile(r"(?i)(?<![a-z0-9])1080p?(?![a-z0-9])")
_RE_BENCODE_INT = re.compile(rb'-?(0|[1-9][0-9]{0,18})')
_RE_BENCODE_LEN = re.compile(rb'0|[1-9][0-9]{0,8}')
_RE_PEOPLE_SPLIT = re.compile(r"\s*(?:/|,|，|;|；)\s*")
_RE_SERIES_NORM = re.compile(r"[\s\W_]+")
_RE_ROUTE_RESOURCES = re.compile(r"/resources/(mv|tv|ac)/([A-Za-z0-9]+)")
_RE_ROUTE_TORRENT_FILE = re.compile(r"/torrent-file/(mv|tv|ac)/([A-Za-z0-9]+)/([A-Za-z0-9]+)")
_RE_ROUTE_BT = re.compile(r"/bt/([A-Za-z0-9]+)")
_RE_ROUTE_MOVIE = re.compile(r"/movie/(mv|tv|ac)/([A-Za-z0-9]+)")

# ================= Services =================

def get_db_connection():
    return pymysql.connect(host=DB_HOST, port=DB_PORT, user=DB_USER, password=DB_PASS, database=DB_NAME, connect_timeout=5, read_timeout=30, write_timeout=30, cursorclass=pymysql.cursors.DictCursor)


class DbConnectionPool:
    def __init__(self, max_connections=DB_POOL_MAX_CONNECTIONS, acquire_timeout=30):
        self._pool = queue.Queue(maxsize=max_connections)
        self._slots = threading.BoundedSemaphore(max_connections)
        self._acquire_timeout = acquire_timeout
        self._lock = threading.Lock()
        self._generation = 0

    @staticmethod
    def _safe_close(conn):
        if conn is None:
            return
        try:
            conn.close()
        except Exception:
            pass

    def acquire(self):
        if not self._slots.acquire(timeout=self._acquire_timeout):
            raise RuntimeError("Database connection pool exhausted")
        try:
            with self._lock:
                generation = self._generation
            while True:
                try:
                    conn = self._pool.get_nowait()
                except queue.Empty:
                    return get_db_connection(), generation
                try:
                    conn.ping(reconnect=True)
                    return conn, generation
                except Exception:
                    self._safe_close(conn)
        except BaseException:
            self._slots.release()
            raise

    def release(self, conn, generation, discard=False):
        try:
            if conn is None:
                return
            with self._lock:
                current_generation = self._generation
            if discard or generation != current_generation or not getattr(conn, "open", True):
                self._safe_close(conn)
                return
            try:
                self._pool.put_nowait(conn)
            except queue.Full:
                self._safe_close(conn)
        finally:
            self._slots.release()

    @contextmanager
    def connection(self):
        conn, generation = self.acquire()
        failed = False
        try:
            yield conn
        except BaseException:
            failed = True
            raise
        finally:
            self.release(conn, generation, discard=failed)

    def close_all(self):
        with self._lock:
            self._generation += 1
        while True:
            try:
                conn = self._pool.get_nowait()
            except queue.Empty:
                break
            self._safe_close(conn)


_DB_POOL = DbConnectionPool()


@contextmanager
def get_pooled_db_connection():
    with _DB_POOL.connection() as conn:
        yield conn


def close_db_pool():
    _DB_POOL.close_all()


def get_minio_client():
    global _MINIO_CLIENT
    if _MINIO_CLIENT is None:
        with _MINIO_LOCK:
            if _MINIO_CLIENT is None:
                _MINIO_CLIENT = Minio(
                    MINIO_ENDPOINT,
                    access_key=MINIO_ACCESS_KEY,
                    secret_key=MINIO_SECRET_KEY,
                    secure=False,
                )
    return _MINIO_CLIENT


def ensure_minio_bucket(client):
    global _BUCKET_READY
    if _BUCKET_READY:
        return
    with _MINIO_LOCK:
        if not _BUCKET_READY:
            if not client.bucket_exists(MINIO_BUCKET):
                client.make_bucket(MINIO_BUCKET)
            _BUCKET_READY = True


def poster_write_mode():
    if POSTER_WRITE_MODE not in ("minio", "mirror", "files"):
        raise ValueError("Unknown poster write mode")
    return POSTER_WRITE_MODE


def get_poster_file_store():
    global _POSTER_FILE_STORE
    if _POSTER_FILE_STORE is None:
        with _POSTER_FILE_LOCK:
            if _POSTER_FILE_STORE is None:
                if __package__:
                    from .poster_files import FilePosterStore
                else:
                    from poster_files import FilePosterStore
                _POSTER_FILE_STORE = FilePosterStore(POSTER_FILES_DIRECTORY)
    return _POSTER_FILE_STORE


def poster_representation(headers, etag, modified, content_type):
    if __package__:
        from .poster_files import representation
    else:
        from poster_files import representation
    selected = {}
    for name, value in headers.items():
        lower = name.lower()
        if lower in ("cache-control", "content-disposition", "content-encoding", "content-language", "expires") or lower.startswith("x-amz-meta-"):
            selected[name] = value
    if not etag:
        raise OSError("Poster origin omitted its ETag")
    return representation(content_type, etag, int(modified.timestamp() * 1000), selected)


def mirror_existing_poster(client, key):
    if __package__:
        from .poster_files import Source
    else:
        from poster_files import Source

    def reader():
        response = client.get_object(MINIO_BUCKET, key)
        try:
            headers = response.headers
            etag = headers.get("etag", "").removeprefix('"').removesuffix('"')
            selected = poster_representation(headers, etag, parsedate_to_datetime(headers["last-modified"]), headers["content-type"])
            return Source(response, int(headers["content-length"]), selected)
        except Exception:
            response.close()
            response.release_conn()
            raise

    get_poster_file_store().import_from(key, reader)


def store_poster_object(client, key, body, content_type):
    mode = poster_write_mode()
    if mode == "minio":
        client.put_object(MINIO_BUCKET, key, BytesIO(body), len(body), content_type=content_type)
        return
    store = get_poster_file_store()
    if mode == "files":
        store.put(key, body, content_type)
        return

    def origin_writer(blob, proposed):
        with blob.open("rb") as source:
            written = client.put_object(MINIO_BUCKET, key, source, proposed["bytes"], content_type=content_type)
        observed = client.stat_object(MINIO_BUCKET, key)
        if written.etag != observed.etag or observed.size != proposed["bytes"]:
            raise OSError("Poster origin changed while mirroring")
        return poster_representation(observed.metadata, observed.etag, observed.last_modified, observed.content_type)

    store.put(key, body, content_type, origin_writer=origin_writer)


def get_image_session():
    global _IMAGE_SESSION
    if _IMAGE_SESSION is None:
        with _IMAGE_SESSION_LOCK:
            if _IMAGE_SESSION is None:
                session = requests.Session()
                adapter = HTTPAdapter(pool_connections=2, pool_maxsize=6)
                session.mount("https://", adapter)
                session.mount("http://", adapter)
                session.headers.update({"User-Agent": SESSION_HEADERS.get("User-Agent", HEADERS["User-Agent"])})
                _IMAGE_SESSION = session
    return _IMAGE_SESSION

def detect_image_content_type(body, content_type=""):
    if not body:
        return None
    if body[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if body[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if len(body) >= 12 and body[:4] == b"RIFF" and body[8:12] == b"WEBP":
        return "image/webp"
    if len(body) >= 12 and body[4:8] == b"ftyp" and body[8:12] in (b"avif", b"avis"):
        return "image/avif"
    normalized = (content_type or "").split(";", 1)[0].strip().lower()
    return normalized if normalized in ("image/jpeg", "image/png", "image/webp", "image/avif") else None


def upload_image_by_pattern(type_code, movie_id):
    try:
        mode = poster_write_mode()
        client = get_minio_client() if mode != "files" else None
        if client is not None:
            ensure_minio_bucket(client)
        if mode != "minio":
            get_poster_file_store()
    except Exception as error:
        print(f"   ⚠️ Image storage warning: {error}")
        return None

    sizes = IMAGE_SIZES or ("384",)
    prefix = f"{type_code}/{movie_id}/"
    existing_objects = set()
    if client is not None:
        try:
            for obj in client.list_objects(MINIO_BUCKET, prefix=prefix):
                name = getattr(obj, "object_name", None)
                if name:
                    existing_objects.add(name)
        except Exception:
            pass

    for size in sizes:
        for extension in IMAGE_EXTENSIONS:
            object_name = f"{prefix}{size}.{extension}"
            if mode == "files" and get_poster_file_store().exists(object_name) or object_name in existing_objects:
                if mode == "mirror":
                    try:
                        mirror_existing_poster(client, object_name)
                    except Exception as error:
                        print(f"   ⚠️ Image mirror warning: {type(error).__name__}")
                        return None
                storage_name = "files" if mode == "files" else "MinIO"
                print(f"   图片已存在 ({storage_name}): {object_name}")
                return object_name

    image_session = get_image_session()
    failures = []
    for size in sizes:
        for requested_extension in IMAGE_EXTENSIONS:
            target_url = f"https://img.1234cdn.com/img/{type_code}/{movie_id}/{size}.{requested_extension}"
            for attempt in range(1, IMAGE_MAX_ATTEMPTS + 1):
                resp = None
                try:
                    print(f"   下载图片: {target_url} (attempt {attempt}/{IMAGE_MAX_ATTEMPTS})")
                    resp = image_session.get(
                        target_url,
                        headers={"Referer": f"{BASE_URL}/{type_code}/{movie_id}"},
                        timeout=(IMAGE_CONNECT_TIMEOUT, IMAGE_READ_TIMEOUT),
                        stream=True,
                    )
                    if resp.status_code != 200:
                        failures.append(f"{size}.{requested_extension}: HTTP {resp.status_code}")
                        break
                    buffer_bounded_response(resp, IMAGE_MAX_BYTES)
                    content_type = detect_image_content_type(resp.content, resp.headers.get("Content-Type"))
                    if not content_type:
                        failures.append(f"{size}.{requested_extension}: invalid image response")
                        break
                    extension = {
                        "image/jpeg": "jpg", "image/png": "png",
                        "image/webp": "webp", "image/avif": "avif",
                    }[content_type]
                    object_name = f"{type_code}/{movie_id}/{size}.{extension}"
                    store_poster_object(client, object_name, resp.content, content_type)
                    return object_name
                except (requests.Timeout, requests.ConnectionError) as error:
                    failures.append(f"{size}.{requested_extension}/{attempt}: {error}")
                    if attempt < IMAGE_MAX_ATTEMPTS:
                        time.sleep(min(2 ** (attempt - 1), 4))
                except Exception as error:
                    failures.append(f"{size}.{requested_extension}/{attempt}: {error}")
                    break
                finally:
                    if resp is not None:
                        resp.close()

    print(f"   ⚠️ Image upload warning: {'; '.join(failures[-5:])}")
    return None

# ================= Core Logic =================

# ... (Imports and Config same)

CN_MAP = {'一': 1, '二': 2, '三': 3, '四': 4, '五': 5, '六': 6, '七': 7, '八': 8, '九': 9, '十': 10}

def parse_season(text, type_code=None):
    if not text:
        return None, None
    text = text.strip()
    # A season marker outranks a Part suffix: 第三季 Part.2 is season 3, not 2.
    match = _RE_CN_SEASON.search(text)
    if match and match.group(1).strip():
        token = match.group(2)
        if token.isdigit():
            value = int(token)
        elif '十' in token:
            tens, _, units = token.partition('十')
            value = (CN_MAP.get(tens, 1) if tens else 1) * 10 + CN_MAP.get(units, 0)
        else:
            value = CN_MAP.get(token, 0)
        if 0 < value <= 99:
            return match.group(1).strip(), value
    english = _RE_EN_SEASON.search(text)
    if english and english.group(1).strip() and int(english.group(2)) > 0:
        return english.group(1).strip(), int(english.group(2))
    # Final/Part labels do not identify a season ordinal. Keep it unknown rather
    # than comparing an invented season 1/2 with a verified local season.
    final = _RE_FINAL_SEASON.search(text)
    if final:
        return final.group(1).strip() or text, None
    if _RE_PART_SUFFIX.search(text):
        return text, None
    installment = _RE_INSTALLMENT.search(text)
    if installment and len(installment.group(1).strip()) >= 2 and 0 < int(installment.group(2)) <= 99:
        return installment.group(1).strip(), int(installment.group(2))
    # Four-digit years/numbers in a title (大明王朝1566, 1984) are not seasons.
    return text, 1

def list_get(values, index, default=""):
    if not isinstance(values, list) or index >= len(values):
        return default
    value = values[index]
    return default if value is None else value

def text_value(value, default=""):
    """Return a bounded scalar string for values coming from loosely-typed GYING JSON."""
    if value is None:
        return default
    if isinstance(value, (list, tuple)):
        # Parallel-array responses must be indexed by the caller. Never stringify
        # the complete array into a resource name.
        return default
    if isinstance(value, dict):
        return default
    text = str(value).strip()
    return text or default

def bounded_text(value, max_length, default=""):
    text = text_value(value, default)
    return text[:max_length] if len(text) > max_length else text

def detect_provider(raw):
    raw = raw or ""
    if "百度" in raw: return "BAIDU"
    if "迅雷" in raw: return "XUNLEI"
    if "夸克" in raw: return "QUARK"
    if "阿里" in raw: return "ALIYUN"
    if "UC" in raw.upper(): return "UC"
    if "磁" in raw or "BT" in raw.upper(): return "P2P"
    return "OTHER"


def detect_provider_from_url(url, fallback="OTHER"):
    """Prefer the share URL host over unreliable parallel type arrays."""
    value = html_lib.unescape(str(url or "")).strip().lower()
    if value.startswith("magnet:") or is_torrent_url(value):
        return "P2P"
    try:
        host = (urlparse(value).hostname or "").lower()
    except ValueError:
        host = ""
    if host == "pan.quark.cn" or host.endswith(".pan.quark.cn"):
        return "QUARK"
    if host == "pan.xunlei.com" or host.endswith(".pan.xunlei.com"):
        return "XUNLEI"
    if host in ("pan.baidu.com", "yun.baidu.com") or host.endswith(".pan.baidu.com"):
        return "BAIDU"
    if host in ("www.alipan.com", "www.aliyundrive.com") or host.endswith(".alipan.com"):
        return "ALIYUN"
    if host == "drive.uc.cn" or host.endswith(".drive.uc.cn"):
        return "UC"
    return fallback or "OTHER"


def should_ingest_resource(resource):
    """Only ingest owned cloud shares; public P2P links remain eligible."""
    if not isinstance(resource, dict):
        return False
    url = str(resource.get("url") or "").strip()
    if is_account_torrent_download(url):
        return False
    provider = detect_provider_from_url(
        url, resource.get("provider") or detect_provider(resource.get("tname", "")))
    link_type = resource.get("type") or detect_resource_type(url, provider)
    if link_type in ("MAGNET", "TORRENT") or provider == "P2P":
        return True
    return bool(resource.get("is_own"))


def detect_resource_type(url, provider):
    lower_url = (url or "").lower()
    if lower_url.startswith("magnet:"):
        return "MAGNET"
    if lower_url.endswith(".torrent") or provider == "P2P":
        return "TORRENT"
    return "DISK"

def extract_share_code(url, explicit_code=""):
    if explicit_code and explicit_code not in ("无", "暂无", "-"):
        return str(explicit_code).strip()

    if not url:
        return ""

    match = _RE_SHARE_PWD.search(url)
    if match:
        return match.group(1)

    match = _RE_SHARE_HASH.search(url)
    if match:
        return match.group(1)

    return ""

def bt_detail_id(url):
    if not url:
        return ""
    match = _RE_BT_DETAIL_ID.search(str(url))
    return match.group(1) if match else ""


def is_bt_detail_url(url):
    return bool(bt_detail_id(url))


def is_torrent_url(url):
    return bool(_RE_TORRENT_URL.search(str(url or "")))


def _absolute_site_url(value, base_url):
    value = html_lib.unescape(str(value or "")).strip()
    if not value:
        return ""
    return urljoin(base_url, value)


def _collect_bt_resource_urls(value, base_url, key_hint="", result=None):
    """Collect only actual magnet/torrent URLs, never a BT detail page URL."""
    if result is None:
        result = []

    if isinstance(value, str):
        text = html_lib.unescape(value).strip()
        if text.lower().startswith("magnet:") or is_torrent_url(text):
            absolute = _absolute_site_url(text, base_url)
            if absolute and absolute not in result:
                result.append(absolute)
        elif key_hint in ("magnet", "magnet_url", "torrent", "torrent_url", "download_url"):
            absolute = _absolute_site_url(text, base_url)
            if absolute and (absolute.lower().startswith("magnet:") or is_torrent_url(absolute)):
                if absolute not in result:
                    result.append(absolute)
        return result

    if isinstance(value, list):
        for item in value:
            _collect_bt_resource_urls(item, base_url, key_hint, result)
        return result

    if isinstance(value, dict):
        for key, item in value.items():
            _collect_bt_resource_urls(item, base_url, str(key).lower(), result)
        return result

    return result


def _collect_bt_resource_urls_from_html(text, base_url):
    decoded = html_lib.unescape(text or "")
    result = []
    for match in _RE_HTML_MAGNET.findall(decoded):
        value = match.rstrip("),;]")
        if value not in result:
            result.append(value)
    for match in _RE_HTML_TORRENT.findall(decoded):
        value = _absolute_site_url(match.rstrip("),;]"), base_url)
        if value not in result:
            result.append(value)
    return result


def fetch_bt_resources(bt_id, title_hint=""):
    """Fetch a GYING BT detail page and return only actual magnet/torrent links."""
    safe_id = str(bt_id or "").strip()
    if not _RE_ALNUM_ID.fullmatch(safe_id):
        raise ValueError("invalid GYING BT id")
    detail_url = f"{BASE_URL}/bt/{safe_id}"
    resp = site_get(
        detail_url,
        timeout=15,
        headers={
            "Accept": "application/json, text/html, */*; q=0.01",
            "Referer": f"{BASE_URL}/",
            "X-Requested-With": "XMLHttpRequest",
        },
    )
    if is_login_required_response(resp) or resp.status_code in (401, 403):
        raise RuntimeError("GYING authentication required for BT resource")
    if is_pow_challenge_response(resp):
        raise RuntimeError("GYING browser verification required for BT resource")
    if resp.status_code != 200:
        raise RuntimeError(f"GYING BT HTTP {resp.status_code}")

    title = title_hint or ""
    urls = []
    try:
        payload = resp.json()
        urls = _collect_bt_resource_urls(payload, detail_url)
        if isinstance(payload, dict):
            data = payload.get("d") or payload.get("data") or payload
            if isinstance(data, dict):
                title = str(data.get("title") or data.get("name") or title).strip()
    except ValueError:
        pass
    if not urls:
        urls = _collect_bt_resource_urls_from_html(resp.text, detail_url)
    if not urls:
        if any(flag in resp.text for flag in ("未登录", "访问受限", "登录")):
            raise RuntimeError("GYING authentication required for BT resource")
        return []

    resources = []
    for index, url in enumerate(urls, 1):
        link_type = "MAGNET" if url.lower().startswith("magnet:") else "TORRENT"
        resources.append({
            "source_id": safe_id,
            "source_ref": safe_id,
            "source_url": detail_url,
            "title": title or f"GYING BT {safe_id} #{index}",
            "url": url,
            "code": "",
            "provider": "P2P",
            "type": link_type,
            "tname": "BT",
            "uploader": "",
            "is_own": False,
        })
    return resources


def expand_bt_resources(resources, fallback_source_url=None, strict=False):
    expanded = []
    for resource in resources or []:
        url = str(resource.get("url") or "").strip()
        bt_id = bt_detail_id(url)
        if not bt_id:
            item = dict(resource)
            item.setdefault("source_url", fallback_source_url)
            expanded.append(item)
            continue
        try:
            bt_items = fetch_bt_resources(bt_id, resource.get("title") or "")
            if bt_items:
                expanded.extend(bt_items)
            elif strict:
                raise RuntimeError("GYING BT detail contained no usable P2P links")
        except Exception as error:
            if strict:
                raise RuntimeError("GYING BT resource retrieval failed") from error
            print(f"      ⚠️ BT resource {bt_id} unavailable: {error}")
    return expanded


def load_cookie_string(session, cookie_str):
    if not cookie_str or cookie_str == "***":
        return

    cookies = SimpleCookie()
    try:
        cookies.load(cookie_str)
    except Exception:
        print("      Ignoring invalid COOKIE_STR; login env vars can still authenticate.")
        return

    domain = urlparse(BASE_URL).hostname
    for key, morsel in cookies.items():
        session.cookies.set(key, morsel.value, domain=domain, path="/")

def get_site_session():
    global _SITE_SESSION
    with _SITE_SESSION_LOCK:
        if _SITE_SESSION is None:
            session = requests.Session()
            adapter = HTTPAdapter(pool_connections=2, pool_maxsize=4)
            session.mount("https://", adapter)
            session.mount("http://", adapter)
            session.headers.update(SESSION_HEADERS)
            load_cookie_string(session, COOKIE_STR)
            _SITE_SESSION = session
        return _SITE_SESSION


def reset_site_session():
    global _SITE_SESSION, _SITE_SESSION_WARMED
    with _SITE_SESSION_LOCK:
        old_session = _SITE_SESSION
        _SITE_SESSION = None
        _SITE_SESSION_WARMED = False
    if old_session is not None:
        try:
            old_session.close()
        except Exception:
            pass


def close_runtime_resources():
    global _IMAGE_SESSION
    close_db_pool()
    reset_site_session()
    with _IMAGE_SESSION_LOCK:
        old_image_session = _IMAGE_SESSION
        _IMAGE_SESSION = None
    if old_image_session is not None:
        try:
            old_image_session.close()
        except Exception:
            pass

def account_status():
    return {
        "username": LOGIN_USERNAME,
        "targetUser": TARGET_USER,
        "passwordConfigured": bool(LOGIN_PASSWORD),
        "cookieConfigured": bool(COOKIE_STR),
        "source": _ACCOUNT_SOURCE,
        "updatedAt": _ACCOUNT_UPDATED_AT,
    }

def configure_site_account(payload):
    global TARGET_USER, COOKIE_STR, LOGIN_USERNAME, LOGIN_PASSWORD
    global HEADERS, SESSION_HEADERS, _SITE_SESSION, _SITE_SESSION_WARMED, _ACCOUNT_SOURCE, _ACCOUNT_UPDATED_AT

    username = str(payload.get("username") or "").strip()
    target_user = str(payload.get("targetUser") or "").strip()
    if not username:
        raise ValueError("username is required")
    if not target_user:
        raise ValueError("targetUser is required")

    with _SITE_SESSION_LOCK:
        LOGIN_USERNAME = username
        TARGET_USER = target_user
        if "password" in payload and payload.get("password") is not None:
            password = str(payload.get("password") or "")
            if password:
                LOGIN_PASSWORD = password
        if payload.get("clearCookie"):
            COOKIE_STR = ""
        elif "cookie" in payload and payload.get("cookie") is not None:
            COOKIE_STR = str(payload.get("cookie") or "").strip()
        HEADERS = {
            **HEADERS,
            "Cookie": COOKIE_STR,
        }
        SESSION_HEADERS = {k: v for k, v in HEADERS.items() if k.lower() != "cookie"}
        old_session = _SITE_SESSION
        _SITE_SESSION = None
        _SITE_SESSION_WARMED = False
        _ACCOUNT_SOURCE = "RUNTIME"
        _ACCOUNT_UPDATED_AT = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    if old_session is not None:
        try:
            old_session.close()
        except Exception:
            pass
    return account_status()

def is_pow_challenge_response(resp):
    if resp is None:
        return False
    text = resp.text or ""
    if "419" in text:
        headers = getattr(resp, "headers", None)
        content_type = (headers.get("Content-Type") or "").lower() if headers else ""
        if "json" in content_type or text.lstrip().startswith("{"):
            try:
                payload = resp.json()
                if isinstance(payload, dict) and payload.get("code") == 419:
                    return True
            except ValueError:
                pass
    return "powSolve" in text or ("/res/pow" in text and any(flag in text for flag in ("浏览器验证", "浏览器安全验证", "安全验证")))
def is_login_required_response(resp):
    text = resp.text if resp is not None else ""
    return (
        ("未登录" in text and "访问受限" in text)
        or "会话已过期" in text
        or ("跳转提示" in text and "/user/login" in text)
    )

def solve_browser_pow(session, referer_url):
    try:
        challenge_resp = session.get(
            f"{BASE_URL}/res/pow",
            headers={"Accept": "application/json", "Referer": referer_url},
            timeout=10,
        )
        if challenge_resp.status_code != 200:
            print(f"      PoW challenge HTTP {challenge_resp.status_code}")
            return False

        challenge = challenge_resp.json()
        modulus = int(challenge["N"], 16)
        value = int(challenge["x"], 16)
        steps = int(challenge["t"])

        started_at = time.time()
        for _ in range(steps):
            value = (value * value) % modulus

        elapsed = time.time() - started_at
        if elapsed < POW_MIN_SECONDS:
            time.sleep(POW_MIN_SECONDS - elapsed)

        verify_resp = session.post(
            f"{BASE_URL}/res/pow",
            data={"y": format(value, "x")},
            headers={
                "Accept": "application/json",
                "Content-Type": "application/x-www-form-urlencoded",
                "Referer": referer_url,
            },
            timeout=10,
        )
        verify = verify_resp.json()
        if verify.get("success"):
            print("      Browser verification solved.")
            return True

        print(f"      PoW verification failed: {verify}")
    except Exception as e:
        print(f"      PoW verification failed: {e}")

    return False

def login_site_session(session):
    if not LOGIN_USERNAME or not LOGIN_PASSWORD:
        print("      Login required. Set GYING_USERNAME and GYING_PASSWORD env vars, or refresh COOKIE_STR with a valid app_auth.")
        return False

    login_url = f"{BASE_URL}/user/login"
    try:
        resp = session.get(login_url, headers={"Referer": f"{BASE_URL}/"}, timeout=10)
        if is_pow_challenge_response(resp):
            if not solve_browser_pow(session, login_url):
                return False
            session.get(login_url, headers={"Referer": f"{BASE_URL}/"}, timeout=10)

        payload = {
            "code": "",
            "siteid": "1",
            "dosubmit": "1",
            "cookietime": "10506240",
            "username": LOGIN_USERNAME,
            "password": LOGIN_PASSWORD,
        }
        login_resp = session.post(
            login_url,
            data=payload,
            headers={"Accept": "application/json", "Referer": login_url},
            timeout=10,
        )
        result = login_resp.json()
        if result.get("code") == 200:
            print("      Site login succeeded.")
            return True

        if result.get("captcha"):
            print("      Site login requires captcha; complete login in browser and refresh COOKIE_STR.")
        else:
            print(f"      Site login failed: {result.get('msg') or result}")
    except Exception as e:
        print(f"      Site login failed: {e}")

    return False

def wait_for_site_request_slot():
    global _SITE_LAST_REQUEST_AT
    interval = SITE_REQUEST_INTERVAL_SECONDS
    if interval <= 0:
        return
    with _RATE_LIMIT_LOCK:
        now = time.monotonic()
        if _SITE_LAST_REQUEST_AT <= 0.0:
            scheduled = now
        else:
            scheduled = max(now, _SITE_LAST_REQUEST_AT + interval)
        _SITE_LAST_REQUEST_AT = scheduled
    delay = scheduled - now
    if delay > 0:
        time.sleep(delay)


def _ensure_browser_pow(session, referer_url, seen_epoch):
    global _SITE_POW_EPOCH
    with _SITE_SESSION_LOCK:
        if _SITE_POW_EPOCH != seen_epoch:
            return True
        if solve_browser_pow(session, referer_url):
            _SITE_POW_EPOCH += 1
            return True
        return False


def _ensure_site_login(session, seen_epoch):
    global _SITE_LOGIN_EPOCH
    with _SITE_SESSION_LOCK:
        if _SITE_LOGIN_EPOCH != seen_epoch:
            return True
        if login_site_session(session):
            _SITE_LOGIN_EPOCH += 1
            return True
        return False


def buffer_bounded_response(response, max_bytes):
    """Bound decoded bytes before requests' text/JSON challenge probes can read them.

    Cache the completed body using requests.Response's normal content fields so
    text, json and content share the same bounded bytes (including on retries).
    The caller owns response cleanup on both success and failure.
    """
    try:
        declared_length = int(response.headers.get("Content-Length", ""))
    except (TypeError, ValueError):
        declared_length = None
    if declared_length is not None and declared_length > max_bytes:
        raise RuntimeError("Site response exceeds the allowed size")

    content = bytearray()
    for chunk in response.iter_content(chunk_size=min(65536, max_bytes + 1)):
        if len(content) + len(chunk) > max_bytes:
            raise RuntimeError("Site response exceeds the allowed size")
        content.extend(chunk)
    response._content = bytes(content)
    response._content_consumed = True


def site_get(url, *, timeout=10, headers=None, max_response_bytes=None, **kwargs):
    global _SITE_SESSION_WARMED
    if max_response_bytes is not None:
        if isinstance(max_response_bytes, bool) or not isinstance(max_response_bytes, int) or max_response_bytes <= 0:
            raise ValueError("max_response_bytes must be a positive integer")
        # A non-streaming Session.get would consume the body before we can bound it.
        kwargs["stream"] = True

    session = get_site_session()
    request_headers = headers or {}
    resp = None

    def request_response():
        nonlocal resp
        if resp is not None:
            resp.close()
            resp = None
        wait_for_site_request_slot()
        resp = session.get(url, timeout=timeout, headers=request_headers, **kwargs)
        if max_response_bytes is not None:
            buffer_bounded_response(resp, max_response_bytes)
        return resp

    try:
        pow_epoch = _SITE_POW_EPOCH
        login_epoch = _SITE_LOGIN_EPOCH
        request_response()
        pow_challenged = is_pow_challenge_response(resp)
        if pow_challenged:
            if _ensure_browser_pow(session, url, pow_epoch):
                request_response()
                pow_challenged = False

        login_required = is_login_required_response(resp)
        if login_required:
            if _ensure_site_login(session, login_epoch):
                pow_epoch = _SITE_POW_EPOCH
                request_response()
                login_required = False
                if is_pow_challenge_response(resp):
                    if _ensure_browser_pow(session, url, pow_epoch):
                        request_response()
                    else:
                        pow_challenged = True
        if (not pow_challenged and not login_required
                and resp is not None and resp.status_code == 200 and session is _SITE_SESSION):
            _SITE_SESSION_WARMED = True
        return resp
    except BaseException:
        if resp is not None:
            resp.close()
        raise


def site_post(url, *, data=None, timeout=15, headers=None, **kwargs):
    global _SITE_SESSION_WARMED
    session = get_site_session()
    request_headers = headers or {}
    referer = request_headers.get("Referer", BASE_URL + "/")

    if not _SITE_SESSION_WARMED:
        warmup = None
        try:
            pow_epoch = _SITE_POW_EPOCH
            login_epoch = _SITE_LOGIN_EPOCH
            wait_for_site_request_slot()
            warmup = session.get(referer, timeout=timeout)
            if is_pow_challenge_response(warmup) and _ensure_browser_pow(session, referer, pow_epoch):
                warmup.close()
                warmup = None
                wait_for_site_request_slot()
                warmup = session.get(referer, timeout=timeout)
            if is_login_required_response(warmup) and not _ensure_site_login(session, login_epoch):
                raise RuntimeError("Gying login is required")
            if session is _SITE_SESSION:
                _SITE_SESSION_WARMED = True
        finally:
            if warmup is not None:
                warmup.close()

    resp = None

    def post_response():
        nonlocal resp
        if resp is not None:
            resp.close()
            resp = None
        wait_for_site_request_slot()
        resp = session.post(url, data=data or {}, timeout=timeout, headers=request_headers, **kwargs)
        return resp

    try:
        pow_epoch = _SITE_POW_EPOCH
        login_epoch = _SITE_LOGIN_EPOCH
        post_response()
        if is_pow_challenge_response(resp) and _ensure_browser_pow(session, referer, pow_epoch):
            post_response()
        if is_login_required_response(resp) and _ensure_site_login(session, login_epoch):
            post_response()
        return resp
    except BaseException:
        if resp is not None:
            resp.close()
        raise

def parse_site_action_response(resp):
    try:
        data = resp.json()
    except ValueError:
        raise RuntimeError(f"Gying returned non-JSON response (HTTP {resp.status_code})")

    success = resp.ok and (
        data.get("success") is True
        or data.get("code") in (0, 1, 200)
        or data.get("status") in ("success", "ok")
    )
    if not success:
        raise RuntimeError(str(data.get("msg") or data.get("message") or data))
    return data

def extract_js_assignment_json(text, assignment):
    marker = re.search(rf"{re.escape(assignment)}\s*=", text)
    if not marker:
        return None

    start = text.find("{", marker.end())
    if start == -1:
        return None

    try:
        value, _ = _JSON_DECODER.raw_decode(text, start)
        return value
    except json.JSONDecodeError:
        return None

def fetch_movie_metadata(type_code, mid):
    url = f"{BASE_URL}/{type_code}/{mid}"
    try:
        resp = site_get(url, timeout=10)
    except Exception as e:
        print(f"      ⚠️ Metadata request failed: {url} ({e})")
        return None

    if resp.status_code != 200:
        print(f"      ⚠️ Metadata HTTP {resp.status_code}: {url}")
        return None

    try:
        data = resp.json()
        if isinstance(data, dict):
            meta = data.get("d") or data.get("data")
            if isinstance(meta, dict):
                return meta
    except ValueError:
        pass

    meta = extract_js_assignment_json(resp.text, "_obj.d")
    if meta:
        return meta

    if any(flag in resp.text for flag in ("浏览器验证", "浏览器安全验证", "安全验证")) or '"code":419' in resp.text:
        print("      ⚠️ Browser verification expired; update COOKIE_STR/browser_verified.")

    return None


def normalize_download_item(item):
    if isinstance(item, str):
        url = item.strip()
        if not url:
            return None
        provider = detect_provider_from_url(url, detect_provider("磁力" if url.lower().startswith("magnet:") else ""))
        link_type = detect_resource_type(url, provider)
        return {
            "title": "Magnet Link" if link_type in ("MAGNET", "TORRENT") else url,
            "url": url,
            "code": extract_share_code(url),
            "provider": provider,
            "type": link_type,
            "tname": "",
        }

    if not isinstance(item, dict):
        return None

    url = str(item.get("url") or item.get("link") or item.get("magnet")
              or item.get("magnet_url") or item.get("torrent")
              or item.get("torrent_url") or item.get("download_url") or "").strip()
    if not url:
        return None

    provider_raw = item.get("tname") or item.get("type_name") or item.get("provider") or item.get("type") or ""
    provider = detect_provider_from_url(url, detect_provider(str(provider_raw)))
    link_type = detect_resource_type(url, provider)
    name = bounded_text(
        item.get("name") or item.get("title"),
        255,
        "Magnet Link" if link_type == "MAGNET" else "Torrent File" if link_type == "TORRENT" else url,
    )

    uploader = text_value(item.get("user") or item.get("uploader") or item.get("username"))
    return {
        "source_id": str(item.get("source_id") or item.get("sourceId") or item.get("id") or "").strip(),
        "source_ref": str(item.get("source_ref") or item.get("sourceRef") or "").strip(),
        "source_url": str(item.get("source_url") or item.get("sourceUrl") or "").strip(),
        "title": str(name).strip(),
        "url": url,
        "code": extract_share_code(url, item.get("p") or item.get("pwd") or item.get("code") or ""),
        "provider": provider,
        "type": link_type,
        "tname": str(provider_raw),
        "uploader": uploader,
    }

def normalize_compact_bt_section(section):
    """GYING downlist.list uses parallel m/t/u/k arrays, not url/name arrays.

    m is the actual BTIH for kind 0. The site's own UI links to
    /dbt/{u}/{hex} for torrent downloads; hex is refreshed by the upstream.
    Never turn a folder/zip item or an opaque encoded value into a magnet.
    """
    rows = section.get("list")
    if not isinstance(rows, dict) or not isinstance(rows.get("m"), list):
        raise RuntimeError("Unsupported GYING compact BT payload")
    hashes = rows["m"]
    required = ("t", "u", "k")
    if any(not isinstance(rows.get(key), list) or len(rows[key]) != len(hashes) for key in required):
        raise RuntimeError("Incomplete GYING compact BT arrays")
    result = []
    ticket = str(section.get("hex") or "").strip()
    for index, value in enumerate(hashes):
        if rows["k"][index] not in (0, "0"):
            continue
        info_hash = str(value or "").strip()
        source_id = str(rows["u"][index] or "").strip()
        if not _RE_HEX40.fullmatch(info_hash) or not _RE_ALNUM_ID.fullmatch(source_id):
            raise RuntimeError("Invalid GYING compact BT identity")
        common = {
            "source_id": source_id, "source_ref": source_id,
            "source_url": f"{BASE_URL}/bt/{source_id}",
            "title": bounded_text(rows["t"][index], 255, f"GYING BT {source_id}"),
            "code": "", "provider": "P2P", "tname": "BT", "uploader": "", "is_own": False,
        }
        # Keep magnet identity stable when display titles change.
        result.append({**common, "type": "MAGNET", "url": "magnet:?xt=urn:btih:" + info_hash.lower()})
        if ticket and _RE_BT_TICKET.fullmatch(ticket):
            result.append({**common, "type": "TORRENT", "url": f"{BASE_URL}/dbt/{source_id}/{ticket}"})
    return result


def normalize_download_section(section, target_user=None):
    if isinstance(section, list):
        resources = []
        for raw in section:
            item = normalize_download_item(raw)
            if not item:
                continue
            uploader = item.get("uploader") or ""
            if target_user and uploader and uploader != target_user:
                continue
            item["is_own"] = bool(target_user and uploader == target_user)
            resources.append(item)
        return resources

    if not isinstance(section, dict):
        return []

    if isinstance(section.get("list"), dict) and "m" in section["list"]:
        return normalize_compact_bt_section(section)

    # Some GYING responses expose P2P links directly as magnet/torrent arrays.
    # Do not treat a normal parallel `url` array as a direct scalar value: doing
    # so used to stringify the whole title array and caused MySQL name overflow.
    direct = []
    direct_keys = ("magnet", "magnet_url", "torrent", "torrent_url", "download_url")
    for key in direct_keys:
        value = section.get(key)
        values = value if isinstance(value, list) else [value] if isinstance(value, str) else []
        raw_names = section.get("title") or section.get("name")
        for index, raw in enumerate(values):
            label = list_get(raw_names, index, "") if isinstance(raw_names, list) else raw_names
            item = normalize_download_item({
                "url": raw,
                "title": label,
                "provider": "P2P",
                "type": "MAGNET" if str(raw).lower().startswith("magnet:") else "TORRENT",
            })
            if item:
                direct.append(item)
    if direct:
        return direct

    names = section.get("name", [])
    urls = section.get("url", [])
    passwords = section.get("p", section.get("pwd", []))
    users = section.get("user", [])
    ids = section.get("id", [])
    type_indexes = section.get("type", [])
    type_names = section.get("tname", [])

    # Parallel download payloads may occasionally expose a scalar URL alongside
    # list-valued metadata. A scalar URL is exactly one resource; iterating by
    # the longest metadata array previously duplicated that URL and stringified
    # the whole title list into every resource name.
    parallel_fields = (names, urls, passwords, users, ids, type_indexes)
    list_fields = [value for value in parallel_fields if isinstance(value, list)]
    count = max((len(value) for value in list_fields), default=0)
    if isinstance(urls, str):
        count = 1
    elif not isinstance(urls, list):
        count = 0
    resources = []

    for i in range(count):
        uploader = list_get(users, i) if isinstance(users, list) else text_value(users)
        # Only filter by owner when the API actually identifies the uploader.
        # P2P sections commonly omit it and must remain available.
        if target_user and uploader and uploader != target_user:
            continue

        url_value = list_get(urls, i) if isinstance(urls, list) else urls if i == 0 else ""
        url = str(url_value or "").strip()
        if not url or url in ("#", "暂无"):
            continue

        type_index = list_get(type_indexes, i) if isinstance(type_indexes, list) else type_indexes
        provider_raw = ""
        if isinstance(type_index, int) and isinstance(type_names, list):
            provider_raw = list_get(type_names, type_index)
        elif isinstance(type_index, str) and type_index.isdigit() and isinstance(type_names, list):
            provider_raw = list_get(type_names, int(type_index))
        if not provider_raw:
            provider_raw = (list_get(type_names, i) if isinstance(type_names, list) else text_value(type_names))                            or str(type_index or "")

        provider = detect_provider_from_url(url, detect_provider(provider_raw))
        link_type = detect_resource_type(url, provider)
        raw_name = list_get(names, i) if isinstance(names, list) else names
        name = bounded_text(
            raw_name,
            255,
            "Magnet Link" if link_type == "MAGNET" else "Torrent File" if link_type == "TORRENT" else url,
        )
        bt_id = bt_detail_id(url)
        source_id = str(list_get(ids, i) if isinstance(ids, list) else ids or "").strip()

        resources.append({
            "source_id": source_id,
            "source_ref": source_id,
            "source_url": f"{BASE_URL}/bt/{bt_id}" if bt_id else "",
            "title": name,
            "url": url,
            "code": extract_share_code(url, list_get(passwords, i) if isinstance(passwords, list) else passwords),
            "provider": provider,
            "type": link_type,
            "tname": provider_raw,
            "uploader": uploader,
            "is_own": bool(target_user and uploader == target_user),
        })

    return resources

def publish_pan_resource(type_code, mid, title, panurl, panpw="", login_visible=0):
    endpoint = f"{BASE_URL}/res/pan/add"
    payload = {
        "title": title,
        "panurl": panurl,
        "panpw": panpw or "",
        "is": str(int(login_visible)),
        "binds[0][dir]": type_code,
        "binds[0][id]": mid,
    }
    resp = site_post(
        endpoint,
        data=payload,
        headers={
            "Accept": "application/json, text/javascript, */*; q=0.01",
            "Referer": f"{BASE_URL}/{type_code}/{mid}",
            "X-Requested-With": "XMLHttpRequest",
        },
    )
    return parse_site_action_response(resp)

def update_pan_resource(source_id, title, panurl, panpw="", login_visible=0, type_code=None, mid=None,
                        account_page=None, expected_title=None, expected_url=None):
    # The ID is global across every bound movie. Recheck the exact account row immediately
    # before POST, even if the caller has already checked it before a long repair.
    if account_page is not None:
        if type(account_page) is not int or not 1 <= account_page <= 100:
            raise ValueError("Invalid account page")
        rows = [row for row in fetch_user_content_page(account_page)["resources"]
                if row["source_id"] == str(source_id)]
    else:
        rows = list_my_pan_resources(source_ids=[source_id], max_pages=100)
    if len(rows) != 1 or not source_id:
        raise ValueError("Cannot verify a unique owned resource")
    row = rows[0]
    if (row.get("bind_count") != 1 or not row.get("title")
            or (type_code and row["type_code"] != type_code) or (mid and row["mid"] != mid)
            or (expected_title is not None and row["title"] != expected_title)
            or (expected_url is not None and row["url"] != expected_url)):
        raise ValueError("Shared or changed GYING resource")
    endpoint = f"{BASE_URL}/res/pan/edit/{source_id}"
    referer = f"{BASE_URL}/{type_code}/{mid}" if type_code and mid else f"{BASE_URL}/user/content_list"
    payload = {
        "title": title,
        "panurl": panurl,
        "panpw": panpw or "",
        "is": str(int(login_visible)),
    }
    resp = site_post(
        endpoint,
        data=payload,
        headers={
            "Accept": "application/json, text/javascript, */*; q=0.01",
            "Referer": referer,
            "X-Requested-With": "XMLHttpRequest",
        },
    )
    return parse_site_action_response(resp)

def normalize_content_list_resources(resources):
    normalized = []
    for res in resources:
        r_url = (res.get("url") or "").strip()
        if not r_url:
            continue

        provider = detect_provider_from_url(r_url, detect_provider(res.get("tname", "")))
        normalized.append({
            "source_id": str(res.get("source_id") or res.get("id") or "").strip(),
            "source_ref": str(res.get("source_ref") or res.get("source_id") or "").strip(),
            "source_url": str(res.get("source_url") or res.get("sourceUrl") or "").strip(),
            "title": bounded_text(res.get("title"), 255, r_url),
            "url": r_url,
            "code": extract_share_code(r_url, res.get("code", "")),
            "provider": provider,
            "type": detect_resource_type(r_url, provider),
            "tname": res.get("tname", ""),
            "uploader": TARGET_USER,
            "is_own": True,
        })
    return normalized

def has_chinese_subtitle_label(item):
    text = " ".join(str(item.get(key) or "") for key in ("title", "subtitle", "subtitles"))
    if _RE_NO_CN_SUB.search(text):
        return False
    return bool(_RE_CN_SUB.search(text))


def select_p2p_versions(resources):
    """Keep at most one BT release each for 1080p and 4K; never infer unknown quality."""
    other = []
    groups = {}
    for item in resources:
        if item.get("type") not in ("MAGNET", "TORRENT") or item.get("provider") != "P2P":
            other.append(item)
            continue
        text = " ".join(str(item.get(key) or "") for key in ("quality", "resolution", "title"))
        if _RE_QUALITY_4K.search(text):
            quality = "4K"
        elif _RE_QUALITY_1080P.search(text):
            quality = "1080P"
        else:
            continue
        identity = str(item.get("source_ref") or item.get("source_id") or item.get("title") or item.get("url"))
        group = groups.setdefault((quality, identity), {})
        if item["type"] not in group:
            has_cn_sub = has_chinese_subtitle_label(item)
            group[item["type"]] = {
                **item,
                "quality": quality,
                "collection_slot": quality,
                "chinese_subtitles": has_cn_sub,
                "subtitle": "中文字幕（来源标注）" if has_cn_sub else "",
            }
    selected = []
    for quality in ("1080P", "4K"):
        candidates = [group for (q, _), group in groups.items() if q == quality]
        if candidates:
            # Explicit Chinese subtitles outrank a more complete but unsubtitled release.
            best = max(candidates, key=lambda group: (any(r["chinese_subtitles"] for r in group.values()),
                                                      len(group), "MAGNET" in group))
            selected.extend(best[kind] for kind in ("MAGNET", "TORRENT") if kind in best)
    # Do not archive a batch consisting entirely of uncertain/non-Chinese subtitles.
    if not any(item["chinese_subtitles"] for item in selected):
        return other
    return other + selected


def fetch_download_resources(type_code, mid, fallback_resources, target_user=None, strict=False):
    resolved_target_user = TARGET_USER if target_user is None else target_user
    url = f"{BASE_URL}/res/downurl/{type_code}/{mid}"
    headers = {
        "Accept": "application/json, text/javascript, */*; q=0.01",
        "Referer": f"{BASE_URL}/{type_code}/{mid}",
        "X-Requested-With": "XMLHttpRequest",
    }

    def read_tab(tab):
        try:
            response = site_get(f"{url}?tab={tab}", timeout=10, headers=headers)
        except Exception as error:
            raise RuntimeError("GYING resource request failed") from error
        if response.status_code != 200:
            raise RuntimeError(f"GYING resource HTTP {response.status_code}")
        try:
            payload = response.json()
        except ValueError as error:
            raise RuntimeError("GYING resource response was not JSON") from error
        if not isinstance(payload, dict) or str(payload.get("code", 200)) != "200":
            raise RuntimeError("GYING resource payload rejected or missing resource sections")
        return payload

    try:
        data = read_tab("pan")
        # Older sites may return combined sections. Current pages load BT separately.
        bt_keys = ("downlist", "magnetlist", "btlist", "p2plist", "torrentlist", "magnet",
                   "magnet_url", "torrent", "torrent_url", "download_url")
        if not any(key in data for key in bt_keys):
            if "panlist" not in data or not isinstance(data["panlist"], (dict, list)):
                raise RuntimeError("GYING resource payload rejected or missing resource sections")
            if "code" in data:
                try:
                    bt = read_tab("bt")
                    if not any(key in bt for key in bt_keys):
                        raise RuntimeError("GYING BT resource sections missing")
                    data = {**data, **{key: bt[key] for key in bt_keys if key in bt}}
                except RuntimeError:
                    if strict:
                        raise
    except RuntimeError:
        if strict:
            raise
        return normalize_content_list_resources(fallback_resources)

    resources = []
    for key in ("panlist", "downlist", "magnetlist", "btlist", "p2plist", "torrentlist"):
        resources.extend(normalize_download_section(data.get(key), resolved_target_user))
    for key in ("magnet", "magnet_url", "torrent", "torrent_url", "download_url"):
        value = data.get(key)
        if isinstance(value, (str, list, dict)):
            resources.extend(normalize_download_section(value, resolved_target_user))

    fallback = normalize_content_list_resources(fallback_resources)
    expanded = expand_bt_resources(resources or fallback, f"{BASE_URL}/{type_code}/{mid}", strict=strict)
    for resource in expanded:
        resource.setdefault("source_url", f"{BASE_URL}/{type_code}/{mid}")
        resource.setdefault("source_ref", resource.get("source_id") or "")
    return select_p2p_versions(expanded)

def torrent_info_hash(content):
    """Validate bounded bencode and hash the original info bytes, never the video data."""
    if not content or len(content) > 2 * 1024 * 1024:
        raise RuntimeError("Torrent metadata exceeds the allowed size")
    info_span = None
    def parse(pos, depth):
        nonlocal info_span
        if depth > 48 or pos >= len(content):
            raise RuntimeError("Invalid torrent structure")
        token = content[pos:pos + 1]
        if token in (b'd', b'l'):
            value = {} if token == b'd' else []
            pos += 1
            while pos < len(content) and content[pos:pos + 1] != b'e':
                if token == b'd':
                    key, pos = parse(pos, depth + 1)
                    if not isinstance(key, bytes) or key in value:
                        raise RuntimeError("Invalid torrent dictionary")
                    start = pos
                    item, pos = parse(pos, depth + 1)
                    value[key] = item
                    if depth == 0 and key == b'info': info_span = (start, pos)
                else:
                    item, pos = parse(pos, depth + 1); value.append(item)
            if pos >= len(content): raise RuntimeError("Truncated torrent")
            return value, pos + 1
        if token == b'i':
            end = content.find(b'e', pos + 1)
            digits = content[pos + 1:end]
            if end < 0 or not _RE_BENCODE_INT.fullmatch(digits):
                raise RuntimeError("Invalid torrent integer")
            return int(digits), end + 1
        colon = content.find(b':', pos, min(pos + 12, len(content)))
        if colon < 0 or not _RE_BENCODE_LEN.fullmatch(content[pos:colon]):
            raise RuntimeError("Invalid torrent string")
        end = colon + 1 + int(content[pos:colon])
        if end > len(content): raise RuntimeError("Truncated torrent string")
        return content[colon + 1:end], end
    try:
        decoded, end = parse(0, 0)
        info = decoded.get(b'info') if isinstance(decoded, dict) else None
        # GYING may append one text line ending to an otherwise complete torrent.
        # Accept only that suffix; never allow arbitrary bytes after the dictionary.
        if content[end:] not in (b'', b'\n', b'\r\n') or not info_span or not isinstance(info, dict):
            raise RuntimeError("Torrent info dictionary missing")
        pieces = info.get(b'pieces')
        if not isinstance(pieces, bytes) or not pieces or len(pieces) % 20:
            raise RuntimeError("Torrent v1 pieces missing")
        return hashlib.sha1(content[info_span[0]:info_span[1]]).hexdigest()
    except (IndexError, ValueError, TypeError) as error:
        raise RuntimeError("Invalid torrent metadata") from error


def fetch_torrent_file(type_code, mid, source_ref):
    rows = fetch_download_resources(type_code, mid, [], target_user="", strict=True)
    matches = [row for row in rows if row.get("source_ref") == source_ref]
    torrent = next((row for row in matches if row.get("type") == "TORRENT"), None)
    magnet = next((row for row in matches if row.get("type") == "MAGNET"), None)
    if not torrent or not magnet:
        raise RuntimeError("Selected torrent is no longer available")
    url = torrent["url"]
    parsed = urlparse(url)
    if parsed.scheme != 'https' or parsed.netloc != urlparse(BASE_URL).netloc or not parsed.path.startswith('/dbt/' + source_ref + '/'):
        raise RuntimeError("Torrent download endpoint is not allowed")
    expected = parse_qs(urlparse(magnet['url']).query).get('xt', [''])[0].removeprefix('urn:btih:').lower()
    if not _RE_HEX40_LOWER.fullmatch(expected): raise RuntimeError("Torrent magnet identity missing")
    response = site_get(url, timeout=15, stream=True, allow_redirects=False,
                        max_response_bytes=2 * 1024 * 1024)
    try:
        if response.status_code != 200: raise RuntimeError("Torrent download failed")
        # site_get has already bounded this cached body before authentication probes.
        content = response.content
    finally:
        response.close()
    actual = torrent_info_hash(content)
    if actual != expected: raise RuntimeError("Torrent does not match the selected magnet")
    # Preserve the original info bytes but upload a strictly terminated bencode file.
    content = content.rstrip(b'\r\n')
    return {"sourceRef": source_ref, "infoHash": actual, "size": len(content),
            "sha256": hashlib.sha256(content).hexdigest(), "dataBase64": base64.b64encode(content).decode('ascii')}


def is_account_torrent_download(url):
    try:
        parsed = urlparse(str(url or "").strip())
        path = unquote(parsed.path).lower()
        return parsed.scheme.lower() in ("http", "https") and (path == "/dbt" or path.startswith("/dbt/"))
    except ValueError:
        return False


def export_download_resources(resources):
    """Expose magnets and public links; account-only torrent URLs stay inside the fetcher."""
    def version_key(item):
        return (item.get("source_ref") or item.get("source_id"), item.get("quality") or item.get("collection_slot"))
    torrents = {version_key(item): item for item in resources
                if item.get("type") == "TORRENT" and item.get("provider") == "P2P"
                and is_account_torrent_download(item.get("url"))}
    result = []
    for item in resources:
        if is_account_torrent_download(item.get("url")):
            continue
        exported = dict(item)
        ref = item.get("source_ref") or item.get("source_id")
        if (item.get("type") == "MAGNET" and item.get("provider") == "P2P"
                and ref and _RE_ALNUM_ID.fullmatch(str(ref)) and version_key(item) in torrents):
            exported["archive_torrent"] = True
            # The same BT release may label subtitles only on its torrent entry.
            if has_chinese_subtitle_label(torrents[version_key(item)]):
                exported["chinese_subtitles"] = True
                exported["subtitle"] = "中文字幕（来源标注）"
        result.append(exported)
    return result


def fetch_movie_resource_snapshot(type_code, mid, strict_resources=False):
    metadata = fetch_movie_metadata(type_code, mid) or {}
    resources = export_download_resources(fetch_download_resources(type_code, mid, [], target_user="", strict=strict_resources))
    # Ownership comes from this movie's detail resources. Do not scan the account's
    # content list here: it makes every detail/publish check proportional to account size.
    # The site also rejects duplicate submissions at the publish endpoint.
    for resource in resources:
        resource["is_own"] = bool(TARGET_USER and resource.get("uploader") == TARGET_USER)
    title = metadata.get("title") or metadata.get("name") or metadata.get("ename")
    series_name, season = parse_season(title, type_code)
    return {
        "typeCode": type_code,
        "mid": mid,
        "title": title,
        "titleEn": metadata.get("name") or metadata.get("ename"),
        "year": metadata.get("year"),
        "aliases": metadata.get("aliases") or metadata.get("aka"),
        "directors": metadata.get("daoyan") or [],
        "actors": metadata.get("zhuyan") or [],
        "genres": metadata.get("leixing") or [],
        "regions": metadata.get("diqu") or [],
        "seriesName": series_name,
        "season": season,
        "resources": resources,
        "ownResources": [item for item in resources if item.get("is_own")],
    }
def fetch_user_content_page(page=1):
    url = f"{BASE_URL}/res/user/content_list?page={page}"
    resp = site_get(
        url,
        timeout=15,
        headers={
            "Accept": "application/json, text/javascript, */*; q=0.01",
            "Referer": f"{BASE_URL}/user/content_list",
            "X-Requested-With": "XMLHttpRequest",
        },
    )
    if resp.status_code != 200:
        raise RuntimeError(f"Gying user content HTTP {resp.status_code}")
    try:
        data = resp.json()
    except ValueError as error:
        raise RuntimeError("Gying user content returned non-JSON response") from error

    inlist = data.get("inlist") or {}
    titles = inlist.get("title") or []
    passwords = inlist.get("p") or inlist.get("pwd") or []
    visibilities = inlist.get("is") or []
    resources = []
    for index in range(len(titles)):
        raw_provider = str(list_get(inlist.get("tname") or [], index))
        resource_url = str(list_get(inlist.get("url") or [], index)).strip()
        if not resource_url:
            continue
        provider = detect_provider(raw_provider)
        count = list_get(inlist.get("bindcount"), index, None)
        resources.append({
            "bind_count": count if type(count) is int and count >= 0 else None,
            "account_page": page,
            "source_id": str(list_get(inlist.get("id") or [], index)).strip(),
            "mid": str(list_get(inlist.get("id2") or [], index)).strip(),
            "type_code": str(list_get(inlist.get("dir") or [], index)).strip(),
            "title": str(list_get(titles, index)).strip(),
            "movie_title": str(list_get(inlist.get("atitle") or [], index)).strip(),
            "url": resource_url,
            "code": extract_share_code(resource_url, list_get(passwords, index)),
            "login_visible": 1 if str(list_get(visibilities, index)).strip() == "1" else 0,
            "provider": provider,
            "type": detect_resource_type(resource_url, provider),
            "tname": raw_provider,
            "uploader": TARGET_USER,
            "is_own": True,
        })
    return {"resources": resources, "page": data.get("page") or {}}

def list_my_pan_resources(limit=200, max_pages=50, source_ids=None, type_code=None, mid=None):
    safe_limit = min(max(int(limit), 1), 1000)
    target_ids = {str(value).strip() for value in (source_ids or []) if str(value).strip()}
    resources = []
    for page in range(1, max_pages + 1):
        result = fetch_user_content_page(page)
        page_resources = result["resources"]
        matching = page_resources
        if type_code or mid:
            matching = [item for item in matching
                        if (not type_code or item.get("type_code") == type_code)
                        and (not mid or item.get("mid") == mid)]
        if target_ids:
            resources.extend(item for item in matching if item.get("source_id") in target_ids)
        else:
            resources.extend(matching)
        found_ids = {item.get("source_id") for item in resources}
        if (target_ids and target_ids.issubset(found_ids)) or len(resources) >= safe_limit or not page_resources:
            break
        page_info = result.get("page") or {}
        current = int(page_info.get("curr") or page)
        pages = int(page_info.get("pages") or current)
        if current >= pages:
            break
    return resources[:safe_limit]

def fetch_recent_movies(limit=30):
    safe_limit = min(max(int(limit), 1), 100)
    resp = site_get(BASE_URL + "/", timeout=15)
    if resp.status_code != 200:
        raise RuntimeError(f"Gying home page HTTP {resp.status_code}")
    marker = "_obj.inlist="
    start = resp.text.find(marker)
    end = resp.text.find(";_obj.footer", start + len(marker))
    if start < 0 or end < 0:
        return []
    groups = json.loads(resp.text[start + len(marker):end])
    items = []
    seen = set()
    for group in groups if isinstance(groups, list) else []:
        type_code = str(group.get("ty") or "").lower()
        if type_code not in ("mv", "tv", "ac"):
            continue
        titles = group.get("t") or []
        ids = group.get("i") or []
        attributes = group.get("a") or []
        qualities = group.get("q") or []
        for index, mid in enumerate(ids):
            key = f"{type_code}:{mid}"
            if key in seen:
                continue
            seen.add(key)
            raw_attributes = list_get(attributes, index)
            year = list_get(raw_attributes, 0) if isinstance(raw_attributes, list) else None
            items.append({
                "typeCode": type_code,
                "mid": str(mid),
                "title": html_lib.unescape(str(list_get(titles, index))).strip(),
                "year": year if isinstance(year, int) and year > 1800 else None,
                "qualities": list_get(qualities, index) if isinstance(list_get(qualities, index), list) else [],
                "detailUrl": f"{BASE_URL}/{type_code}/{mid}",
            })
            if len(items) >= safe_limit:
                return items
    return items

def split_search_people(value):
    values = value if isinstance(value, list) else [value]
    people = []
    for raw in values:
        if not raw:
            continue
        for name in _RE_PEOPLE_SPLIT.split(str(raw)):
            normalized = html_lib.unescape(name).strip()
            if normalized and normalized not in people:
                people.append(normalized)
    return people


def search_year(value):
    try:
        year = int(value)
        return year if year > 1800 else None
    except (TypeError, ValueError):
        return None


def normalize_search_items(payload, type_code=None, limit=30):
    section = payload.get("l") if isinstance(payload, dict) else None
    if not isinstance(section, dict):
        return []

    fields = ("title", "name", "ename", "year", "d", "i", "daoyan", "zhuyan", "info")
    count = max((len(section.get(field) or []) for field in fields
                 if isinstance(section.get(field), list)), default=0)
    items = []
    for index in range(count):
        candidate_type = str(list_get(section.get("d") or [], index)).strip().lower()
        mid = str(list_get(section.get("i") or [], index)).strip()
        title = html_lib.unescape(str(list_get(section.get("title") or [], index))).strip()
        if candidate_type not in ("mv", "tv", "ac") or not mid or not title:
            continue
        if type_code and candidate_type != type_code:
            continue

        title_en = html_lib.unescape(
            str(list_get(section.get("name") or [], index))).strip()
        aliases = html_lib.unescape(
            str(list_get(section.get("ename") or [], index))).strip()
        series_name, season = parse_season(title, candidate_type)
        items.append({
            "typeCode": candidate_type,
            "mid": mid,
            "title": title,
            "titleEn": title_en,
            "aliases": aliases,
            "year": search_year(list_get(section.get("year") or [], index, None)),
            "directors": split_search_people(
                list_get(section.get("daoyan") or [], index, "")),
            "actors": split_search_people(
                list_get(section.get("zhuyan") or [], index, "")),
            "info": html_lib.unescape(
                str(list_get(section.get("info") or [], index))).strip(),
            "seriesName": series_name,
            "season": season,
            "detailUrl": f"{BASE_URL}/{candidate_type}/{mid}",
        })
        if len(items) >= limit:
            break
    return items


def gying_search_type(type_code=None):
    """Translate local type codes to the site's search category values."""
    return {"mv": 1, "tv": 2, "ac": 3}.get(str(type_code or "").strip().lower(), 0)


def normalize_search_mode(mode=3):
    try:
        return min(max(int(mode), 1), 3)
    except (TypeError, ValueError):
        return 3


def search_movies(query, type_code=None, limit=30, mode=3):
    safe_query = str(query or "").strip()
    if not safe_query:
        raise ValueError("search query is required")
    if type_code and type_code not in ("mv", "tv", "ac"):
        raise ValueError("invalid search type")
    safe_limit = min(max(int(limit), 1), 100)
    resp = site_get(
        f"{BASE_URL}/search",
        params={
            "q": safe_query,
            "type": gying_search_type(type_code),
            "mode": normalize_search_mode(mode),
        },
        timeout=20,
        headers={"Referer": f"{BASE_URL}/"},
    )
    if resp.status_code != 200:
        raise RuntimeError(f"Gying search HTTP {resp.status_code}")

    payload = None
    try:
        data = resp.json()
        if isinstance(data, dict):
            payload = data.get("search") or data
    except ValueError:
        payload = extract_js_assignment_json(resp.text, "_obj.search")
    if not isinstance(payload, dict):
        raise RuntimeError("Gying search response did not contain _obj.search")
    return normalize_search_items(payload, type_code, safe_limit)


def normalize_catalog_items(type_code, payload):
    section = payload.get("inlist") or payload.get("list") or payload.get("items") or payload.get("data") or []
    if isinstance(section, dict) and isinstance(section.get("items"), list):
        section = section.get("items")
    items = []
    if isinstance(section, list):
        for raw in section:
            if not isinstance(raw, dict):
                continue
            mid = raw.get("mid") or raw.get("id") or raw.get("i") or raw.get("id2")
            title = raw.get("title") or raw.get("name") or raw.get("t") or raw.get("atitle")
            if not mid or not title:
                continue
            series_name, season = parse_season(html_lib.unescape(str(title)).strip(), type_code)
            items.append({
                "typeCode": type_code, "mid": str(mid), "title": html_lib.unescape(str(title)).strip(),
                "year": raw.get("year"), "score": raw.get("score") or raw.get("s"),
                "qualities": raw.get("qualities") or raw.get("q") or [],
                "seriesName": series_name, "season": season,
                "detailUrl": f"{BASE_URL}/{type_code}/{mid}",
            })
        return items
    if not isinstance(section, dict):
        return []
    titles = section.get("title") or section.get("t") or section.get("atitle") or section.get("name") or []
    ids = section.get("id2") or section.get("mid") or section.get("i") or section.get("id") or []
    years = section.get("year") or section.get("y") or []
    scores = section.get("score") or section.get("s") or []
    qualities = section.get("q") or section.get("quality") or []
    attributes = section.get("a") or []
    for index in range(max(len(titles), len(ids))):
        mid = list_get(ids, index)
        title = html_lib.unescape(str(list_get(titles, index))).strip()
        if not mid or not title:
            continue
        raw_attributes = list_get(attributes, index)
        year = list_get(years, index, None)
        if year is None and isinstance(raw_attributes, list):
            year = list_get(raw_attributes, 0, None)
        series_name, season = parse_season(title, type_code)
        items.append({
            "typeCode": type_code, "mid": str(mid), "title": title,
            "year": year if isinstance(year, int) and year > 1800 else None,
            "score": list_get(scores, index, None),
            "qualities": list_get(qualities, index) if isinstance(list_get(qualities, index), list) else [],
            "seriesName": series_name, "season": season,
            "detailUrl": f"{BASE_URL}/{type_code}/{mid}",
        })
    return items


def fetch_catalog_movies(type_code, sort="score", page=1, limit=30):
    if type_code not in ("mv", "tv", "ac"):
        raise ValueError("invalid catalog type")
    safe_sort = sort if sort in ("score", "time", "hits", "cscore") else "score"
    safe_page = min(max(int(page), 1), 500)
    safe_limit = min(max(int(limit), 1), 100)
    if not _SITE_SESSION_WARMED:
        warmup = site_get(f"{BASE_URL}/{type_code}", timeout=15)
        warmup.close()
    resp = site_get(
        f"{BASE_URL}/res/{type_code}?sort={safe_sort}&page={safe_page}",
        timeout=20,
        headers={
            "Accept": "application/json, text/javascript, */*; q=0.01",
            "Referer": f"{BASE_URL}/{type_code}",
            "X-Requested-With": "XMLHttpRequest",
        },
    )
    try:
        if resp.status_code != 200:
            raise RuntimeError(f"Gying catalog HTTP {resp.status_code}")
        payload = resp.json()
        if payload.get("code") == 419:
            raise RuntimeError(payload.get("msg") or "Gying browser verification expired")
        return normalize_catalog_items(type_code, payload)[:safe_limit]
    finally:
        resp.close()


def parse_weekly_popular(type_code, html, limit=5):
    if type_code not in ("mv", "tv", "ac"):
        raise ValueError("invalid weekly chart type")
    def embedded(name):
        match = re.search(r"_obj\." + name + r"\s*=\s*", html)
        if not match:
            raise RuntimeError("Weekly chart payload missing")
        return _JSON_DECODER.raw_decode(html, match.end())[0]
    section = embedded("inlist")
    hits = embedded("hits")
    if not isinstance(section, dict) or section.get("ty") != type_code or hits.get("by") != "week":
        raise RuntimeError("Weekly chart scope mismatch")
    items = normalize_catalog_items(type_code, {"inlist": section})
    if not items:
        raise RuntimeError("Weekly chart contains no usable entries")
    return items[:min(max(int(limit), 1), 20)]


def fetch_weekly_popular(type_code, limit=5):
    if type_code not in ("mv", "tv", "ac"):
        raise ValueError("invalid weekly chart type")
    response = site_get(f"{BASE_URL}/hits/{type_code}/week", timeout=20)
    if response.status_code != 200:
        raise RuntimeError(f"Weekly chart HTTP {response.status_code}")
    return parse_weekly_popular(type_code, response.text, limit)


def find_series_seasons(type_code, mid, max_pages=20):
    """Exact normalized family only; search first so old series need not be in top charts."""
    anchor = fetch_movie_metadata(type_code, mid) or {}
    anchor_title = anchor.get("title") or anchor.get("name") or anchor.get("ename") or mid
    base_title, anchor_season = parse_season(anchor_title, type_code)
    normalize = lambda value: _RE_SERIES_NORM.sub("", value or "").lower()
    expected = normalize(base_title or anchor_title)
    found = {}

    def collect(rows):
        for row in rows:
            row_type = row.get("typeCode") or type_code
            family, number = parse_season(row.get("title"), row_type)
            if normalize(row.get("seriesName") or family) != expected or not number:
                continue
            found[(row_type, str(row.get("mid")))] = dict(row, seriesName=family, season=number)

    collect(search_movies(base_title or anchor_title, type_code=type_code, mode=3, limit=100))
    # Do not scan dozens of score-chart pages here: that exceeded the backend's
    # read timeout and incorrectly turned a healthy source into a circuit-breaker outage.
    found.setdefault((type_code, str(mid)), {
        "typeCode": type_code, "mid": mid, "title": anchor_title,
        "year": anchor.get("year"), "seriesName": base_title, "season": anchor_season,
        "detailUrl": f"{BASE_URL}/{type_code}/{mid}",
    })
    return sorted(found.values(), key=lambda row: (row.get("season") or 0, str(row.get("mid"))))

def repair_movie_poster(db, type_code, mid, target_movie_id):
    poster_url = upload_image_by_pattern(type_code, mid)
    if not poster_url:
        return {"movieId": target_movie_id, "typeCode": type_code, "mid": mid, "status": "FAILED"}
    with db.cursor() as cursor:
        cursor.execute(
            "UPDATE movie_metadata SET poster_url=%s, updated_at=NOW() WHERE id=%s",
            (poster_url, target_movie_id),
        )
        updated = cursor.rowcount
    db.commit()
    return {
        "movieId": target_movie_id, "typeCode": type_code, "mid": mid,
        "posterUrl": poster_url, "status": "UPDATED" if updated else "NOT_FOUND",
    }


def save_source_identity(db, movie_id, source, source_type, external_id, season=0,
                         confidence=100, match_method="SOURCE_ID", match_status="CONFIRMED", evidence=None):
    # Installment ordinal is metadata; film source identities always use season zero.
    if (source.upper(), source_type.lower()) in {("GYING", "mv"), ("TMDB", "movie")}:
        season = 0
    try:
        with db.cursor() as cursor:
            # Intentionally use the column's current comparison, then compare exact values.
            # This also fails closed before the case-sensitive migration has been applied.
            cursor.execute(
                "SELECT movie_id, external_id FROM movie_source_identity "
                "WHERE source=%s AND source_type=%s AND external_id=%s AND season=%s FOR UPDATE",
                (source, source_type, str(external_id), int(season or 0)),
            )
            existing = cursor.fetchone()
            if existing and (existing["external_id"] != str(external_id) or existing["movie_id"] != movie_id):
                raise ValueError("Source identity collision requires review")
            cursor.execute(
                """
                INSERT INTO movie_source_identity (
                    movie_id, source, source_type, external_id, season, confidence,
                    match_method, match_status, evidence_json, created_at, updated_at
                ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, NOW(), NOW())
                ON DUPLICATE KEY UPDATE movie_id=VALUES(movie_id), confidence=VALUES(confidence),
                    match_method=VALUES(match_method), match_status=VALUES(match_status),
                    evidence_json=VALUES(evidence_json), updated_at=NOW()
                """,
                (movie_id, source, source_type, str(external_id), int(season or 0), confidence,
                 match_method, match_status, json.dumps(evidence or {}, ensure_ascii=False)),
            )
    except pymysql.MySQLError as error:
        if error.args and error.args[0] == 1146:
            print("   ⚠️ movie_source_identity migration has not been applied yet")
            return
        raise


def preserve_existing_resource_source(source):
    value = str(source or "").strip()
    return value or "GYING"


def ingest_movie(db, type_code, mid, upload_poster=True, target_movie_id=None, include_resources=True, fallback_resources=None):
    movie_id = str(target_movie_id or mid).strip()
    if not movie_id:
        raise ValueError("target movie id is required")
    meta = None
    for attempt in range(3):
        meta = fetch_movie_metadata(type_code, mid)
        if meta:
            break
        reset_site_session()
        if attempt < 2:
            time.sleep(1)
    if not meta:
        raise RuntimeError(f"No metadata found for {type_code}/{mid}")

    title = meta.get("title") or meta.get("name") or meta.get("ename")
    series_name, season = parse_season(title, type_code)
    poster_url = upload_image_by_pattern(type_code, mid) if upload_poster else None
    pf = meta.get("pf") or {}
    db_score = (pf.get("db") or {}).get("s") or 0
    im_score = (pf.get("im") or {}).get("s") or 0

    sql_movie = """
        INSERT INTO movie_metadata (
            id, title_cn, title_en, year, runtime, directors, actors, genres,
            regions, languages, release_dates, aliases, poster_url,
            douban_score, imdb_score, summary, category, series_name, season,
            status, resource_status, created_at, updated_at
        ) VALUES (
            %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s,
            %s, %s, %s, %s, %s, %s, 'ACTIVE', 'UNKNOWN', NOW(), NOW()
        )
        ON DUPLICATE KEY UPDATE
            title_cn=VALUES(title_cn), title_en=VALUES(title_en), year=VALUES(year),
            runtime=VALUES(runtime), directors=VALUES(directors), actors=VALUES(actors),
            genres=VALUES(genres), regions=VALUES(regions), languages=VALUES(languages),
            release_dates=VALUES(release_dates), aliases=VALUES(aliases),
            poster_url=COALESCE(VALUES(poster_url), poster_url),
            douban_score=VALUES(douban_score), imdb_score=VALUES(imdb_score),
            summary=VALUES(summary), category=VALUES(category),
            series_name=COALESCE(VALUES(series_name), series_name), season=COALESCE(VALUES(season), season),
            status='ACTIVE', deleted_at=NULL, updated_at=NOW()
    """
    values = (
        movie_id,
        title,
        meta.get("name") or meta.get("ename"),
        meta.get("year"),
        meta.get("times"),
        json.dumps(meta.get("daoyan", []), ensure_ascii=False),
        json.dumps(meta.get("zhuyan", []), ensure_ascii=False),
        json.dumps(meta.get("leixing", []), ensure_ascii=False),
        json.dumps(meta.get("diqu", []), ensure_ascii=False),
        json.dumps(meta.get("yuyan", []), ensure_ascii=False),
        meta.get("stime"),
        meta.get("aliases") or meta.get("aka"),
        poster_url,
        db_score,
        im_score,
        meta.get("introduce") or meta.get("summary"),
        type_code,
        series_name,
        season,
    )
    resources = export_download_resources(fetch_download_resources(type_code, mid, fallback_resources or [])) if include_resources else []
    inserted = 0
    updated = 0

    try:
        with db.cursor() as cursor:
            cursor.execute("SELECT id, status, deleted_at FROM movie_metadata WHERE id=%s FOR UPDATE", (movie_id,))
            existing = cursor.fetchone()
            if existing and (existing["id"] != movie_id or existing.get("deleted_at") is not None
                             or existing.get("status") == "DELETED"):
                raise ValueError("Local movie identity collision or deleted movie requires review")
            cursor.execute(sql_movie, values)
            eligible_resources = []
            for resource in resources:
                resource_url = (resource.get("url") or "").strip()
                if not resource_url or not should_ingest_resource(resource):
                    continue
                eligible_resources.append((resource, resource_url))
            existing_links = {}
            if eligible_resources:
                cursor.execute(
                    "SELECT id, url, source FROM resource_link WHERE movie_id=%s",
                    (movie_id,),
                )
                for row in cursor.fetchall() or []:
                    row_url = row.get("url")
                    if row_url and row_url not in existing_links:
                        existing_links[row_url] = row
            source_page_url = f"{BASE_URL}/{type_code}/{mid}"
            for resource, resource_url in eligible_resources:
                provider = detect_provider_from_url(
                    resource_url, resource.get("provider") or detect_provider(resource.get("tname", "")))
                link_type = resource.get("type") or detect_resource_type(resource_url, provider)
                source_id = resource.get("source_id") or None
                existing_link = existing_links.get(resource_url)
                if existing_link:
                    cursor.execute(
                        """
                        UPDATE resource_link
                        SET name=%s, type=%s, provider=%s, code=%s, audit_status=1,
                            status='ACTIVE', link_status='NORMAL', source=%s,
                            source_ref=%s, source_url=%s, auto_collected=1,
                            deleted_at=NULL, updated_at=NOW()
                        WHERE id=%s
                        """,
                        (
                            bounded_text(resource.get("title"), 255, resource_url),
                            link_type,
                            provider,
                            resource.get("code") or "",
                            preserve_existing_resource_source(existing_link.get("source")),
                            source_id,
                            source_page_url,
                            existing_link["id"],
                        ),
                    )
                    updated += 1
                else:
                    cursor.execute(
                        """
                        INSERT INTO resource_link (
                            movie_id, name, type, provider, url, code, uploader_id,
                            audit_status, status, link_status, report_count, source,
                            source_ref, source_url, auto_collected, created_at, updated_at
                        ) VALUES (
                            %s, %s, %s, %s, %s, %s, 1, 1, 'ACTIVE', 'NORMAL', 0,
                            'GYING', %s, %s, 1, NOW(), NOW()
                        )
                        """,
                        (
                            movie_id,
                            bounded_text(resource.get("title"), 255, resource_url),
                            link_type,
                            provider,
                            resource_url,
                            resource.get("code") or "",
                            source_id,
                            source_page_url,
                        ),
                    )
                    if getattr(cursor, "lastrowid", None):
                        existing_links[resource_url] = {"id": cursor.lastrowid, "source": "GYING"}
                    inserted += 1
            cursor.execute(
                "UPDATE movie_metadata SET resource_status=%s, updated_at=NOW() WHERE id=%s",
                ("AVAILABLE" if resources else "TRAILER", movie_id),
            )
        save_source_identity(
            db, movie_id, "GYING", type_code, mid, season,
            evidence={"title": title, "year": meta.get("year"), "seriesName": series_name},
        )
        db.commit()
    except Exception:
        db.rollback()
        raise

    return {
        "movieId": movie_id,
        "siteMovieId": mid,
        "typeCode": type_code,
        "title": title,
        "resourcesFound": len(resources),
        "resourcesInserted": inserted,
        "resourcesUpdated": updated,
        "posterStored": bool(poster_url),
        "posterUrl": poster_url,
    }

def find_pan_resource(type_code, mid, panurl):
    resources = fetch_download_resources(type_code, mid, [])
    return next((item for item in resources if item.get("url") == panurl), None)

def mark_resource_published(db, resource_id, source_id, type_code, mid):
    if not resource_id:
        return
    with db.cursor() as cursor:
        cursor.execute(
            """
            UPDATE resource_link
            SET source='GYING_PUBLISHED', source_ref=%s, source_url=%s, updated_at=NOW()
            WHERE id=%s
            """,
            (source_id, f"{BASE_URL}/{type_code}/{mid}", resource_id),
        )
    db.commit()

class BoundedThreadingHTTPServer(ThreadingHTTPServer):
    daemon_threads = False
    request_queue_size = 32
    _slots = threading.BoundedSemaphore(32)

    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.activity = ActivityMonitor(enabled=os.getenv("GYING_ACTIVITY_ENABLED", "false").lower() == "true")

    def process_request(self, request, client_address):
        if not self._slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self._slots.release()
            raise

    def process_request_thread(self, request, client_address):
        self.activity.connection_open()
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.activity.connection_close()
            self._slots.release()


def serve_source(server):
    stopped = threading.Event()
    previous = {}

    def stop(signum, frame):
        stopped.set()

    server.timeout = 0.5
    for signum in (signal.SIGTERM, signal.SIGINT):
        previous[signum] = signal.signal(signum, stop)
    try:
        server.activity.poll("start")
        while not stopped.is_set():
            server.handle_request()
            server.activity.poll()
    finally:
        # Stop accepting requests, then wait for existing handlers to finish.
        server.server_close()
        close_runtime_resources()
        server.activity.close()
        for signum, handler in previous.items():
            signal.signal(signum, handler)


class GyingSourceApiHandler(BaseHTTPRequestHandler):
    server_version = "GyingSource/1.0"
    protocol_version = "HTTP/1.1"

    def handle_one_request(self):
        self._activity_token = None
        self._activity_status = 0
        self._activity_outcome = "complete"
        outcome = "complete"
        try:
            super().handle_one_request()
        except (ConnectionError, TimeoutError):
            outcome = "aborted"
            raise
        except BaseException:
            outcome = "error"
            raise
        finally:
            self.server.activity.finish(self._activity_token, self._activity_status,
                                        self._activity_outcome if outcome == "complete" else outcome)

    def parse_request(self):
        parsed = super().parse_request()
        if self.server.activity.enabled:
            route = "other"
            if parsed and self.command == "GET":
                path = urlparse(self.path).path.rstrip("/") or "/"
                if path in ("/health", "/recent", "/weekly-popular", "/catalog", "/search", "/series", "/my-resources", "/account"):
                    route = path[1:]
                else:
                    for pattern, label in ((_RE_ROUTE_RESOURCES, "resources"), (_RE_ROUTE_TORRENT_FILE, "torrent-file"),
                                           (_RE_ROUTE_BT, "bt"), (_RE_ROUTE_MOVIE, "movie")):
                        if pattern.fullmatch(path):
                            route = label
                            break
            elif parsed and self.command == "POST" and self.path in ("/account", "/ingest", "/poster", "/publish", "/update"):
                route = self.path[1:]
            self._activity_token = self.server.activity.begin(self.command, route)
        return parsed

    def send_response(self, code, message=None):
        self._activity_status = code
        super().send_response(code, message)

    def log_message(self, fmt, *args):
        if fmt == "Request timed out: %r":
            self._activity_outcome = "aborted"
        if not self.server.activity.enabled:
            print("[gying-source] event=http_response method=" + self.command)

    def send_json(self, status, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def authorized(self):
        supplied = self.headers.get("X-Internal-Token", "")
        return bool(API_TOKEN) and hmac.compare_digest(API_TOKEN.encode(), supplied.encode())

    def setup(self):
        super().setup()
        self.connection.settimeout(10)

    def read_json(self):
        limit = 1024 * 1024
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            chunks, total = [], 0
            while True:
                line = self.rfile.readline(128)
                if not line.endswith(b"\r\n"):
                    raise ValueError("Invalid chunk header")
                size = int(line.strip().split(b";", 1)[0], 16)
                if size < 0 or total + size > limit:
                    raise ValueError("Request body too large")
                if size == 0:
                    if self.rfile.readline(8192) != b"\r\n":
                        raise ValueError("Trailers are not supported")
                    break
                data = self.rfile.read(size)
                if len(data) != size or self.rfile.read(2) != b"\r\n":
                    raise ValueError("Invalid chunk")
                chunks.append(data)
                total += size
            raw = b"".join(chunks)
        else:
            length = int(self.headers.get("Content-Length", "0"))
            if length < 0 or length > limit:
                raise ValueError("Request body too large")
            raw = self.rfile.read(length) if length else b""
            if len(raw) != length:
                raise ValueError("Incomplete body")
        payload = json.loads(raw.decode("utf-8")) if raw else {}
        if not isinstance(payload, dict):
            raise ValueError("JSON object required")
        return payload

    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path.rstrip("/") or "/"
        query = parse_qs(parsed.query)
        if path == "/health":
            self.send_json(200, {"ok": True})
            return
        if not self.authorized():
            self.send_json(401, {"error": "Unauthorized"})
            return
        try:
            if path == "/recent":
                limit = int((query.get("limit") or ["30"])[0])
                self.send_json(200, {"items": fetch_recent_movies(limit)})
                return
            if path == "/weekly-popular":
                type_code = (query.get("typeCode") or ["mv"])[0]
                limit = int((query.get("limit") or ["5"])[0])
                self.send_json(200, {"items": fetch_weekly_popular(type_code, limit)})
                return
            if path == "/catalog":
                type_code = (query.get("typeCode") or ["mv"])[0]
                sort = (query.get("sort") or ["score"])[0]
                page = int((query.get("page") or ["1"])[0])
                limit = int((query.get("limit") or ["30"])[0])
                self.send_json(200, {"items": fetch_catalog_movies(type_code, sort, page, limit)})
                return
            match = _RE_ROUTE_RESOURCES.fullmatch(path)
            if match:
                resources = fetch_download_resources(match.group(1), match.group(2), [], target_user="", strict=True)
                self.send_json(200, {"resources": export_download_resources(resources)})
                return
            match = _RE_ROUTE_TORRENT_FILE.fullmatch(path)
            if match:
                self.send_json(200, fetch_torrent_file(*match.groups()))
                return
            match = _RE_ROUTE_BT.fullmatch(path)
            if match:
                self.send_json(200, {
                    "btId": match.group(1),
                    "sourceUrl": f"{BASE_URL}/bt/{match.group(1)}",
                    "resources": export_download_resources(fetch_bt_resources(match.group(1))),
                })
                return
            if path == "/search":
                query_text = (query.get("q") or [""])[0]
                type_code = (query.get("typeCode") or [""])[0].strip().lower() or None
                mode = normalize_search_mode((query.get("mode") or ["3"])[0])
                limit = int((query.get("limit") or ["30"])[0])
                self.send_json(200, {"items": search_movies(query_text, type_code, limit, mode)})
                return
            if path == "/series":
                type_code = (query.get("typeCode") or ["tv"])[0]
                mid = (query.get("mid") or [""])[0]
                max_pages = int((query.get("maxPages") or ["20"])[0])
                self.send_json(200, {"items": find_series_seasons(type_code, mid, max_pages)})
                return
            if path == "/my-resources":
                limit = int((query.get("limit") or ["200"])[0])
                source_ids = {
                    value.strip()
                    for value in (query.get("sourceIds") or [""])[0].split(",")
                    if value.strip()
                }
                self.send_json(200, {"items": list_my_pan_resources(
                    limit,
                    max_pages=100 if source_ids else 50,
                    source_ids=source_ids,
                )})
                return
            if path == "/account":
                self.send_json(200, account_status())
                return
            match = _RE_ROUTE_MOVIE.fullmatch(path)
            if match:
                self.send_json(200, fetch_movie_resource_snapshot(
                    match.group(1), match.group(2), strict_resources=query.get("strictResources") == ["1"]))
                return
            self.send_json(404, {"error": "Not found"})
        except ValueError as error:
            self.send_json(400, {"error": "Invalid request parameters"})
        except Exception as error:
            print("[gying-source] event=upstream_error type=" + type(error).__name__)
            self.send_json(502, {"error": "Upstream request failed"})

    def do_POST(self):
        if not self.authorized():
            self.send_json(401, {"error": "Unauthorized"})
            return
        try:
            payload = self.read_json()
            if not self.server.activity.enabled:
                print(f"[gying-source] {self.path} payload keys: {sorted(payload.keys())}", flush=True)
            if self.path == "/account":
                result = configure_site_account(payload)
            elif self.path == "/ingest":
                with get_pooled_db_connection() as db:
                    result = ingest_movie(
                        db,
                        payload["typeCode"],
                        payload["mid"],
                        bool(payload.get("uploadPoster", True)),
                        payload.get("targetMovieId"),
                        bool(payload.get("includeResources", True)),
                    )
            elif self.path == "/poster":
                with get_pooled_db_connection() as db:
                    result = repair_movie_poster(
                        db, payload["typeCode"], payload["mid"], payload["targetMovieId"]
                    )
            elif self.path == "/publish":
                result = publish_pan_resource(
                    payload["typeCode"],
                    payload["mid"],
                    payload["title"],
                    payload["panurl"],
                    payload.get("panpw", ""),
                    payload.get("is", 0),
                )
                item = find_pan_resource(payload["typeCode"], payload["mid"], payload["panurl"])
                source_id = (item or {}).get("source_id") or result.get("id")
                if payload.get("resourceId"):
                    with get_pooled_db_connection() as db:
                        mark_resource_published(
                            db,
                            payload["resourceId"],
                            source_id,
                            payload["typeCode"],
                            payload["mid"],
                        )
                result = {"action": "published", "sourceId": source_id, "site": result}
            elif self.path == "/update":
                if not all(payload.get(k) for k in ("accountPage", "expectedTitle", "expectedUrl", "typeCode", "mid")):
                    raise ValueError("Missing account context for edit")
                result = update_pan_resource(
                    payload["sourceId"],
                    payload["title"],
                    payload["panurl"],
                    payload.get("panpw", ""),
                    payload.get("is", 0),
                    payload.get("typeCode"),
                    payload.get("mid"),
                    payload["accountPage"],
                    payload["expectedTitle"],
                    payload["expectedUrl"],
                )
                result = {"action": "updated", "sourceId": payload["sourceId"], "site": result}
            else:
                self.send_json(404, {"error": "Not found"})
                return
            self.send_json(200, result)
        except (KeyError, ValueError) as error:
            self.send_json(400, {"error": "Invalid request parameters"})
        except Exception as error:
            print("[gying-source] event=upstream_error type=" + type(error).__name__)
            self.send_json(502, {"error": "Upstream request failed"})

def crawl_user_content(db):
    page = 1
    processed_movies = set()

    while True:
        print(f"📡 Crawling Page {page}...")

        try:
            result = fetch_user_content_page(page)
            page_resources = result.get("resources") or []
            if not page_resources:
                print("⚠️ No items on this page.")
                break

            grouped = {}
            for item in page_resources:
                mid = item.get("mid")
                if not mid:
                    continue
                grouped.setdefault(mid, []).append(item)

            print(f"   Found {len(grouped)} unique movies on page {page}.")

            for mid, resources in grouped.items():
                if mid in processed_movies:
                    continue
                processed_movies.add(mid)
                first = resources[0]
                type_code = first.get("type_code") or ""
                atitle = first.get("movie_title") or first.get("title") or mid
                if not type_code:
                    continue
                print(f"   🎬 Processing {atitle} ({mid})...")
                try:
                    ingest_movie(
                        db,
                        type_code,
                        mid,
                        upload_poster=True,
                        include_resources=True,
                        fallback_resources=resources,
                    )
                    print("      ✅ Saved.")
                except Exception as e:
                    print(f"      ❌ Error processing {mid}: {e}")

            page_info = result.get("page") or {}
            curr = int(page_info.get("curr") or page)
            pages = 1
            if curr >= pages:
                print("🏁 All pages processed.")
                break
            page += 1
            time.sleep(1)
        except Exception as e:
            print(f"❌ Page Error: {e}")
            break

def build_cli():
    parser = argparse.ArgumentParser(description="Gying source crawler and publisher")
    sub = parser.add_subparsers(dest="command")

    sub.add_parser("crawl-user", help="Crawl the configured user's content list")
    ingest = sub.add_parser("ingest", help="Ingest one Gying movie and its resources")
    ingest.add_argument("type_code", choices=("mv", "tv", "ac"))
    ingest.add_argument("mid")
    ingest.add_argument("--no-poster", action="store_true")

    publish = sub.add_parser("publish", help="Publish one pan resource to Gying")
    publish.add_argument("type_code", choices=("mv", "tv", "ac"))
    publish.add_argument("mid")
    publish.add_argument("title")
    publish.add_argument("panurl")
    publish.add_argument("--panpw", default="")
    publish.add_argument("--login-visible", type=int, choices=(0, 1), default=0)

    update = sub.add_parser("update", help="Update one Gying pan resource")
    update.add_argument("source_id")
    update.add_argument("title")
    update.add_argument("panurl")
    update.add_argument("--panpw", default="")
    update.add_argument("--login-visible", type=int, choices=(0, 1), default=0)

    serve = sub.add_parser("serve", help="Start the internal project integration API")
    serve.add_argument("--host", default=API_HOST)
    serve.add_argument("--port", type=int, default=API_PORT)
    return parser

def main():
    args = build_cli().parse_args()
    command = args.command or "crawl-user"
    if command == "serve":
        if len(API_TOKEN.encode()) < 32:
            raise SystemExit("GYING_SOURCE_API_TOKEN must contain at least 32 bytes")
        if DB_USER.strip().lower() == "root" or not DB_PASS:
            raise SystemExit("Configure non-root GYING_DB_USER and GYING_DB_PASSWORD")
        server = BoundedThreadingHTTPServer((args.host, args.port), GyingSourceApiHandler)
        print(f"Gying source API listening on {args.host}:{args.port}")
        serve_source(server)
        return
    if command == "publish":
        print(json.dumps(publish_pan_resource(
            args.type_code, args.mid, args.title, args.panurl, args.panpw, args.login_visible
        ), ensure_ascii=False))
        return
    if command == "update":
        print(json.dumps(update_pan_resource(
            args.source_id, args.title, args.panurl, args.panpw, args.login_visible
        ), ensure_ascii=False))
        return

    db = get_db_connection()
    try:
        if command == "ingest":
            result = ingest_movie(db, args.type_code, args.mid, not args.no_poster)
            print(json.dumps(result, ensure_ascii=False))
        else:
            crawl_user_content(db)
    finally:
        db.close()

if __name__ == "__main__":
    main()
