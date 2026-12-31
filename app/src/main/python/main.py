# -*- coding: utf-8 -*-
"""
JMComic 安卓独立版核心模块
===========================
通过 Chaquopy 内嵌在 APK 中运行，为 Kotlin 界面提供本地服务 (127.0.0.1，端口由系统分配)。

安全与可靠性要点：
  * 仅监听 127.0.0.1，且所有 /api 请求都必须携带进程启动时生成的随机令牌
  * 下载目录为 App 私有目录；所有文件访问都经过 realpath + commonpath 校验
  * 下载任务支持真实进度、协作式取消、全局并发上限、按任务统计新增文件
  * 预览图/缩略图/封面在本地 .tmp 目录缓存（缩略图由 Pillow 生成）
  * 下载图片统一解密为 JPEG（后缀与内容一致、体积小）
  * PDF 由内置的流式写入器生成：一本漫画的全部章节按顺序合并为一个 PDF，
    不依赖在 Android 上执行失败的 img2pdf；支持密码（pypdf RC4-128）
  * 4.4.0 起每次下载都固定生成 PDF，成功后自动清理原图片（ZIP 需确认生成成功）
"""
import os
import sys
import time
import re
import json
import socket
import shutil
import secrets
import threading
import uuid
import traceback
import tempfile
from collections import OrderedDict
from weakref import WeakValueDictionary

# ── 双保险：预注册 curl_cffi stub（防止 jmcomic import 失败） ──
if "curl_cffi" not in sys.modules:
    import types as _types

    _stub = _types.ModuleType("curl_cffi")
    _stub_req = _types.ModuleType("curl_cffi.requests")

    class _AsyncSession:
        def __init__(self, *a, **k):
            raise NotImplementedError("curl_cffi 在安卓不可用，异步功能未启用")

        async def get(self, *a, **k):
            raise NotImplementedError("curl_cffi stub")

        async def post(self, *a, **k):
            raise NotImplementedError("curl_cffi stub")

        async def close(self):
            pass

    _stub_req.AsyncSession = _AsyncSession
    _stub.requests = _stub_req
    _stub.__version__ = "0.0.0-android-stub"
    sys.modules["curl_cffi"] = _stub
    sys.modules["curl_cffi.requests"] = _stub_req

from flask import Flask, request, jsonify, send_file

try:
    from jmcomic import JmOption, download_album, download_photo
    from jmcomic import JmPhotoDetail, JmModuleConfig
    from jmcomic.jm_client_interface import JmImageResp
    from jmcomic.jm_downloader import JmDownloader
    from jmcomic.jm_option import DirRule
except Exception:  # pragma: no cover - 导入失败时把真实原因交给启动日志
    traceback.print_exc()
    raise

# ---------- 安全令牌 ----------
# 每次进程启动生成新的随机令牌；Kotlin 通过 module.callAttr("get_token") 取得，
# JSON、封面、预览请求均使用 X-JM-Token 请求头。
_AUTH_TOKEN = secrets.token_urlsafe(24)


def get_token():
    return _AUTH_TOKEN


# ---------- 全局配置 ----------
DOWNLOAD_DIR = None
_TMP_DIR = None


def set_download_dir(path):
    """由 Kotlin 调用，设置下载目录为 App 私有目录"""
    global DOWNLOAD_DIR, _TMP_DIR
    os.makedirs(path, exist_ok=True)
    DOWNLOAD_DIR = os.path.realpath(path)
    _TMP_DIR = os.path.join(DOWNLOAD_DIR, ".tmp")
    os.makedirs(_TMP_DIR, exist_ok=True)


# 当前有效的禁漫 API 域名（会随版本更新，失效时替换为新域名）
API_DOMAINS = [
    "www.cdnutc.me",
    "www.cdnhjk.net",
    "www.cdngwc.cc",
    "www.cdngwc.net",
    "www.cdngwc.club",
]


def _no_proxy(opt):
    """清除默认代理（安卓上不存在电脑的 127.0.0.1:7890）"""
    try:
        opt.client.postman.meta_data.proxies = None
    except Exception:
        pass


def _build_proxies():
    """智能代理：API 域名直连（通常可达），图片 CDN 走代理（通常被墙）"""
    proxies = {}
    if _CURRENT_PROXY:
        for d in API_DOMAINS:
            proxies[f"https://{d}"] = None
            proxies[f"http://{d}"] = None
        proxies["http"] = _CURRENT_PROXY
        proxies["https"] = _CURRENT_PROXY
    return proxies


def _apply_common(opt):
    """应用安卓环境通用配置：requests 请求库（安卓无 curl_cffi）+ 智能代理 + 有效域名"""
    _no_proxy(opt)
    try:
        opt.client.postman.type = "requests"
    except Exception:
        pass
    try:
        opt.client.domain = list(API_DOMAINS)
    except Exception:
        pass
    try:
        opt.client.retry_times = 2
    except Exception:
        pass
    try:
        opt.client.postman.meta_data.proxies = _build_proxies()
    except Exception:
        pass


app = Flask(__name__)
app.config["JSON_AS_ASCII"] = False


@app.before_request
def _require_token():
    # 根路径仅返回运行状态
    if request.path == "/":
        return None
    supplied = request.headers.get("X-JM-Token") or ""
    if not supplied.isascii() or not secrets.compare_digest(supplied, _AUTH_TOKEN):
        return jsonify({"error": "未授权：令牌无效（请重启应用）"}), 401
    return None


# ---------- 全局状态 ----------
_client_lock = threading.RLock()
_client = None
_CURRENT_PROXY = ""
_IMG_DOMAINS = []
_IMG_DOMAINS_CHECKED = False
_IMG_DOMAINS_LOCK = threading.Lock()
_IMG_PATCH_INSTALLED = False

_tasks = {}
_tasks_lock = threading.RLock()
_cancel_events = {}
_pending_tasks = OrderedDict()
_queue_worker = None
_thread_local = threading.local()

# 预览缓存锁
# 当前持有锁或正在等待的请求保留强引用，预览结束后无需永久保留每页的锁。
_cache_locks = WeakValueDictionary()
_cache_locks_guard = threading.Lock()

_THUMB_MAX_WIDTH = 240
_THUMB_MAX_HEIGHT = 4000


class _TaskCancelled(Exception):
    pass


# ---------- 图片 URL / 解密补丁 ----------
_PHOTO_URL_RE = re.compile(r"/media/photos/(\d+)/([^/?#]+)")


def _patch_webp_decrypt():
    """下载与预览都走 JmImageResp.transfer_to。Android 的 Pillow 缺 libwebp，
    因此优先交给 Kotlin WebpDecryptor 解码；下载保存为 JPEG，预览保存为 PNG。"""
    try:
        _orig_transfer = JmImageResp.transfer_to

        def _patched_transfer(self, path, scramble_id, decode_image=True, img_url=None):
            if decode_image and scramble_id is not None:
                tmp_path = None
                try:
                    from com.jmcomic.app import WebpDecryptor  # Chaquopy 桥接
                    url = img_url or self.url
                    m = _PHOTO_URL_RE.search(url)
                    if m:
                        aid, filename = m.group(1), m.group(2)
                        data = bytes(self.content)
                        is_jpeg = str(path).lower().endswith((".jpg", ".jpeg"))
                        target = path
                        # 先写临时文件，成功后再原子替换，避免半成品被当成缓存命中
                        tmp_path = f"{path}.{uuid.uuid4().hex}.part" + (".jpg" if is_jpeg else ".png")
                        if is_jpeg:
                            ok = WebpDecryptor.decryptAndSaveJpeg(
                                data, int(scramble_id), aid, filename, tmp_path
                            )
                        else:
                            ok = WebpDecryptor.decryptAndSave(
                                data, int(scramble_id), aid, filename, tmp_path
                            )
                        if ok and os.path.isfile(tmp_path) and os.path.getsize(tmp_path) > 0:
                            os.replace(tmp_path, target)
                            return
                        if tmp_path and os.path.exists(tmp_path):
                            try:
                                os.remove(tmp_path)
                            except OSError:
                                pass
                except Exception:
                    if tmp_path and os.path.exists(tmp_path):
                        try:
                            os.remove(tmp_path)
                        except OSError:
                            pass
            # 兜底：原 Pillow 流程（非 WebP 图片或 GIF 可直接工作）
            return _orig_transfer(self, path, scramble_id, decode_image, img_url)

        JmImageResp.transfer_to = _patched_transfer
    except Exception:
        traceback.print_exc()


_patch_webp_decrypt()


# ---------- 代理 / client ----------
def _normalize_proxy(p):
    """代理格式规范化：127.0.0.1:7890 -> http://127.0.0.1:7890"""
    p = (p or "").strip()
    if p and not p.startswith(("http://", "https://")):
        p = "http://" + p
    return p


def set_proxy(proxy):
    global _CURRENT_PROXY, _client, _IMG_DOMAINS_CHECKED
    proxy = _normalize_proxy(proxy)
    with _client_lock:
        if proxy == _CURRENT_PROXY:
            return
        _CURRENT_PROXY = proxy
        _client = None  # 代理变化后重建 client
        _IMG_DOMAINS_CHECKED = False  # 网络环境变化时重新探测图片域名


def get_client():
    global _client
    with _client_lock:
        if _client is None:
            opt = JmOption.default()
            _apply_common(opt)
            client = opt.build_jm_client()
            try:
                pm = client.postman
                if pm is not None and not getattr(pm, "_claw_timeout_patched", False):
                    _get = pm.get

                    def _timed_get(url, _orig=_get, **kw):
                        kw.setdefault("timeout", 20)
                        return _orig(url, **kw)

                    pm.get = _timed_get
                    pm._claw_timeout_patched = True
            except Exception:
                pass
            _client = client
        return _client


# ---------- 下载进度 / 取消 ----------
class _AndroidDownloader(JmDownloader):
    """为每个任务报告真实进度并响应取消。

    队列工作线程通过 download_album/download_photo 为每个任务创建本类实例，
    在 __init__ 时从线程局部变量取得 task_id。
    """

    def __init__(self, option):
        super().__init__(option)
        self.task_id = getattr(_thread_local, "task_id", None)
        self._count_lock = threading.Lock()
        self._chapters = {}
        self._expected = {}
        self._done = 0
        self._total = 0
        self._album_pages = None

    # ---- helpers ----
    def _event(self):
        return _cancel_events.get(self.task_id)

    def _is_cancelled(self):
        ev = self._event()
        return ev is not None and ev.is_set()

    def _report(self):
        if not self.task_id:
            return
        with _tasks_lock:
            t = _tasks.get(self.task_id)
            if t is None or t.get("status") != "running":
                return
            total = self._total
            done = self._done
            t["done"] = done
            t["total"] = total
            if total > 0:
                # running 期间最多 99%，只有任务真正完成（可能还要合并 PDF/ZIP）才到 100%
                pct = min(int(done * 100 / total), 99)
                t["progress"] = max(0, min(100, pct))
                t["message"] = f"下载中 {done}/{total} 张"
            else:
                t["progress"] = 0
                t["message"] = f"下载中，已完成 {done} 张"

    # ---- jmcomic 回调 ----
    def before_album(self, album):
        try:
            total = int(getattr(album, "page_count", 0) or 0)
        except Exception:
            total = 0
        with self._count_lock:
            self._album_pages = max(total, 0)
            self._total = self._album_pages
        super().before_album(album)
        self._report()

    def before_photo(self, photo):
        with self._count_lock:
            self._expected[photo.id] = len(photo)
            # 整本未提供总页数时逐章累计，避免后续章节出现 42/20 之类的进度。
            if not self._album_pages:
                self._total = sum(self._expected.values())
        super().before_photo(photo)
        self._report()

    def before_image(self, image, img_save_path):
        super().before_image(image, img_save_path)
        # jmcomic 默认仅判断文件是否存在。中断留下的空文件、截断的 JPEG 需要重下。
        if image.exists and image.cache:
            if img_save_path.lower().endswith((".jpg", ".jpeg")):
                image.cache = _jpeg_info(img_save_path) is not None
            elif os.path.getsize(img_save_path) == 0:
                image.cache = False

    def ordered_chapters(self, detail, dl_type):
        """只使用本次实际完成的图片（含缓存），按章节和页码自然序排列。"""
        chapters = []
        seen = set()
        for photo in (detail if dl_type == "album" else [detail]):
            paths = self._chapters.get(photo.id, [])
            if not paths or len(paths) != self._expected.get(photo.id):
                raise RuntimeError(f"章节 {photo.id} 图片不完整")
            for path in paths:
                if path in seen:
                    raise RuntimeError(f"章节 {photo.id} 图片路径重复，请检查章节名称")
                seen.add(path)
            chapters.append((photo, sorted(paths, key=_natural_key)))
        if not chapters:
            raise RuntimeError("未找到已下载的图片")
        return chapters

    def download_by_image_detail(self, image):
        if self._is_cancelled():
            return
        try:
            super().download_by_image_detail(image)
        except Exception:
            if self._is_cancelled():
                return
            raise
        if not self._is_cancelled():
            # 缓存命中时 jmcomic 会跳过 after_image，但仍提供 save_path。
            path = _safe_download_path(image.save_path)
            if not path or os.path.islink(image.save_path) or not os.path.isfile(path):
                return
            with self._count_lock:
                self._chapters.setdefault(image.from_photo.id, []).append(path)
                self._done += 1
            self._report()


# ---------- 小工具 ----------
def _to_int(value, default, low, high):
    try:
        n = int(value)
    except (TypeError, ValueError):
        n = default
    return max(low, min(high, n))


def _to_bool(value, default=False):
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on")
    return bool(value)


def _fmt_size(n):
    try:
        n = float(n)
    except Exception:
        return "-"
    if n < 1024:
        return f"{int(n)} B"
    if n < 1024 * 1024:
        return f"{n / 1024:.1f} KB"
    if n < 1024 * 1024 * 1024:
        return f"{n / 1024 / 1024:.1f} MB"
    return f"{n / 1024 / 1024 / 1024:.2f} GB"


def _safe_download_path(rel, allow_root=False):
    """把用户提供的相对路径解析到下载目录内，拒绝越界/根目录/空路径。"""
    if DOWNLOAD_DIR is None or rel is None:
        return None
    rel = str(rel)
    if rel == "" or "\x00" in rel:
        return None
    base = os.path.realpath(DOWNLOAD_DIR)
    try:
        candidate = os.path.realpath(os.path.join(base, rel))
        common = os.path.commonpath([base, candidate])
    except (ValueError, OSError):
        return None
    if common != base:
        return None
    if candidate == base and not allow_root:
        return None
    return candidate


def _walk_download_files():
    """遍历下载目录（排除 .tmp 与符号链接），返回 [(相对路径, 绝对路径)]"""
    out = []
    if DOWNLOAD_DIR is None or not os.path.isdir(DOWNLOAD_DIR):
        return out
    base = os.path.realpath(DOWNLOAD_DIR)
    for root, dirs, files in os.walk(base):
        dirs[:] = [d for d in dirs if d != ".tmp" and not os.path.islink(os.path.join(root, d))]
        for f in files:
            full = os.path.join(root, f)
            if os.path.islink(full) or not os.path.isfile(full):
                continue
            rel = os.path.relpath(full, base)
            out.append((rel, full))
    return out


def _clean_tmp_dir():
    """启动时清空旧的预览/封面缓存，释放内部存储。"""
    if not _TMP_DIR or not os.path.isdir(_TMP_DIR):
        return
    try:
        for name in os.listdir(_TMP_DIR):
            p = os.path.join(_TMP_DIR, name)
            try:
                if os.path.isdir(p) and not os.path.islink(p):
                    shutil.rmtree(p, ignore_errors=True)
                else:
                    os.remove(p)
            except OSError:
                pass
    except OSError:
        pass


def _lock_for(key):
    with _cache_locks_guard:
        lock = _cache_locks.get(key)
        if lock is None:
            lock = threading.Lock()
            _cache_locks[key] = lock
        return lock


# ---------- 图片 CDN 域名探测 ----------
def _init_image_domains():
    """检测当前网络下可达的图片 CDN 域名（全局只探测一次，线程安全）"""
    global _IMG_DOMAINS, _IMG_DOMAINS_CHECKED, _IMG_PATCH_INSTALLED
    with _IMG_DOMAINS_LOCK:
        if _IMG_DOMAINS_CHECKED:
            return
        _IMG_DOMAINS_CHECKED = True
        try:
            candidates = list(dict.fromkeys(JmModuleConfig.DOMAIN_IMAGE_LIST))
        except Exception:
            candidates = []
        reachable = []
        for d in candidates:
            try:
                host = str(d)
                if "://" in host:
                    host = host.split("://", 1)[1]
                host = host.split("/", 1)[0].split(":", 1)[0]
                if not host:
                    continue
                socket.create_connection((host, 443), timeout=3).close()
                reachable.append(d)
            except Exception:
                pass
        _IMG_DOMAINS = reachable
        if not reachable or _IMG_PATCH_INSTALLED:
            return
        # 让图片 URL 使用可达域名（原 data_original_domain 可能被墙）
        try:
            _orig_get_img = JmPhotoDetail.get_img_data_original

            def _patched_get_img(self, img_name):
                if self.data_original_domain not in _IMG_DOMAINS:
                    self.data_original_domain = _IMG_DOMAINS[0]
                return _orig_get_img(self, img_name)

            JmPhotoDetail.get_img_data_original = _patched_get_img
            _IMG_PATCH_INSTALLED = True
        except Exception:
            traceback.print_exc()


# ---------- 下载选项 ----------
def _build_download_option(cfg, cancel_event=None):
    opt = JmOption.default()
    _apply_common(opt)
    # DirRule 在构造时编译 parser_list，事后只修改 rule_dsl 不会改变实际目录。
    opt.dir_rule = DirRule(cfg.get("rule") or "Bd_Aauthoroname_Pname", DOWNLOAD_DIR)
    opt.client.impl = cfg.get("client_type") or "api"
    # 注意：0 是合法值，不能用 `or 5`
    opt.client.retry_times = _to_int(cfg.get("retry_times", 5), 5, 0, 20)
    opt.download.image.decode = bool(cfg.get("decode", True))
    opt.download.cache = bool(cfg.get("cache", True))
    opt.download.threading.image = _to_int(cfg.get("image_threads"), 4, 1, 8)
    opt.download.threading.photo = _to_int(cfg.get("photo_threads"), 2, 1, 4)

    if opt.download.image.decode:
        # 我们的 Kotlin 解密器把非 GIF 图片重新编码为 JPEG；让 jmcomic 的落盘路径
        # 也使用 .jpg 后缀，这样缓存命中判断、ZIP 打包和 PDF 生成都一致。
        def _decide_image_suffix(image):
            if getattr(image, "is_gif", False):
                return image.img_file_suffix
            return ".jpg"

        opt.decide_image_suffix = _decide_image_suffix

    plugins = opt.plugins.src_dict

    if cfg.get("login") and cfg.get("username") and cfg.get("password"):
        plugins.setdefault("after_init", []).append({
            "plugin": "login",
            "kwargs": {"username": cfg["username"], "password": cfg["password"]}
        })

    orig_build_client = opt.build_jm_client

    def _build_client_with_timeout(*args, **kwargs):
        client = orig_build_client(*args, **kwargs)
        try:
            pm = client.postman
            if pm is not None and not getattr(pm, "_claw_timeout_patched", False):
                _get, _post = pm.get, pm.post

                def _timed_get(url, _orig=_get, **kw):
                    if cancel_event is not None and cancel_event.is_set():
                        raise _TaskCancelled("任务已取消")
                    kw.setdefault("timeout", 30)
                    return _orig(url, **kw)

                def _timed_post(url, _orig=_post, **kw):
                    if cancel_event is not None and cancel_event.is_set():
                        raise _TaskCancelled("任务已取消")
                    kw.setdefault("timeout", 30)
                    return _orig(url, **kw)

                pm.get, pm.post = _timed_get, _timed_post
                pm._claw_timeout_patched = True
        except Exception:
            pass
        return client

    opt.build_jm_client = _build_client_with_timeout
    return opt


# ---------- 任务管理 ----------
def _update_task(task_id, **kw):
    with _tasks_lock:
        if task_id in _tasks and not _tasks[task_id].get("cancel_requested"):
            _tasks[task_id].update(kw)


def _finish_task(task_id, status, message):
    with _tasks_lock:
        t = _tasks.get(task_id)
        if t is None:
            return
        event = _cancel_events.pop(task_id, None)
        if event is not None and event.is_set() and status != "cancelled":
            status, message = "cancelled", "已取消"
        t["status"] = status
        t["message"] = message
        t["end_time"] = time.time()
        t["active"] = False
        if status == "done":
            t["progress"] = 100


# ---------- PDF：按顺序把一章/整本漫画合并为一个 PDF ----------
def _natural_key(path):
    name = os.path.basename(path).lower()
    return [(0, int(part)) if part.isdigit() else (1, part)
            for part in re.split(r"(\d+)", name)]


def _sanitize_pdf_name(name):
    name = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", str(name)).strip().rstrip(". ")
    name = name.strip()
    # Android 的单个文件名按字节计长，预留扩展名空间，避免截断多字节字符。
    name = name[:160].encode("utf-8")[:250].decode("utf-8", "ignore").rstrip(". ")
    return name or "JMComic"


def _decide_pdf_path(opt, detail, dl_type, rule):
    """按用户规则在下载根目录生成 PDF 路径；整本时 {Pname} 取本子标题。"""
    rule = (rule or "").strip() or "{Aid}_{Pname}"
    props = {}
    try:
        album = detail if dl_type == "album" else getattr(detail, "from_album", None)
        if album is not None:
            props.update({k: str(v) for k, v in (album.get_properties_dict() or {}).items()
                          if v is not None})
        if dl_type == "photo":
            props.update({k: str(v) for k, v in (detail.get_properties_dict() or {}).items()
                          if v is not None})
        else:
            album_name = props.get("Aname") or props.get("Atitle") or ""
            album_id = props.get("Aid") or props.get("Aalbum_id") or ""
            props.setdefault("Pname", album_name)
            props.setdefault("Ptitle", props.get("Atitle") or album_name)
            props.setdefault("Pid", album_id)
            props.setdefault("Pindex", "1")
            props.setdefault("Psort", "1")
        filename = rule.format(**props)
    except Exception:
        traceback.print_exc()
        try:
            fallback_id = getattr(detail, "album_id", None) or getattr(detail, "photo_id", "")
            fallback_name = getattr(detail, "name", "") or ""
            filename = f"{fallback_id}_{fallback_name}".strip("_")
        except Exception:
            filename = ""
    filename = _sanitize_pdf_name(filename) + ".pdf"
    return os.path.join(DOWNLOAD_DIR, filename)


def _jpeg_info(path):
    """只读 JPEG 文件头和结束标记，缺少结束标记时不能直接嵌入 PDF。"""
    try:
        with open(path, "rb") as f:
            if f.read(2) != b"\xff\xd8":
                return None
            while True:
                b = f.read(1)
                if not b:
                    return None
                if b != b"\xff":
                    continue
                while b == b"\xff":
                    b = f.read(1)
                    if not b:
                        return None
                marker = b[0]
                if marker in (0xD8, 0xD9, 0x01) or 0xD0 <= marker <= 0xD7:
                    continue
                seg = f.read(2)
                if len(seg) < 2:
                    return None
                seg_len = int.from_bytes(seg, "big")
                if seg_len < 2:
                    return None
                # SOF0..SOF15（除去 DHT/JPG/DAC）
                if marker in (0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
                              0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF):
                    data = f.read(6)
                    if len(data) < 6:
                        return None
                    height = int.from_bytes(data[1:3], "big")
                    width = int.from_bytes(data[3:5], "big")
                    components = data[5]
                    if width <= 0 or height <= 0 or components not in (1, 3, 4):
                        return None
                    f.seek(-2, os.SEEK_END)
                    if f.read(2) != b"\xff\xd9":
                        return None
                    return width, height, components
                f.seek(seg_len - 2, 1)
    except (OSError, ValueError):
        return None


def _image_to_temp_jpeg(src, workdir):
    """非 JPEG/无法直接嵌入的图片用 Pillow 转为 RGB JPEG。"""
    from PIL import Image
    out = os.path.join(workdir, f"conv_{uuid.uuid4().hex}.jpg")
    with Image.open(src) as im:
        try:
            im.seek(0)
        except Exception:
            pass
        if im.mode in ("RGBA", "LA") or (im.mode == "P" and "transparency" in im.info):
            rgba = im.convert("RGBA")
            bg = Image.new("RGB", rgba.size, (255, 255, 255))
            bg.paste(rgba, mask=rgba.split()[-1])
            rgb = bg
        else:
            rgb = im.convert("RGB")
        rgb.save(out, "JPEG", quality=95)
    return out


def _write_pdf_from_images(images, out_path, on_progress=None, cancel_event=None):
    """极简流式 PDF 写入器：把 JPEG 作为 /DCTDecode 图像 XObject 逐页写入。

    不把整本图片读进内存，也不依赖 img2pdf/C 扩展；逐张复制 JPEG 字节。
    返回写入的页数。页面尺寸按 96dpi → 72pt 换算。
    """
    if not images:
        raise RuntimeError("没有可写入 PDF 的图片")
    workdir = None
    try:
        workdir = tempfile.mkdtemp(prefix="pdf_", dir=_TMP_DIR if _TMP_DIR else None)
        n = len(images)
        total_objects = 3 + 3 * n
        offsets = [0] * (total_objects + 1)

        def write_obj(f, num, body):
            offsets[num] = f.tell()
            f.write(f"{num} 0 obj\n".encode("ascii"))
            f.write(body)
            f.write(b"\nendobj\n")

        with open(out_path, "wb") as f:
            f.write(b"%PDF-1.4\n%\xe2\xe3\xcf\xd3\n")
            write_obj(f, 1, b"<< /Type /Catalog /Pages 2 0 R >>")
            kids = " ".join(f"{4 + i * 3} 0 R" for i in range(n))
            write_obj(f, 2, f"<< /Type /Pages /Count {n} /Kids [{kids}] >>".encode("ascii"))
            write_obj(f, 3, b"<< /Producer (JMComic 4.4.1) /Title (JMComic PDF) >>")

            for i, src in enumerate(images):
                if cancel_event is not None and cancel_event.is_set():
                    raise _TaskCancelled("任务已取消")
                # 非 JPEG 图片逐页转换，写入后立即释放临时文件，避免占用整本的额外空间。
                converted = None
                info = _jpeg_info(src)
                if info is None:
                    try:
                        converted = _image_to_temp_jpeg(src, workdir)
                    except Exception as exc:
                        raise RuntimeError(
                            f"第 {i + 1} 张图片无法解码为 JPEG：{os.path.basename(src)}（{exc}）"
                        ) from exc
                    info = _jpeg_info(converted)
                    if info is None:
                        raise RuntimeError(
                            f"第 {i + 1} 张图片格式不受支持：{os.path.basename(src)}"
                        )
                    src = converted
                w, h, comps = info
                page_obj = 4 + i * 3
                content_obj = page_obj + 1
                image_obj = page_obj + 2
                w_pt = round(w * 72.0 / 96.0, 2)
                h_pt = round(h * 72.0 / 96.0, 2)
                cs = {1: "DeviceGray", 3: "DeviceRGB", 4: "DeviceCMYK"}[comps]

                page = (f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {w_pt} {h_pt}] "
                        f"/Resources << /XObject << /Im0 {image_obj} 0 R >> >> "
                        f"/Contents {content_obj} 0 R >>")
                write_obj(f, page_obj, page.encode("ascii"))

                stream = f"q {w_pt} 0 0 {h_pt} 0 0 cm /Im0 Do Q\n".encode("ascii")
                write_obj(f, content_obj,
                          f"<< /Length {len(stream)} >>\nstream\n".encode("ascii")
                          + stream + b"endstream")

                file_size = os.path.getsize(src)
                if file_size <= 2:
                    raise RuntimeError(f"第 {i + 1} 页图片文件为空：{os.path.basename(src)}")
                header = (f"<< /Type /XObject /Subtype /Image /Width {w} /Height {h} "
                          f"/ColorSpace /{cs} /BitsPerComponent 8 /Filter /DCTDecode "
                          f"/Length {file_size} >>\nstream\n").encode("ascii")
                offsets[image_obj] = f.tell()
                f.write(f"{image_obj} 0 obj\n".encode("ascii"))
                f.write(header)
                with open(src, "rb") as sf:
                    shutil.copyfileobj(sf, f, length=256 * 1024)
                f.write(b"\nendstream\nendobj\n")

                if converted is not None:
                    os.remove(converted)
                if on_progress is not None:
                    on_progress(i + 1, n)
                if cancel_event is not None and cancel_event.is_set():
                    raise _TaskCancelled("任务已取消")

            xref_pos = f.tell()
            f.write(f"xref\n0 {total_objects + 1}\n".encode("ascii"))
            f.write(b"0000000000 65535 f \n")
            for num in range(1, total_objects + 1):
                f.write(f"{offsets[num]:010d} 00000 n \n".encode("ascii"))
            f.write(f"trailer\n<< /Size {total_objects + 1} /Root 1 0 R /Info 3 0 R >>\n"
                    f"startxref\n{xref_pos}\n%%EOF\n".encode("ascii"))
            f.flush()
        if not os.path.isfile(out_path) or os.path.getsize(out_path) <= 0:
            raise RuntimeError("生成的 PDF 为空")
        return n
    finally:
        if workdir:
            shutil.rmtree(workdir, ignore_errors=True)


def _build_pdf_for_task(opt, detail, dl_type, cfg, cancel_event, task_id, images):
    """写临时 PDF→（可选）加密→原子替换为最终文件。返回 (路径, 页数)。"""
    if not images:
        raise RuntimeError("未找到已下载的图片，无法生成 PDF")
    if cancel_event is not None and cancel_event.is_set():
        raise _TaskCancelled("任务已取消")
    final_path = _decide_pdf_path(opt, detail, dl_type, cfg.get("pdf_rule"))
    base = os.path.realpath(DOWNLOAD_DIR)
    try:
        parent_real = os.path.realpath(os.path.dirname(final_path))
        if os.path.commonpath([base, parent_real]) != base:
            raise RuntimeError("PDF 目标路径越界")
    except ValueError:
        raise RuntimeError("PDF 目标路径非法")
    os.makedirs(os.path.dirname(final_path), exist_ok=True)
    tmp_path = os.path.join(_TMP_DIR, f"pdf_{uuid.uuid4().hex}.part")
    encrypt_tmp = tmp_path + ".encrypt.tmp"

    def on_progress(page_no, total_pages):
        _update_task(task_id, message=f"正在合并 PDF：{page_no}/{total_pages} 页…")

    try:
        pages = _write_pdf_from_images(images, tmp_path, on_progress, cancel_event)
        pw = (cfg.get("pdf_password") or "").strip()
        if pw:
            if cancel_event is not None and cancel_event.is_set():
                raise _TaskCancelled("任务已取消")
            _update_task(task_id, message="正在加密 PDF…")
            import pikepdf
            with pikepdf.open(tmp_path, allow_overwriting_input=True) as pdf:
                pdf.save(tmp_path, encryption=pikepdf.Encryption(user=pw, owner=pw))
        if cancel_event is not None and cancel_event.is_set():
            raise _TaskCancelled("任务已取消")
        size = os.path.getsize(tmp_path) if os.path.isfile(tmp_path) else 0
        if size <= 0:
            raise RuntimeError("生成的 PDF 为空")
        with open(tmp_path, "rb") as f:
            if f.read(5) != b"%PDF-":
                raise RuntimeError("生成的 PDF 文件头校验失败")
        os.replace(tmp_path, final_path)
        print(f"[PDF] 合并成功：{final_path}（{pages} 页，{_fmt_size(size)}）")
        return final_path, pages
    except BaseException:
        for p in (tmp_path, encrypt_tmp):
            try:
                if os.path.exists(p):
                    os.remove(p)
            except OSError:
                pass
        raise


def _delete_pdf_source_images(images):
    """只清理本次合并使用的图片，保留同一目录的其他文件。"""
    deleted = 0
    for path in images:
        try:
            os.remove(path)
            deleted += 1
        except OSError:
            pass
    for folder in {os.path.dirname(path) for path in images}:
        if folder != DOWNLOAD_DIR:
            try:
                os.rmdir(folder)
            except OSError:
                pass
    return deleted


def _build_task_zips(opt, detail, dl_type, chapters, cfg, cancel_event):
    """只打包当前任务的图片，每个 ZIP 写入和校验完成后再替换同名成品。"""
    from jmcomic.jm_plugin import ZipPlugin
    from zipfile import ZipFile
    plugin = ZipPlugin.build(opt)
    plugin.log_enable = False
    encrypt = None
    if cfg.get("zip_format") == "加密ZIP(AES)":
        encrypt = {"password": (cfg.get("zip_password") or "").strip()}

    # 单章下载不触发 after_album，即使设置为整本打包也只需压缩该章。
    whole_album = dl_type == "album" and cfg.get("zip_level") == "album"
    if whole_album:
        groups = [(detail, chapters)]
    else:
        groups = [(photo, [(photo, paths)]) for photo, paths in chapters]

    staged = []
    with tempfile.TemporaryDirectory(dir=_TMP_DIR, prefix="zip_") as temp:
        for item, group in groups:
            # ID 前缀区分标题相同的不同章节，整本不用只适用于章节的 Ptitle 规则。
            name = _sanitize_pdf_name(f"{item.id}_{item.title}") + ".zip"
            tmp_path = os.path.join(temp, name)
            entries = {}
            with plugin.open_zip_file(tmp_path, encrypt) as archive:
                for _, paths in group:
                    for path in paths:
                        if cancel_event.is_set():
                            raise _TaskCancelled("任务已取消")
                        entry = os.path.basename(path)
                        if whole_album:
                            entry = os.path.basename(os.path.dirname(path)) + "/" + entry
                        if entry in entries:
                            raise RuntimeError(f"压缩包内文件名重复：{entry}")
                        entries[entry] = os.path.getsize(path)
                        archive.write(path, entry)
            # 读取中央目录，不重新解压整个大文件。
            with ZipFile(tmp_path) as check:
                actual = {info.filename: info.file_size for info in check.infolist()}
                if not entries or actual != entries:
                    raise RuntimeError(f"压缩包文件清单不完整：{name}")
            staged.append((tmp_path, os.path.join(DOWNLOAD_DIR, name)))
        if cancel_event.is_set():
            raise _TaskCancelled("任务已取消")
        for tmp_path, final_path in staged:
            os.replace(tmp_path, final_path)
    return [final_path for _, final_path in staged]


def _save_task_cover(client, album_id, use_cache):
    path = _safe_download_path(os.path.join(str(album_id), "cover.jpg"))
    if not path:
        raise RuntimeError("封面路径非法")
    if use_cache and os.path.isfile(path) and os.path.getsize(path) > 0:
        return path
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with tempfile.TemporaryDirectory(dir=_TMP_DIR, prefix="cover_") as temp:
        tmp_path = os.path.join(temp, "cover.jpg")
        client.download_album_cover(album_id, tmp_path, size="")
        if os.path.getsize(tmp_path) <= 0:
            raise RuntimeError("下载的封面为空")
        os.replace(tmp_path, path)
    return path


def _export_files_to_user_folder(files_list):
    """
    通过 App 的 ExternalExporter(SAF) 把文件复制到用户选择的文件夹。
    返回 (exported_count, warning_text)。没有选择文件夹或非 Android 环境时直接跳过。
    """
    if not files_list:
        return 0, ""
    try:
        from com.jmcomic.app import ExternalExporter
        if not ExternalExporter.hasConfiguredFolder():
            return 0, ""
    except Exception:
        return 0, ""
    try:
        raw = str(ExternalExporter.exportFiles(json.dumps(files_list, ensure_ascii=False)))
        data = json.loads(raw)
        exported = int(data.get("exported") or 0)
        folder = str(data.get("folder") or "")
        if data.get("ok"):
            print(f"[导出] 已保存 {exported} 个文件到自定义文件夹：{folder}")
            return exported, ""
        err = str(data.get("error") or "未知错误")
        print(f"[导出] 失败：{err}")
        return exported, f"｜PARTIAL_EXPORT｜{folder}｜{err}"
    except Exception as exc:
        traceback.print_exc()
        return 0, f"｜EXPORT_ERROR｜{type(exc).__name__}: {exc}"


def _export_note(exported, warning):
    """把 _export_files_to_user_folder 的结果转成适合拼在任务完成消息后的提示。"""
    if warning.startswith("｜PARTIAL_EXPORT｜"):
        _tag, folder, err = warning.split("｜", 3)[1:]
        if exported > 0:
            return f"；已保存 {exported} 个文件到自定义文件夹「{folder}」，但部分导出失败：{err}"
        return f"；导出到自定义文件夹失败：{err}"
    if warning.startswith("｜EXPORT_ERROR｜"):
        return f"；导出到自定义文件夹失败：{warning.split('｜', 2)[2]}"
    if exported > 0:
        return f"；已保存 {exported} 个文件到自定义文件夹"
    return ""


def _drain_download_queue():
    """空闲时退出。入队、出队、取消和决定退出均在同一把锁下完成。"""
    global _queue_worker
    while True:
        with _tasks_lock:
            if not _pending_tasks:
                _queue_worker = None
                return
            task_id, args = _pending_tasks.popitem(last=False)
            _tasks[task_id].update(status="running", message="开始下载", start_time=time.time())
        _download_worker(task_id, *args)


def _download_worker(task_id, jm_id, dl_type, cfg, cancel_event):
    _thread_local.task_id = task_id
    try:
        if not _CURRENT_PROXY:
            _init_image_domains()
        if cancel_event.is_set():
            raise _TaskCancelled("任务已取消")
        opt = _build_download_option(cfg, cancel_event)
        download = download_photo if dl_type == "photo" else download_album
        detail, dler = download(jm_id, option=opt, downloader=_AndroidDownloader,
                                check_exception=False)

        done = dler._done
        if cancel_event.is_set():
            raise _TaskCancelled("任务已取消")
        # 部分失败不能生成缺页 PDF 覆盖旧文件，也不能删除成功页，重试时可继续命中缓存。
        failed_images = dler.download_failed_image
        failed_photos = dler.download_failed_photo
        if failed_images or failed_photos:
            first_err = str((failed_images or failed_photos)[0][1])[:200]
            _finish_task(task_id, "failed",
                         f"下载失败：成功 {done}/{dler._total or '?'} 张，失败 {len(failed_images)} 张，"
                         f"失败章节 {len(failed_photos)} 个。已保留原图，可重新下载。{first_err}")
            return

        _update_task(task_id, progress=99, message="正在合并 PDF…（准备图片）")
        try:
            chapters = dler.ordered_chapters(detail, dl_type)
            images = [path for _, paths in chapters for path in paths]
            pdf_path, pages = _build_pdf_for_task(
                opt, detail, dl_type, cfg, cancel_event, task_id, images)
        except _TaskCancelled:
            raise
        except Exception as exc:
            raise RuntimeError(f"PDF 生成失败：{exc}。已保留原图。") from exc

        outputs = [pdf_path]
        parts = [f"PDF（{pages} 页）"]
        warnings = []
        if cfg.get("zip"):
            _update_task(task_id, message="正在生成压缩包…")
            try:
                outputs.extend(_build_task_zips(opt, detail, dl_type, chapters, cfg, cancel_event))
            except _TaskCancelled:
                raise
            except Exception as exc:
                raise RuntimeError(f"PDF 已生成，但压缩包生成失败：{exc}。已保留原图。") from exc
            parts.append("压缩包")

        if cfg.get("cover") and not cancel_event.is_set():
            _update_task(task_id, message="正在保存封面…")
            try:
                album_id = detail.id if dl_type == "album" else detail.album_id
                outputs.append(_save_task_cover(dler.client, album_id, cfg.get("cache", True)))
                parts.append("封面")
            except Exception as exc:
                warnings.append(f"；封面保存失败：{exc}")

        # 进入不可中断的清理和导出阶段前最后检查取消，避免已删除原图却报告取消。
        with _tasks_lock:
            if cancel_event.is_set():
                raise _TaskCancelled("任务已取消")
            _cancel_events.pop(task_id, None)
        # 只核对当前任务产物，不按修改时间猜测，也不遍历所有历史文件。
        sizes = [os.path.getsize(path) for path in outputs]
        if any(size <= 0 for size in sizes):
            raise RuntimeError("生成的文件为空，已保留原图")
        total_size = sum(sizes)
        export_files = [os.path.relpath(p, DOWNLOAD_DIR).replace(os.sep, "/") for p in outputs]
        deleted = _delete_pdf_source_images(images)
        if deleted < len(images):
            warnings.append(f"；{len(images) - deleted} 张原图未能清理")
        _update_task(task_id, message=f"正在保存文件…（{len(outputs)} 个文件）")
        exported, export_warning = _export_files_to_user_folder(export_files)
        _finish_task(task_id, "done",
                     f"下载完成：成功 {done} 张，共 {len(outputs)} 个文件（{_fmt_size(total_size)}），"
                     f"已生成：{'、'.join(parts)}" + "".join(warnings)
                     + _export_note(exported, export_warning))
    except Exception as exc:
        if cancel_event.is_set():
            _finish_task(task_id, "cancelled", "已取消")
        else:
            traceback.print_exc()
            _finish_task(task_id, "failed", f"{type(exc).__name__}: {exc}")
    finally:
        _thread_local.task_id = None


# ---------- 缓存：封面 / 预览 / 缩略图 ----------
def _ensure_cover(album_id):
    path = os.path.join(_TMP_DIR, f"cover_{album_id}.jpg")
    if os.path.isfile(path) and os.path.getsize(path) > 0:
        return path
    with _lock_for(path):
        if os.path.isfile(path) and os.path.getsize(path) > 0:
            return path
        client = get_client()
        tmp = f"{path}.{uuid.uuid4().hex}.part"
        try:
            client.download_album_cover(album_id, tmp, size="")
            if os.path.isfile(tmp) and os.path.getsize(tmp) > 0:
                os.replace(tmp, path)
                return path
            raise RuntimeError("封面下载失败或为空")
        finally:
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass


def _ensure_preview_file(photo_id, index):
    """确保解密后的全尺寸 PNG 存在（存在即命中，不访问网络）"""
    path = os.path.join(_TMP_DIR, f"p_{photo_id}_{index}.png")
    if os.path.isfile(path) and os.path.getsize(path) > 0:
        return path
    with _lock_for(path):
        if os.path.isfile(path) and os.path.getsize(path) > 0:
            return path
        client = get_client()
        photo = client.get_photo_detail(photo_id)
        if index < 0 or index >= len(photo):
            raise IndexError("页码超出范围")
        img = photo[index]
        tmp = f"{path}.{uuid.uuid4().hex}.part.png"
        try:
            resp = client.get_jm_image(img.img_url)
            resp.transfer_to(tmp, scramble_id=img.scramble_id, decode_image=True,
                             img_url=img.img_url)
            if os.path.isfile(tmp) and os.path.getsize(tmp) > 0:
                os.replace(tmp, path)
                return path
            raise RuntimeError("预览图下载失败或为空")
        finally:
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass


def _ensure_thumb_file(photo_id, index):
    """缩略图由 Pillow 从已解密的 PNG 生成并缓存为 JPEG"""
    path = os.path.join(_TMP_DIR, f"p_{photo_id}_{index}_thumb.jpg")
    if os.path.isfile(path) and os.path.getsize(path) > 0:
        return path
    full = _ensure_preview_file(photo_id, index)
    with _lock_for(path):
        if os.path.isfile(path) and os.path.getsize(path) > 0:
            return path
        from PIL import Image
        tmp = f"{path}.{uuid.uuid4().hex}.part"
        try:
            with Image.open(full) as src:
                im = src.convert("RGB")
            w, h = im.size
            if w > _THUMB_MAX_WIDTH:
                nh = max(1, int(h * _THUMB_MAX_WIDTH / float(w)))
                im = im.resize((_THUMB_MAX_WIDTH, nh))
            if im.height > _THUMB_MAX_HEIGHT:
                im.thumbnail((_THUMB_MAX_WIDTH, _THUMB_MAX_HEIGHT))
            im.save(tmp, "JPEG", quality=82, optimize=True)
            os.replace(tmp, path)
            return path
        finally:
            if os.path.exists(tmp):
                try:
                    os.remove(tmp)
                except OSError:
                    pass


# ---------- 接口 ----------
@app.route("/")
def index():
    return "JMComic 独立版运行中"


@app.route("/api/album/<album_id>")
def api_album(album_id):
    try:
        client = get_client()
        album = client.get_album_detail(album_id)
        photos = [{"id": p.id, "title": p.title} for p in album]
        return jsonify({
            "id": str(album.id),
            "title": album.title,
            "author": album.author,
            "tags": getattr(album, "tags", []),
            "description": getattr(album, "description", ""),
            "photo_count": len(photos),
            "photos": photos,
        })
    except Exception as e:
        return jsonify({"error": str(e)}), 500


@app.route("/api/photo/<photo_id>")
def api_photo(photo_id):
    try:
        client = get_client()
        photo = client.get_photo_detail(photo_id)
        return jsonify({
            "id": str(photo.id),
            "title": photo.title,
            "album_id": str(photo.album_id),
            "image_count": len(photo),
        })
    except Exception as e:
        return jsonify({"error": str(e)}), 500


@app.route("/api/cover/<album_id>")
def api_cover(album_id):
    try:
        path = _ensure_cover(album_id)
        return send_file(path, mimetype="image/jpeg", max_age=86400, conditional=True)
    except Exception as e:
        return jsonify({"error": str(e)}), 500


@app.route("/api/preview/<photo_id>/<int:index>")
def api_preview(photo_id, index):
    try:
        if request.args.get("size") == "thumb":
            path = _ensure_thumb_file(photo_id, index)
            return send_file(path, mimetype="image/jpeg", max_age=86400, conditional=True)
        path = _ensure_preview_file(photo_id, index)
        return send_file(path, mimetype="image/png", max_age=86400, conditional=True)
    except IndexError:
        return jsonify({"error": "页码超出范围"}), 404
    except Exception as e:
        return jsonify({"error": str(e)}), 500


@app.route("/api/proxy", methods=["POST"])
def api_set_proxy():
    """设置中的代理变更后立即通知本地服务（查询/预览/下载都使用新代理）"""
    data = request.get_json(force=True, silent=True) or {}
    set_proxy(str(data.get("proxy", "")))
    return jsonify({"ok": True, "proxy": _CURRENT_PROXY})


@app.route("/api/download", methods=["POST"])
def api_download():
    global _queue_worker
    data = request.get_json(force=True, silent=True) or {}
    raw_id = str(data.get("id", "")).strip()
    dl_type = str(data.get("type", "album")).strip().lower() or "album"
    m = re.fullmatch(r"[pP]?(\d+)", raw_id)
    if not m:
        return jsonify({"error": "缺少或非法的漫画/章节 ID"}), 400
    if dl_type not in ("album", "photo"):
        return jsonify({"error": "type 只能是 album 或 photo"}), 400
    if raw_id[:1] in ("p", "P"):
        dl_type = "photo"
    jm_id = m.group(1)

    cfg = {
        "image_threads": _to_int(data.get("image_threads"), 4, 1, 8),
        "photo_threads": _to_int(data.get("photo_threads"), 2, 1, 4),
        "decode": _to_bool(data.get("decode"), True),
        "cache": _to_bool(data.get("cache"), True),
        "rule": str(data.get("rule", "") or ""),
        "client_type": (str(data.get("client_type", "api") or "api").strip().lower()
                        if str(data.get("client_type", "api")).strip().lower() in ("api", "html") else "api"),
        "retry_times": _to_int(data.get("retry_times", 5), 5, 0, 20),
        "proxy": str(data.get("proxy", "") or ""),
        # 4.4.0 起 PDF 固定生成、合并成功后自动清理原图：忽略客户端旧配置/旧客户端的关闭请求。
        "pdf": True,
        "pdf_password": str(data.get("pdf_password", "") or ""),
        "pdf_delete": True,
        "pdf_rule": str(data.get("pdf_rule", "") or ""),
        "zip": _to_bool(data.get("zip"), False),
        "zip_format": str(data.get("zip_format", "") or "标准ZIP"),
        "zip_password": str(data.get("zip_password", "") or ""),
        "zip_level": str(data.get("zip_level", "photo") or "photo"),
        # 原图清理已由 PDF 后的统一步骤接管，ZIP 插件不再自行删除原图。
        "zip_delete": False,
        "cover": _to_bool(data.get("cover"), False),
        "login": _to_bool(data.get("login"), False),
        "username": str(data.get("username", "") or ""),
        "password": str(data.get("password", "") or ""),
    }

    # 参数校验：避免弱默认密码、不支持的格式和异常选项
    if cfg["zip"] and cfg["zip_format"] not in ("标准ZIP", "加密ZIP(AES)"):
        if cfg["zip_format"] == "7z":
            return jsonify({"error": "安卓版暂不支持 7z 压缩，请选择标准 ZIP 或加密 ZIP(AES)"}), 400
        return jsonify({"error": "不支持的压缩格式"}), 400
    if cfg["zip"] and cfg["zip_format"] == "加密ZIP(AES)" and not cfg["zip_password"].strip():
        return jsonify({"error": "加密 ZIP(AES) 必须设置压缩密码"}), 400
    if cfg["zip_level"] not in ("photo", "album"):
        cfg["zip_level"] = "photo"
    if cfg["rule"] not in ("Bd_Aauthoroname_Pname", "Bd_Aidoname_Pname"):
        cfg["rule"] = "Bd_Aauthoroname_Pname"
    if cfg["login"] and (not cfg["username"].strip() or not cfg["password"]):
        return jsonify({"error": "已启用登录，但用户名或密码为空"}), 400

    # 代理设置全局生效（下载与预览）
    set_proxy(cfg.get("proxy", ""))

    task_id = f"{dl_type}:{jm_id}"
    cancel_event = threading.Event()
    with _tasks_lock:
        old = _tasks.get(task_id)
        if old is not None and old.get("active"):
            return jsonify({"error": "该任务正在排队或下载中，请先等待完成或取消", "id": task_id}), 400
        _cancel_events[task_id] = cancel_event
        _tasks[task_id] = {
            "id": task_id, "type": dl_type, "status": "pending",
            "progress": 0, "message": "排队中", "start_time": time.time(),
            "pdf": cfg["pdf"], "zip": cfg["zip"],
            "active": True, "done": 0, "total": 0,
            "cancel_requested": False,
        }

        _pending_tasks[task_id] = (jm_id, dl_type, cfg, cancel_event)
        if _queue_worker is None:
            _queue_worker = threading.Thread(target=_drain_download_queue,
                                             daemon=True, name="jm-queue")
            try:
                _queue_worker.start()
            except RuntimeError as exc:
                _queue_worker = None
                _pending_tasks.pop(task_id)
                _finish_task(task_id, "failed", f"无法启动下载线程：{exc}")
                return jsonify({"error": "无法启动下载线程，请重试"}), 503
    return jsonify({"ok": True, "id": task_id})


@app.route("/api/cancel/<task_id>", methods=["POST"])
def api_cancel(task_id):
    with _tasks_lock:
        t = _tasks.get(task_id)
        if t is not None and t.get("active"):
            ev = _cancel_events.get(task_id)
            if ev is None:
                return jsonify({"error": "正在保存最终文件，无法取消"}), 409
            t["cancel_requested"] = True
            ev.set()
            if _pending_tasks.pop(task_id, None) is not None:
                _finish_task(task_id, "cancelled", "已取消（排队中）")
            else:
                t.update(status="cancelled", message="正在取消…")
            return jsonify({"ok": True})
    return jsonify({"error": "任务不存在或已结束"}), 400


@app.route("/api/tasks")
def api_tasks():
    with _tasks_lock:
        tasks = [dict(t) for t in _tasks.values()]
    # 进行中的在前，其次按创建时间倒序
    tasks.sort(key=lambda t: (0 if t.get("active") else 1, -float(t.get("start_time") or 0)))
    return jsonify(tasks)


@app.route("/api/files")
def api_files():
    files = []
    for rel, full in _walk_download_files():
        try:
            st = os.stat(full)
            files.append({"path": rel.replace(os.sep, "/"), "size": st.st_size,
                          "time": int(st.st_mtime)})
        except OSError:
            pass
    files.sort(key=lambda f: f["path"].lower())
    return jsonify({"base": DOWNLOAD_DIR, "files": files})


@app.route("/api/file")
def api_file():
    rel = request.args.get("path", "")
    full = _safe_download_path(rel)
    if full is None:
        return jsonify({"error": "路径非法"}), 403
    if os.path.isfile(full):
        return send_file(full)
    return jsonify({"error": "文件不存在"}), 404


@app.route("/api/delete", methods=["POST"])
def api_delete():
    """删除已下载的文件或文件夹（支持单个图片/整个漫画目录）"""
    data = request.get_json(force=True, silent=True) or {}
    rel = (data.get("path") or "").strip()
    if not rel:
        return jsonify({"error": "缺少 path"}), 400
    full = _safe_download_path(rel)
    if full is None:
        return jsonify({"error": "路径非法"}), 403
    try:
        if os.path.isdir(full):
            shutil.rmtree(full)
            return jsonify({"ok": True, "deleted": rel})
        if os.path.isfile(full):
            os.remove(full)
            return jsonify({"ok": True, "deleted": rel})
        return jsonify({"error": "路径不存在"}), 404
    except OSError as e:
        return jsonify({"error": f"删除失败: {e}"}), 500


# ---------- 启动 ----------
def create_server(port=0):
    """先绑定再交给 Kotlin，避免固定端口冲突和先探测再绑定之间的竞态。"""
    from werkzeug.serving import WSGIRequestHandler, make_server

    class LocalHandler(WSGIRequestHandler):
        def log_request(self, code="-", size="-"):
            if isinstance(code, int) and code >= 400:
                self.log_error("HTTP %s %s", self.command, code)

    if DOWNLOAD_DIR is None:
        set_download_dir(os.path.join(os.path.expanduser("~"), "downloads"))
    # 仅记录引擎和业务日志。高频任务/文件轮询不应无限追加访问记录。
    # 日志目录独立于下载目录（downloads 的上一级）
    try:
        log_dir = os.path.join(os.path.dirname(DOWNLOAD_DIR), "logs")
        os.makedirs(log_dir, exist_ok=True)
        log_path = os.path.join(log_dir, "error.log")
        _log_file = open(log_path, "w", encoding="utf-8", buffering=1)
        sys.stdout = _log_file
        sys.stderr = _log_file
        print(f"===== JMComic 独立版启动 {time.strftime('%Y-%m-%d %H:%M:%S')} =====")
    except Exception:
        pass
    _clean_tmp_dir()
    return make_server("127.0.0.1", port, app, threaded=True, request_handler=LocalHandler)


def start(port=5000):
    """保留桌面脚本的启动入口。Android 直接使用 create_server。"""
    with create_server(port) as server:
        server.serve_forever()
