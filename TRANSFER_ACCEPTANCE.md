# 跨存储复制粘贴 — 验收说明

针对进度条/丢文件/假网速/取消半成品等问题的修复说明，对应验收标准。

## 1. 进度回调挂在真实网络/磁盘写入上

| 后端 | 实现 | 进度何时推进 |
|------|------|----------------|
| Local | `FileOutputStream` + `StreamCopy`（64KB 缓冲） | 每次 `write`+`flush` 到磁盘后 |
| SFTP | `ChannelSftp.put` 的真实 `OutputStream`，或同端 copy 的 `ch.put` | 写入 SFTP 流之后 |
| WebDAV | **自建 OkHttp PUT** + `RequestBody.writeTo(BufferedSink)` | 每次 `sink.write`+`flush` 之后（真实 HTTP 发送路径） |
| S3 | MinIO `putObject(stream, size, partSize=8MB)` | SDK 从流中读走 chunk 并送入 multipart 上传管线时 |

**已删除（禁止）：**

- `PipedOutputStream` / `PipedInputStream`
- `pipedIn.readBytes()` 整文件进 `ByteArray` 再 `sardine.put(byte[])`
- 后台 `Thread { try { … } catch (_: Exception) {} }` 吞异常（这是「进度 100% 但文件丢失」的根因）

相关 API：`StorageClient.writeStream(...)`。粘贴与备份均走此路径，不再依赖假 pipe 的 `openOutputStream`。

## 2. 服务端原子操作 — 不许编造中间 % / 瞬时速度

`isServerSideCopyAtomic` / `isServerSideMoveAtomic`：

- WebDAV `COPY` / `MOVE`
- S3 `CopyObject`（及 rename 的 copy+delete）
- 本地同卷 `renameTo`、SFTP `rename`

UI / 通知：该文件显示 **「处理中」（不确定进度条）→ 完成后跳到下一文件**，`bytesPerSecond = 0`，`SpeedTracker.reset()` 防止 2GB 一次跳变变成「2000 MB/s」。

## 3. 取消必须打断真实 I/O

`PasteTransferManager.cancel()`：

1. `job.cancel()` — 协作式取消（`StreamCopy.ensureActive`）
2. `ActiveIoRegistry.cancelAll()` — 强制关闭：
   - WebDAV：`OkHttp Call.cancel()`
   - S3：关闭上传 `InputStream`
   - SFTP：关闭 get/put 流并释放 `Semaphore` 许可
   - Local：关闭 `FileInputStream`/`FileOutputStream`

中途取消会 `delete` 目标半成品文件。

### 验证方法（手动）

1. 复制一个数 GB 的大文件到 WebDAV/S3/SFTP，通知栏速度应持续非 0。
2. 点「取消」。
3. 约 1 秒内：速度归零；服务端字节不再增长；目标路径无「看起来完整」的半截同名文件。
4. SFTP：取消后立刻刷新目录，`list` 不应永久卡住（许可已释放）。
5. **失败条件**：取消后进度仍涨、半成品残留、SFTP 列表挂死。

## 4. SFTP 单连接单流

`SftpStorageClient` 使用公平 `Semaphore(1)`（`ioPermit`）：

- 任意时刻最多一个 get **或** 一个 put（或一个短元数据操作）持有许可
- 流式 API 在 **流 close 时** 才 `release`（cancel 从任意线程 close 均可 release）
- 同端 `copy` 不用「双流并行」（会死锁），改为：单许可下经 **临时文件** get→put

因此同一 `ChannelSftp` 不会被两个并发 I/O 同时复用。

## 5. 批量明细 / 单文件失败不整批失败

每个文件写入 `FileTransferResult(fileName, SUCCESS|SKIPPED|FAILED, message?)`。

- 单文件异常：删半成品、记 FAILED、**继续** 下一个
- 扫描阶段某目录 `list` 失败：记「扫描失败」、**不影响** 其他根项
- 结束态 `PasteState.Success` 带完整 `results`；有失败时弹窗列出明细

## 6. 5GB 大文件会不会整文件进内存？

**不会。**

| 路径 | 内存上限 |
|------|----------|
| StreamCopy / 本地 | 固定 64KB 缓冲 |
| WebDAV PUT | 固定 64KB 读入 → 直接 write 到 HTTP sink |
| S3 | multipart `PART_SIZE = 8MB`（SDK 分片，非整对象） |
| SFTP 跨端 | 64KB 缓冲写 put 流 |
| SFTP 同端 copy | 落盘临时文件再 put（占磁盘，不占 5GB 堆） |

旧 WebDAV `readBytes()` 会把 5GB 读进堆 — **已移除**。

## 关键改动文件

- `transfer/ActiveIoRegistry.kt`（新）
- `transfer/StreamCopy.kt`
- `transfer/PasteModels.kt` / `PasteTransferManager.kt` / `PasteTransferService.kt`
- `data/storage/StorageClient.kt` + Local / SFTP / WebDAV / S3
- `ui/browser/FileBrowserActivity.kt`（进度 UI + 失败明细）
- `backup/BackupEngine.kt`（改用 `writeStream`）
