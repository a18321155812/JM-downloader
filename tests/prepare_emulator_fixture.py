from pathlib import Path
import shutil

# 仅复制编译所需源码和 Gradle 配置，不继承发布签名、用户文件或主工程产物。
root = Path(__file__).resolve().parents[1]
target = root / "build" / "fixture441"
for file in ["build.gradle.kts", "gradle.properties", "settings.gradle.kts", "local.properties",
             "app/build.gradle.kts", "app/proguard-rules.pro"]:
    (target / file).parent.mkdir(exist_ok=True, parents=True)
    shutil.copy2(root / file, target / file)
shutil.copytree(root / "app/src/main", target / "app/src/main", dirs_exist_ok=True)
gradle = target / "app/build.gradle.kts"
gradle.write_text(gradle.read_text("utf-8").replace('applicationIdSuffix = ".debug"',
                                                'applicationIdSuffix = ".uitest"'), encoding="utf-8")
source = target / "app/src/main/python/main.py"
with source.open("a", encoding="utf-8") as f:
    f.write('''

# Isolated emulator fixture. No live client is used.
from jmcomic.jm_entity import JmAlbumDetail
from PIL import Image, ImageDraw

def _fixture_page(path, page, size=(420, 600)):
    im = Image.new("RGB", size, ("#19545b", "#3d396e", "#57263b", "#13436b")[page % 4])
    pen = ImageDraw.Draw(im)
    pen.ellipse((50, 60, 300, 310), fill="#ffc777")
    pen.polygon([(0, 515), (170, 210), (420, 510), (420, 600), (0, 600)], fill="#80bfa5")
    pen.polygon([(0, 470), (320, 305), (420, 430), (420, 600), (0, 600)], fill="#175065")
    for i in range(page + 1):
        pen.rounded_rectangle((35 + 54*i, 525, 68 + 54*i, 558), 6, fill="white")
    im.save(path, "PNG" if path.endswith(".png") else "JPEG")


class _FixtureResponse:
    def __init__(self, url):
        self.url = url

    def transfer_to(self, path, **kwargs):
        _fixture_page(path, 0 if self.url.endswith("/2.jpg") else 1)


class _FixtureClient:
    def get_album_detail(self, album_id):
        if str(album_id) == "999":
            time.sleep(8)
        return JmAlbumDetail(
            3210, 123, "离线样本", [("123", "1", "第一章"), ("124", "2", "第二章")],
            4, "", "", "", "", 0, [], [], ["离线测试"], [],
        )

    def get_photo_detail(self, photo_id):
        photo = next(p for p in self.get_album_detail("3210") if p.id == photo_id)
        self.check_photo(photo)
        return photo

    def check_photo(self, photo):
        photo.page_arr = ["2.jpg", "10.jpg"]
        photo.data_original_domain = "localhost"

    def download_by_image_detail(self, image, path, **kwargs):
        time.sleep(1.5)
        _fixture_page(path, 2 * (int(image.from_photo.id) - 123) + int(image.img_file_name == "10"))

    def get_jm_image(self, url):
        return _FixtureResponse(url)

    def download_album_cover(self, album_id, path, size):
        _fixture_page(path, 2)


_init_image_domains = lambda: None
get_client = _FixtureClient
_AndroidDownloader.create_client = lambda self: get_client()
''')
print(target)
