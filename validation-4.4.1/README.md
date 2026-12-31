# JMComic 4.4.1 构建与 Android 15 模拟器实测

**2026-12-31** · [签名发布包](../JMComicApp_v4.4.1.apk) · [校验值](SHA256SUMS.txt) · [构建记录](build.txt) · [Lint](lint.txt) · [离线回归结果](unittest.txt)

正式版与测试包使用不同包名。正式版走正常的网络客户端。独立测试包使用合成图片验证流程，避免依赖线上资源。已检查发布 APK 内嵌的 Python 字节码，不含测试客户端。

## 正式版

| 项目 | 结果 |
| --- | --- |
| 安装包 | com.jmcomic.app，versionCode 441，versionName 4.4.1 |
| 大小 | 原版 48,215,737 字节，现为 45,464,501 字节，减少 2,751,236 字节（5.71%） |
| 签名和对齐 | apksigner 验证 APK v2 签名通过，证书与原版相同。zipalign -c -P 16 4 通过 |
| 目标设备 | 最低 API 26，目标 API 35。包含 arm64-v8a 和 x86_64 |
| 构建 | Gradle 8.14.5、AGP 8.13.2、JDK 21、Python 3.13、Chaquopy 17.0.0。Release 和 Debug 均成功，Release 启用 R8 和资源压缩 |
| Lint | 0 错误，3 个警告。保留现有 targetSdk 35、compileSdk 35 和 mipmap-anydpi-v26 目录。Gradle 还报告了与 9.0 有关的弃用提示 |
| 测试环境 | Android 15 AOSP API 35，x86_64，1080 × 2160，AEHD 硬件加速 |
| 安装升级 | 在临时模拟器安装原版 4.4.0，改为深色主题、图片并发数 6，再以 adb install -r 覆盖升级到最终 APK。两项设置均保留 |
| 界面 | 空输入显示校验提示。输入 `003210 3210 P0123 p123` 识别为一本、一章。弹出键盘后可切页。任务与文件列表正常响应，[旋转屏幕](48-landscape.png)和[从后台返回](49-back.png)后输入仍在 |
| 服务 | Debug 与 Release 可同时运行。在临时设备将 dataSync 超时缩短为 5 秒，系统实际触发超时。服务退出后返回应用，进程号不变，前台服务恢复，[任务页](50-resume.png)正常响应。测试结束已恢复系统配置。[系统记录](timeout.txt) |

下图依次为升级前、升级后、键盘弹出、浅色主题。模拟器使用 UTC，截图显示的时钟与 Windows 本地时间相差 8 小时。

![升级前后及界面检查](release.png)

## 独立测试包的完整流程

包名为 `com.jmcomic.app.uitest`。测试客户端替换外部网络数据，界面、内嵌 Python 服务、任务队列、PDF 渲染、ZIP 写入和系统文件夹授权均在模拟器中运行。

1. 在设置中通过系统文件夹选择器授权 JM441Out，启用标准 ZIP 和每章打包。
2. 输入 3210，显示两章。检查封面、缩略图、第一页和下一页。另用延时样本 999 检查取消查询，响应延迟结束后旧结果未重新出现。
3. 点击下载整本。任务显示成功 4 张、PDF 4 页、保存 3 个文件。文件页可展开查看三个副本。再次导出到同一文件夹后没有重复文件。
4. 拉取模拟器导出的 [PDF](3210_离线样本.pdf)、[第一章 ZIP](123_第一章.zip) 和 [第二章 ZIP](124_第二章.zip)。两份压缩包 CRC 检查通过，各含 2.jpg 和 10.jpg。按章序及页码自然序读取后，PDF 四页内嵌 JPEG 与 ZIP 对应图片逐字节一致，四张图互不相同，均可解码。
5. [删除应用目录的第一章 ZIP](18-deleted.png) 后，应用目录剩两个文件。外部目录仍有三个文件，逐字节复核未变化。

![查询、翻页、合并与保存](fixture.png)

## 重跑

在项目根目录使用 PowerShell。桌面回归环境需要 jmcomic 2.7.0、Flask、Pillow、pypdf、pyzipper 等项目依赖。构建所需 Python 解释器和 SDK 路径见[项目说明](../README.md)。Gradle 的离线参数不控制 Chaquopy 的 pip 下载，首次构建可能仍需联网。

```powershell
python -B -X utf8 -m unittest discover -s tests -v
.\gradlew.bat --offline :app:assembleRelease :app:lintRelease :app:assembleDebug
python -B -X utf8 tests/prepare_emulator_fixture.py
.\gradlew.bat --offline -p build/fixture441 :app:assembleDebug
```

独立测试包在 `build/fixture441/app/build/outputs/apk/debug/app-debug.apk`。其构建脚本只向独立的 build 子目录写入测试客户端。18 项离线测试覆盖目录规则、缺页保护和缓存重试、队列与取消、PDF 合并、加密 PDF 和 ZIP、分章与整本打包、输出中断等。

## 验证边界

真机已连接在线漫画源并完成 p104789 查询、预览、PDF、ZIP 和打开流程。未测试实际账号登录和外部代理。系统超时验证了模拟器服务停止与恢复，没有测试进程被回收后自动续传。外部文件夹沿用覆盖同名文件的行为，若存储设备在写入中断开，外部副本可能不完整，应用内成品仍保留。

## 真机补测

设备是 vivo V2505A（Android 17 / API 37 / arm64-v8a），通过无线 ADB 192.168.3.15:36257 安装正式 com.jmcomic.app 4.4.1。由于手机原有 4.4.0 使用另一套签名，按用户确认卸载旧包后安装，旧 App 私有数据因此清除。

- 首页、本地服务、空输入校验、章节查询均通过。
- 真实查询 p104789 成功，返回 32 张图片。
- 预览成功加载第 1 页，翻到第 2 页成功，缩略图列表显示 32 页。
- 首次下载完成显示 “成功 32 张，共 1 个文件（15.0 MB），已生成：PDF（32 页）”。点击文件页中的 PDF，系统打开方式选择器正常出现，用户确认 PDF 可以打开。
- 开启“下载完成后压缩”并选择标准 ZIP 后，第二次缓存下载显示 “成功 32 张，共 2 个文件（29.9 MB），已生成：PDF（32 页）、压缩包”。文件页显示 PDF 15.0 MB 与 ZIP 14.9 MB。
- 前台服务保持运行，日志中无 FATAL EXCEPTION 或应用崩溃记录。
- phone-*.png 和对应 XML 保存在本目录，包含启动、查询、预览翻页、任务进度、文件页和 ZIP 结果。

第一次 ZIP 尝试只生成 PDF，是因为自动点击没有真正切换开关。核对开关状态后重新开启并复测成功，不能视为程序故障。

