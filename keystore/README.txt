JMComic 4.1.0 发布签名说明

本目录中的 jmcomic-release.jks 是为本次 4.1.0 独立版全新生成的 RSA 2048 位发布签名密钥（有效期 10000 天）。
签名配置从项目根目录的 keystore.properties 读取（storeFile / storePassword / keyAlias / keyPassword）。
这样打包出来的 release APK 是正式签名、可直接安装覆盖升级，而不是调试签名。

如要公开分发或上架应用商店，建议换成你自己保管的签名密钥，并妥善保存该密钥和密码（丢失后将无法覆盖升级）。
请勿把 keystore.properties 和 .jks 提交到公开代码仓库。
