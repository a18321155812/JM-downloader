"""Offline regression checks. Run python -B -m unittest discover -s tests -v."""
import io
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from PIL import Image
from pypdf import PdfReader

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "app/src/main/python"))
import main as backend
from jmcomic.jm_entity import JmAlbumDetail
from jmcomic.jm_option import DirRule


class LocalClient:
    """Replace network I/O only. Keep jmcomic's downloader, threads and real file paths."""

    def __init__(self):
        self.album = JmAlbumDetail(
            3210, 123, "测试", [("123", "1", "第一章"), ("124", "2", "第二章")],
            4, "", "", "", "", 0, [], [], ["作者"], [],
        )
        self.downloads = []
        self.fail_page = None

    def get_album_detail(self, _id):
        return self.album

    def get_photo_detail(self, photo_id):
        return next(p for p in self.album if p.id == photo_id)

    def check_photo(self, photo):
        photo.page_arr = ["2.jpg", "10.jpg"]
        photo.data_original_domain = "localhost"

    def download_by_image_detail(self, image, path, **kwargs):
        if self.fail_page == image.img_file_name:
            raise OSError("模拟中断")
        self.downloads.append(Path(path))
        width = int(image.from_photo.id) + int(image.img_file_name)
        Image.new("RGB", (width, 64), "white").save(path)

    def download_album_cover(self, album_id, path, size):
        Image.new("RGB", (40, 50), "white").save(path)


class BackendTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name).resolve()
        backend.set_download_dir(str(self.folder))
        self.client = LocalClient()
        self.exports = []
        self.api = backend.app.test_client()
        self.headers = {"X-JM-Token": backend.get_token()}
        with backend._tasks_lock:
            backend._tasks.clear()
            backend._cancel_events.clear()
        self.enterContext(patch.object(backend.JmModuleConfig, "FLAG_ENABLE_JM_LOG", False))
        self.enterContext(patch.object(backend, "_init_image_domains"))
        self.enterContext(patch.object(backend._AndroidDownloader, "create_client", return_value=self.client))
        self.enterContext(patch.object(backend, "_export_files_to_user_folder",
                                       side_effect=lambda paths: (self.exports.extend(paths) or 0, "")))
        self.logs = io.StringIO()
        self.enterContext(redirect_stdout(self.logs))
        self.enterContext(redirect_stderr(self.logs))

    def post(self, path, **data):
        return self.api.post("/api/" + path, json=data, headers=self.headers)

    def wait_for(self, task_id):
        for _ in range(500):
            tasks = self.api.get("/api/tasks", headers=self.headers).get_json()
            task = next(t for t in tasks if t["id"] == task_id)
            if not task["active"]:
                return task
            time.sleep(0.01)
        self.fail("任务未结束：" + str(task))

    def submit(self, jm_id="3210", **options):
        response = self.post("download", id=jm_id, **options)
        self.assertEqual(200, response.status_code, response.get_json())
        return self.wait_for(response.get_json()["id"])

    def test_directory_rules_used_by_jmcomic(self):
        photo = self.client.album[0]
        for rule in ("Bd_Aauthoroname_Pname", "Bd_Aidoname_Pname"):
            with self.subTest(rule=rule):
                opt = backend._build_download_option({"rule": rule})
                actual = opt.decide_image_save_dir(photo, ensure_exists=False)
                expected = DirRule(rule, str(self.folder)).decide_image_save_dir(photo.from_album, photo)
                self.assertEqual(expected, actual)

    def test_album_pdf_only_has_requested_pages_and_exports_no_stale_files(self):
        photo = self.client.album[0]
        opt = backend._build_download_option({})
        chapter = Path(opt.decide_image_save_dir(photo))
        extra = chapter / "8.jpg"
        Image.new("RGB", (50, 100)).save(extra)
        (chapter / "notes.txt").write_text("留存", encoding="utf-8")
        with patch.object(backend, "_walk_download_files", wraps=backend._walk_download_files) as walk:
            task = self.submit(pdf=False, pdf_delete=False)
        self.assertEqual("done", task["status"], task["message"])
        result = self.folder / "3210_测试.pdf"
        pages = PdfReader(str(result)).pages
        self.assertEqual([125, 133, 126, 134], [int(p.mediabox.width / 0.75) for p in pages])
        self.assertTrue(extra.exists())
        self.assertEqual([result.name], self.exports)
        self.assertEqual(0, walk.call_count, "完成任务不应递归扫描全部历史文件")
        self.assertTrue(all(not p.exists() for p in self.client.downloads))

    def test_partial_failure_preserves_old_pdf_and_retry_uses_cache(self):
        previous = self.folder / "3210_第一章.pdf"
        previous.write_bytes(b"previous")
        self.client.fail_page = "10"
        task = self.submit("p123")
        self.assertEqual("failed", task["status"], task["message"])
        self.assertIn("失败", task["message"])
        self.assertEqual(b"previous", previous.read_bytes())
        self.assertEqual([], self.exports)
        self.assertTrue(self.client.downloads[0].exists())
        self.client.fail_page = None
        task = self.submit("p123")
        self.assertEqual("done", task["status"], task["message"])
        self.assertEqual(2, len(PdfReader(str(previous)).pages))
        self.assertEqual(2, len(self.client.downloads))
        self.assertFalse(self.client.downloads[0].exists())

    def test_album_zip(self):
        task = self.submit(zip=True, zip_level="album", cover=True)
        self.assertEqual("done", task["status"], task["message"])
        [archive] = self.folder.glob("*.zip")
        with ZipFile(archive) as data:
            self.assertEqual({"第一章/2.jpg", "第一章/10.jpg", "第二章/2.jpg", "第二章/10.jpg"},
                             set(data.namelist()))
            self.assertIsNone(data.testzip())
        self.assertCountEqual([archive.name, "3210_测试.pdf", "3210/cover.jpg"], self.exports)

    def test_per_chapter_zip(self):
        task = self.submit(zip=True, zip_level="photo")
        self.assertEqual("done", task["status"], task["message"])
        archives = list(self.folder.glob("*.zip"))
        self.assertEqual(2, len(archives))
        for archive in archives:
            with ZipFile(archive) as data:
                self.assertEqual({"2.jpg", "10.jpg"}, set(data.namelist()))
                self.assertIsNone(data.testzip())
        self.assertCountEqual([a.name for a in archives] + ["3210_测试.pdf"], self.exports)

    def test_single_photo_with_album_zip_preference(self):
        task = self.submit("p123", zip=True, zip_level="album", cover=True)
        self.assertEqual("done", task["status"], task["message"])
        [archive] = self.folder.glob("*.zip")
        with ZipFile(archive) as data:
            self.assertEqual({"2.jpg", "10.jpg"}, set(data.namelist()))
        self.assertCountEqual([archive.name, "3210_第一章.pdf", "3210/cover.jpg"], self.exports)

    def test_unrelated_recent_zip_cannot_hide_failure(self):
        from jmcomic.jm_plugin import ZipPlugin
        old = self.folder / "previous.zip"
        old.write_bytes(b"previous")
        with patch.object(ZipPlugin, "open_zip_file", side_effect=OSError("模拟存储空间不足")):
            task = self.submit("p123", zip=True)
        self.assertEqual("failed", task["status"], task["message"])
        self.assertIn("压缩包", task["message"])
        self.assertTrue(all(p.exists() for p in self.client.downloads))
        self.assertEqual([], self.exports)
        self.assertEqual(b"previous", old.read_bytes())
        self.assertEqual([], list((self.folder / ".tmp").iterdir()))

    def test_bad_cache_entry_is_redownloaded(self):
        chapter = Path(backend._build_download_option({}).decide_image_save_dir(self.client.album[0]))
        (chapter / "2.jpg").touch()
        page = chapter / "10.jpg"
        Image.new("RGB", (100, 100), "red").save(page)
        page.write_bytes(page.read_bytes()[:-8])
        task = self.submit("p123")
        self.assertEqual("done", task["status"], task["message"])
        self.assertEqual(2, len(self.client.downloads))
        self.assertEqual(2, len(PdfReader(str(self.folder / "3210_第一章.pdf")).pages))

    def test_truncated_jpeg_cannot_replace_previous_pdf(self):
        previous = self.folder / "3210_第一章.pdf"
        previous.write_bytes(b"old")
        original_download = self.client.download_by_image_detail

        def interrupted_download(image, path, **kwargs):
            original_download(image, path, **kwargs)
            page = Path(path)
            page.write_bytes(page.read_bytes()[:-15])

        self.client.download_by_image_detail = interrupted_download
        task = self.submit("p123")
        self.assertEqual("failed", task["status"], task["message"])
        self.assertEqual(b"old", previous.read_bytes())
        self.assertTrue(all(path.exists() for path in self.client.downloads))
        self.assertEqual([], self.exports)

    def test_chinese_filename_is_truncated_by_utf8_bytes(self):
        task = self.submit("p123", pdf_rule="作品名" * 100)
        self.assertEqual("done", task["status"], task["message"])
        [output] = self.folder.glob("*.pdf")
        self.assertLessEqual(len(output.name.encode("utf-8")), 255)
        self.assertNotIn("\ufffd", output.name)

    def test_failed_cover_is_not_exported_or_reported_as_successful(self):
        self.client.download_album_cover = unittest.mock.Mock(side_effect=OSError("不可用"))
        task = self.submit("p123", cover=True)
        self.assertEqual("done", task["status"], task["message"])
        self.assertIn("封面保存失败", task["message"])
        self.assertEqual(["3210_第一章.pdf"], self.exports)

    def test_zip_write_interruption_preserves_existing_archives(self):
        previous = self.folder / "123_第一章.zip"
        previous.write_bytes(b"original")
        write = ZipFile.write

        def interrupt(archive, path, entry):
            if "第二章" in path:
                raise OSError("写入中断")
            return write(archive, path, entry)

        with patch.object(ZipFile, "write", interrupt):
            task = self.submit(zip=True)
        self.assertEqual("failed", task["status"], task["message"])
        self.assertEqual(b"original", previous.read_bytes())
        self.assertTrue(all(p.exists() for p in self.client.downloads))
        self.assertEqual([], list((self.folder / ".tmp").iterdir()))

    def test_zip_and_pdf_with_configured_passwords(self):
        import pyzipper
        password = "local-test"
        task = self.submit("p123", zip=True, zip_format="加密ZIP(AES)",
                           zip_password=password, pdf_password=password)
        self.assertEqual("done", task["status"], task["message"])
        [archive] = self.folder.glob("*.zip")
        with pyzipper.AESZipFile(archive) as data:
            data.setpassword(password.encode())
            self.assertEqual({"2.jpg", "10.jpg"}, set(data.namelist()))
            self.assertIsNone(data.testzip())
        result = PdfReader(str(self.folder / "3210_第一章.pdf"), password=password)
        self.assertTrue(result.is_encrypted)
        self.assertEqual(2, len(result.pages))

    def test_cancel_during_pdf(self):
        previous = self.folder / "3210_第一章.pdf"
        previous.write_bytes(b"original")
        writer = backend._write_pdf_from_images

        def request_cancellation(images, path, progress, event):
            def on_progress(index, count):
                progress(index, count)
                self.assertEqual(200, self.post("cancel/photo:123").status_code)
            return writer(images, path, on_progress, event)

        with patch.object(backend, "_write_pdf_from_images", request_cancellation):
            task = self.submit("p123")
        self.assertEqual("cancelled", task["status"], task["message"])
        self.assertEqual(b"original", previous.read_bytes())
        self.assertTrue(all(p.exists() for p in self.client.downloads))
        self.assertEqual([], list((self.folder / ".tmp").iterdir()))

    def test_mixed_pdf_consumes_only_one_converted_page_at_a_time(self):
        out = self.folder / "test.pdf"
        pages = []
        for i in range(3):
            path = self.folder / f"{i}.png"
            Image.new("RGBA", (12 + i, 24)).save(path)
            pages.append(str(path))
        active = []

        def record_space(_i, _n):
            active.append(len(list(self.folder.rglob("conv_*.jpg"))))

        self.assertEqual(3, backend._write_pdf_from_images(pages, str(out), record_space))
        self.assertLessEqual(max(active), 1)
        self.assertEqual(3, len(PdfReader(str(out)).pages))


    def test_unknown_album_total_is_accumulated(self):
        self.client.album.page_count = 0
        task = self.submit()
        self.assertEqual("done", task["status"], task["message"])
        self.assertEqual((4, 4, 100), (task["done"], task["total"], task["progress"]))

    def test_preview_locks_are_reused_only_while_needed(self):
        first = backend._lock_for("first")
        self.assertIs(first, backend._lock_for("first"))
        for i in range(100):
            with backend._lock_for(str(i)):
                pass
        self.assertLessEqual(len(backend._cache_locks), 1)

    def test_fifo_cancellation_and_resubmission(self):
        first_running, release = threading.Event(), threading.Event()
        order = []

        def blocked_get(jm_id):
            order.append(jm_id)
            if jm_id == "1":
                first_running.set()
                release.wait(5)
            return self.client.album

        self.client.get_album_detail = blocked_get
        try:
            self.post("download", id="1")
            self.assertTrue(first_running.wait(2))
            for jm_id in ("2", "3", "4"):
                self.assertEqual(200, self.post("download", id=jm_id).status_code)
            self.assertEqual(400, self.post("download", id="2").status_code)
            self.assertEqual(200, self.post("cancel/album:3").status_code)
            cancelled = self.wait_for("album:3")
            self.assertEqual("cancelled", cancelled["status"])
            self.assertEqual(200, self.post("download", id="3").status_code)
            self.assertEqual(200, self.post("cancel/album:1").status_code)
        finally:
            release.set()
            for key in list(backend._tasks):
                self.wait_for(key)
        self.assertEqual(["1", "2", "4", "3"], order)
        self.assertEqual("cancelled", self.wait_for("album:1")["status"])
        self.assertFalse(backend._cancel_events)


if __name__ == "__main__":
    unittest.main()
