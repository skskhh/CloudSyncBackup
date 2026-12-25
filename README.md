# 多源云备份中心 CloudSyncBackup (v2.3)

原生 Android（Kotlin + Material 3 清爽云盘蓝）本地与多协议云存储文件管理 + 定时差分备份应用，可直接用 Android Studio 打开并一键编译运行。

## 界面预览

> 以下截图由 Android Layoutlib（Paparazzi）基于项目真实布局、主题与 Adapter 资源渲染，并填入演示数据生成。

| 存储首页（浅色） | 存储首页（深色） | 文件浏览器 |
| :---: | :---: | :---: |
| ![存储首页浅色](screenshots/home_light.png) | ![存储首页深色](screenshots/home_dark.png) | ![文件浏览器](screenshots/file_browser.png) |
| **远端存储列表** | **备份中心** | **添加远端存储** |
| ![远端存储列表](screenshots/remote_list.png) | ![备份中心](screenshots/backup_center.png) | ![添加远端存储](screenshots/add_remote.png) |

## 核心功能

- **Material 3 清爽蓝 UI 与全屏沉浸式体验**：支持浅色/深色主题无白边切换、本机存储容量仪表卡、列表 / 3 列宫格视图切换、圆角缩略图、内嵌实时搜索、胶囊面包屑与权限健康自检卡片。

- **本地文件管理**：浏览、搜索、按目录记忆排序与滚动锚点、多选复制/移动/重命名/删除、压缩为 `.zip`、解压 `.zip`/`.7z`/`.rar`/`.tar(.gz/.bz2)`（含 Zip Slip 路径穿越防护）、分享、目录递归大小统计、图片/视频/APK 图标缩略图。
- **远端多协议存储**：
  - **SFTP**：支持域名/IP + 密码或 PEM 私钥登录，支持首次连接 **TOFU 主机公钥指纹（SHA-256）弹窗确认**及指纹变更预警。
  - **WebDAV**：流式分块上传（64KB 缓冲，支持 5GB+ 大文件无内存溢出）与服务端原子 `COPY`/`MOVE`。
  - **S3 / MinIO**：支持指定单桶或浏览全部存储桶，可切换 `Path-Style`（MinIO 默认）与 `Virtual-Hosted Style`（阿里云 OSS / AWS S3 等），支持虚拟目录递归重命名与分片流式上传。
- **内置多媒体与文档查看器**：文本在线编辑保存（含未保存退出保护与二进制检测）、图片缩放翻页查看、PDF 原生渲染查看、压缩包内免解压目录浏览、音视频播放（本地直读，WebDAV/S3 支持流式播放）。
- **按连接可配置的远端缓存**：在远端存储菜单「缓存策略」中可按文件类型开启持久化预览缓存与缩略图缓存，支持容量上限 LRU 自动淘汰、原子写入与远端变更自动失效。
- **定时计划备份**：
  - 支持 **单向增量复制**（仅上传/下载新增与修改文件，不删目标文件）与 **单向镜像同步**（额外清理目标端多余文件及空目录）。
  - 基于 Room `sync_records` 基线快照进行差分比对，支持上万文件分批清理，重启自动恢复调度。
  - 兼容 Android 12–14+ 后台限制：授予精确闹钟权限时通过 `AlarmManager` + `dataSync` 前台服务准点执行；未授权时自动通过 `WorkManager` 带网络约束平稳执行。
- **凭据与隐私安全**：所有远端密码、SSH 私钥与 SecretKey 均通过 Android Keystore (`AES-256-GCM`) 加密存储于本地数据库，并禁用系统云备份导出。

## 如何打开 / 编译

1. 用 **Android Studio（建议 Koala 或更新版本，JDK 17）** 打开项目根目录。
2. 等待 Gradle 8.7 Sync 完成后，点击 **Run ▶** 即可安装到模拟器或真机（`minSdk 26` / Android 8.0 及以上，`targetSdk 34`）。
3. 生成 APK：`Build → Build Bundle(s) / APK(s) → Build APK(s)`。

## 项目结构说明

```
app/src/main/java/com/cloudsync/backup/
├── backup/          差分备份引擎、BackupTaskRunner、AlarmManager + WorkManager 调度、前台服务
├── transfer/        跨端粘贴管理器（自覆盖/子目录保护、临时文件保护）、按作用域隔离的 ActiveIoRegistry
├── data/
│   ├── archive/     统一压缩包读取接口（zip/7z/rar/tar.gz/tar.bz2）与 ArchiveSecurity 防路径穿越
│   ├── cache/       远端预览与缩略图缓存管理（SHA-256 命名、原子落盘、LRU 容量淘汰）
│   ├── db/          Room 数据库（含显式 Migration 与凭据自动加解密 DAO）
│   ├── model/       文件与任务枚举模型
│   └── storage/     统一 StorageClient 接口、共享连接池及 Local/SFTP(TOFU)/WebDAV/S3 实现
├── ui/
│   ├── home/        存储源首页与远端缓存策略配置
│   ├── browser/     文件浏览器（FileBrowserActivity + ViewModel + 弹窗/归档 Helper + 局部刷新 Adapter）
│   ├── backup/      备份中心、任务编辑与运行日志
│   ├── remote/      添加/编辑远程连接（含 SFTP 指纹确认与 S3 Path-Style 开关）
│   ├── transfer/    粘贴进度页
│   ├── common/      生命周期安全的粘贴进度弹窗与 SFTP 主机指纹确认弹窗
│   └── viewer/      文本编辑器、图片/PDF/压缩包查看器、音视频播放器
└── util/            Android Keystore 加解密 (SecretCipher)、APK 图标加载、剪贴板与格式化工具
```
