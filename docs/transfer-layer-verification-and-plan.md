# 传输层功能核实与修复方案

- 基线：第一轮连接修复后的当前工作区（未提交），`main` + 本轮连接改动
- 核实方式：逐段检查任务创建、队列、发送、接收、落盘、ACK、DB/UI 与异常恢复路径；当前 44 个 JVM 单测全部为连接层/协议基础测试，**传输层没有任何自动化测试**
- 本轮只核实并给出方案，**未修改生产代码**

## 一、当前传输链路（核实后的真实流程）

1. **选择/入队**：`HomeViewModel.write()` 把选中的 `Record.state` 改为 `STATE_WAIT` 并写入 Room（`HomeViewModel.kt:179-190`）；分享入口 `parseSharedIntent()` 也直接插入 `STATE_WAIT`（`192-218`）。
2. **确认页**：`BeforeFragment` 读取所有 `STATE_WAIT` 记录；`BeforeViewModel.submit()` 删除取消项，保留 `STATE_WAIT`，返回剩余数量（`BeforeViewModel.kt:20-45`），但 Fragment 未使用返回值（`BeforeFragment.kt:31-39`）。
3. **触发调度**：`FileService.onNewTask()` 可被 `onConnected`、`onBind`、`onStartCommand`（同会话重复 start）、`onFinishedFile`、`onFailedFile` 触发（`TransferService.kt:36-38,42-70,128-132,145-169`；`FileService.kt:61-78,126-164`）。每次取 `waitRecords()` 中第一条 `id != lastId` 的记录并提交 `FileWriter`。
4. **发送**：`FileWriter` 按 `E → L(size) → W(name) → 9KB body… → E` 发帧；`FileWriter.kt:29-70`。
5. **接收**：`SocketService.handleRead` 把完整帧回调给 `FileService.onReadFinished`，全部交给唯一 `FileReader`；`FileReader` 在 W 帧打开最终目标文件，body 直接写入，E 帧校验总字节数；`FileService.kt:55-58`、`FileReader.kt:15-142`。
6. **状态/历史**：`FileWriter/FileReader` 通过 `ProgressListener` 回调 `FileService`，`FileService` 发通知、更新 UI（主线程）、异步写 Room；`FileService.kt:80-186`、`DataBaseDataSource.kt:12-24`。

## 二、核实结果：按流程阶段的问题

### A. 任务创建与确认

| 编号 | 级别 | 核实结果 | 证据 |
|---|---|---|---|
| R-27 | P0 | `STATE_WAIT` 同时承担“等待用户确认”和“待发送队列”。`HomeViewModel.write` 一写库就是 WAIT，之后任何触发（如进入聊天触发 `ensureSession → onStartCommand → onNewTask`）都可能直接发出，用户尚未在确认页点“提交” | `HomeViewModel.kt:179-190`、`BeforeViewModel.kt:20-45`、`TransferService.kt:36-38,128-132`、`FileService.kt:61-78`；`BeforeFragment.kt:31-39` 还忽略了 submit 返回的尺寸，0 条也会继续跳转 |
| R-28 | P0 | 分享多个文件时每条记录都用 `System.currentTimeMillis()` 作为 `Record` 主键；同一毫秒生成的多条记录 id 相同，Room `insert(Collection)` 使用 `REPLACE` 会互相覆盖，**多文件分享可能只剩一个文件** | `HomeViewModel.kt:206-218`、`Record.kt:12`、`RecordDao.kt:41-42` |
| R-23（补充） | P2 | 队列/历史共享同一 `Record` 表；发送记录主键是 MediaStore `_ID`，接收/分享记录用毫秒时间戳，主键语义混用，存在 REPLACE 覆盖本机媒体记录的风险；`DataBaseDataSource` 每次操作新建并关闭 Room，异常只返回 `DataWrap.ERROR` 被调用方忽略 | `model/Category.kt`、`Record.kt:12`、`DataBaseDataSource.kt:12-24`、`FileService.kt:66-76,166-177` |

### B. 调度、队列与幂等

| 编号 | 级别 | 核实结果 | 证据 |
|---|---|---|---|
| R-17（核实补充） | P0 | 发送中不把 DB 状态改成 `TRANSPORT`（`FileWriter` 只改内存对象），`lastId` 只是内存单值。多条 WAIT + 任意外部触发（onBind/onStartCommand/onConnected）可并发触发多个 `onNewTask`：A 发出后 `lastId=A`，再次触发会取 B 并 `lastId=B`；A 完成后 `onUpdateRecord` 异步落库期间再触发 `onNewTask`，A 仍是 WAIT 且 `id != lastId(B)`，**A 会被再次发送**。当前 `taskMutex` 只序列化查询，不能解决该竞态 | `FileService.kt:34,61-78,126-177`、`TransferService.kt:36-38,128-132,145-169` |
| R-16（残留） | P0/P1 | 第一轮已让 `onFailedFile` 在连接仍在时继续派发下一条，但失败记录直接是 `FAILED` 不重试；DB 更新与下一任务查询是两个异步 `launch`，顺序不确定；进程重启后 `lastId=0`，所有仍为 WAIT（含已发送未落库）的记录会重新发送 | `FileService.kt:126-177`、`RecordDao.kt:20-21` |
| R-18（状态部分） | P0 | 没有持久化“发送中/接收中/已确认字节”状态；进程被杀或服务重建后，发送端 DB 仍是 WAIT（从头重发），接收端半截目标文件无状态可恢复 | `Record.kt:27-46`、`FileService.kt:44-78`、`FileWriter.kt`、`FileReader.kt` |

### C. 发送端（FileWriter 与源文件）

| 编号 | 级别 | 核实结果 | 证据 |
|---|---|---|---|
| R-13（核实） | P0 | **成功上报早于真正发给对端**：`FileWriter.next()` 在读到文件 EOF 时立即回调 `SuccessState`，此时返回的结束空帧 E 还没被 `SocketService.handleWrite` 写出；若 E 写失败或断连，发送端已成功、接收端不完整。另外发送端没有接收对端确认的通路 | `FileWriter.kt:51-55,71-79`、`FileService.kt:126-144`、`SocketService.kt:336-346`、`FileService.kt:55-58` |
| R-29 | P0 | **源文件未预检**：协议先发 `L(record.size)`、再发 `W(name)`，之后才第一次打开源文件。若源文件丢失/不可读/大小与 `Record.size` 不一致：① 源文件不存在时仍会先发 W，接收端已经打开并截断目标文件，然后才收到失败；② 源文件变大/变小会导致接收端校验失败而发送端仍按 EOF 报成功；③ 选择后文件被修改无检测 | `FileWriter.kt:36-55`、`FileReader.kt:37-40` |
| R-30 | P1 | 发送读文件异常时先 `listener.invoke(FailedState(e))`，随后 `finished(FailedState(...))` 又回调一次失败，且仍返回结束空帧 E 写入对端；连接不会因读取失败而协议中止 | `FileWriter.kt:62-79` |
| R-11（协议扩展） | P1 | 协议没有 transferId、offset、序号、分块/整文件校验和、CANCEL；`FileWriter` 只支持从 0 开始整文件发送 | `FileWriter.kt`、`ProtocolType.kt` |
| R-21 | P1 | 固定 9KB 块；每帧 `bytes.sliceArray` + `ProtocolByte.bytes/wrap` 分配拷贝；无缓冲流；接收端在 `handleRead` 回调里同步写盘，慢磁盘会阻塞该连接的读循环/心跳处理 | `FileWriter.kt:13-18,51-60`、`FileReader.kt:72-90`、`SocketService.kt:295-302` |

### D. 接收端与落盘（FileReader）

| 编号 | 级别 | 核实结果 | 证据 |
|---|---|---|---|
| R-14（核实） | P0 | 收到 W 帧立即 `createFile(name)` 并 `outputStream()` 打开**最终目标文件**：① 同名文件默认覆盖偏好为 `true`，开始传输即截断原文件；② 中途断连/失败留下半截目标文件，原文件已损坏；③ 无 `.part` 临时文件、无原子改名 | `FileReader.kt:30-53`、`utils/storage.kt:179-194` |
| R-19（核实） | P0/P1 | 对端文件名未做路径/非法字符/长度校验，直接拼下载目录（可路径穿越）；不检查目标目录可用空间；写入失败只本地发出 `FailedState`，目标文件仍残留半截；发送端继续/仍可能成功 | `FileReader.kt:30-53,76-86`、`storage.kt:179-194` |
| R-20（核实） | P1 | 状态机不完整：W 先于 L 会发失败但 `record` 为 null；重复 L 只是关闭旧流不报告旧记录失败；E 无 record 直接忽略；重复 E 忽略；收到重复/错序数据帧无序号或偏移可校验；`data.contentLength` 直接累加 | `FileReader.kt:15-142` |
| R-23/R-32（补充） | P1/P2 | 接收记录 id 用 `System.currentTimeMillis()`（与媒体主键共用表；并发/毫秒内可能碰撞）；没有按 transferId 的去重/幂等，重复传输会产生新记录并覆盖或改名 | `FileReader.kt:21`、`Record.kt:12`、`storage.kt:179-194` |
| R-31 | P1 | 空文件：`Record.valid()` 要求 `size!=0`，`TransferViewModel.parseState` 过滤掉空文件，传输页不显示空文件进度/结果；`TransmitState.percentage()` 除以 0（`FileService` 只在一处通知判断了 size>0，历史适配器 `RecordAdapter` 仍可直接除零） | `Record.kt:25`、`TransferViewModel.kt:59-63`、`State.kt:19`、`RecordAdapter.kt:32`、`FileService.kt:98` |

### E. 结束确认、帧路由与双向传输

| 编号 | 级别 | 核实结果 | 证据 |
|---|---|---|---|
| R-32 | P0 | `FileService.onReadFinished` 把**所有入站帧**交给唯一 `FileReader`。因此：发送端收不到 ACK（ACK 会被当文件帧解析）；同一连接无法区分“我正在接收的文件帧”和“对端对我发送文件的确认/控制帧”；双向同时传输时控制帧无路由 | `FileService.kt:55-58`、`FileReader.kt:15-90` |
| R-18（协议） | P0 | 无 END/DONE 握手：接收端校验通过后不通知发送端；发送端成功也不向接收端确认最终文件名/落盘结果（同名自动改名时发送端不知道） | `FileReader.kt:115-142`、`FileService.kt:126-144` |

### F. 状态持久化、UI 与多文件/异常场景

| 编号 | 级别 | 核实结果 | 证据 |
|---|---|---|---|
| R-17/R-33 | P0/P1 | 进度不落盘；发送中/接收中状态只存在内存对象和 UI 事件；DB 更新是 `launch(Dispatchers.IO)` 且忽略返回值；`FileService.onFinishedFile` 先通知 UI 再异步写 DB，进程退出/DB 错误时 UI 成功与 DB 不一致 | `FileService.kt:126-177`、`DataBaseDataSource.kt:12-24` |
| R-33 | P1 | `TransferFragment.onStop` 只 unbind 不清空 `FileService.mListener`，旧 Fragment 可能继续收到主线程回调；`RecordAdapter.update()` 对非 Start 状态固定更新 `itemCount - 1`，依赖严格串行且一次只有一个活跃文件；多文件排队/并发时进度可归属错误 | `TransferFragment.kt:58-93`、`FileAdapter`/`RecordAdapter.kt:111-117` |
| R-30（UI） | P2 | 接收端失败 upsert 已做（第一轮），但发送端读错误双 FailedState 会造成重复失败事件、重复通知/重复 DB 写；失败条目的进度/原因没有持久化错误信息列 | `FileWriter.kt:62-79`、`FileService.kt:146-164`、`Record.kt` |
| R-18（大文件） | P1 | 大文件只能整文件重传，没有断点/校验；断连时第一轮把进行中/排队 Writer 统一 `cancel → FAILED`，不是可恢复的暂停态 | `FileWriter.kt:86-105`、`SocketService.kt:367-384`、`Record.kt:27-46` |
| R-34 | P1 | 对端身份不唯一：握手 `deviceId = Build.MODEL + Build.ID`（`TransferService.kt:79-83`），同型号同版本设备会相同；续传/任务归属需要稳定的对端标识（否则可能向不同对端恢复同一 transferId） | `TransferService.kt:72-83`、`io/Handshake.kt` |

## 三、修复方案（推荐）

### 3.1 目标与验收标准

必须同时在 JVM 测试（临时文件 + fake TaskStore + 内存/loopback 通道）和真机双机验证：

1. **成功定义**：发送方只有收到接收方 `FILE_DONE(OK)` 才进入 SUCCESS；接收方只有 `.part` 完整接收、大小+哈希校验通过并原子改名为最终文件后才发 OK。任一点断连/失败不得出现一端成功一端失败。
2. **不重复**：同一任务无论被 `onConnected/onBind/onStartCommand/onFinished` 触发多少次，只发送一次；DB 原子领取保证同一时刻最多一个 outbound 活跃任务；相同 `transferId` 的 BEGIN/DATA 幂等。
3. **不丢失/不破坏原文件**：接收中只写 `.part`，不触碰最终目标；失败/中断不覆盖原文件；同名默认自动重命名（可配置覆盖）。
4. **多文件**：多文件分享不因主键碰撞丢失；队列逐条发送；一条失败不影响其余（可按策略继续/暂停）；批量中任意时刻可恢复。
5. **大文件/续传**：断连/服务重启/进程重启后，同对端重连时从接收方实际已落盘 offset 续传；发送端只发剩余部分，最终尾部校验一致；支持 GB 级文件不 OOM、不阻塞心跳。
6. **异常边界**：空文件、源文件缺失/变更、磁盘满、目标目录无权限、非法文件名/路径穿越、重复帧/乱序帧、对端换设备、DB 写失败、用户取消均有确定状态和可见错误，不产生“假成功”。
7. **回归**：现有 44 个单测保持通过；新增传输引擎/协议/DB 迁移/服务适配测试。

### 3.2 架构拆分：独立可测的传输引擎

建议新增纯 Kotlin 传输层（不依赖 Android Context/Service，JVM 可直接测）：

- `io/transfer/TransferProtocol.kt`：协议 v2 控制帧与数据帧编解码、帧类型常量、校验字段编解码。
- `io/transfer/TransferTask.kt`：任务模型/状态枚举（与 Room 实体解耦，或直接作为 Room entity + 纯 Kotlin 状态机）。
- `io/transfer/TransferTaskStore.kt`：任务持久化接口（Room 实现 + 测试用内存实现）：`claimNextQueued`、`markSending`、`markReceiving`、`updateProgress`、`markPaused`、`markSuccess`、`markFailed`、`markCanceled`、`findByTransferId`、`listResumable`、`createPending`、`confirm`。
- `io/transfer/FileTransferEngine.kt`：单调度器 + 发送状态机 + 接收状态机；输入为：
  - 发送源接口 `TransferSource`：`open(offset)`、`read(maxBytes)`、`size`、`checksum`（文件实现走临时文件/FileChannel，测试用临时目录）；
  - 接收目标接口 `TransferSink`：`prepare(meta)`、`write(offset, bytes)`、`finish(checksum)`（`.part` + 原子 rename）、`cancel()`；
  - 发送通道接口（向 `SocketService.write(Writer)` 提交帧/流）与收到帧回调路由；
  - 进度/状态监听回调（节流由 Service/UI 层处理）。
- `FileService` 变成 Android 壳：绑定 `FileTransferEngine`，把 `SocketService` 的帧回调路由给引擎（控制帧 vs 数据帧），处理 Room/Context/通知，触发引擎 `onConnected/onDisconnected/requestPump`。
- 好处：断连/续传/多文件/重复触发/文件变更/磁盘错误都能用 JVM 测试覆盖，不依赖真机。

### 3.3 协议 v2（传输层，握手版本升为 2）

> 旧协议不兼容已在第一轮确认；`HandshakeCodec.PROTOCOL_VERSION` 升到 2，旧版在 HELLO 阶段被拒绝并提示升级。

建议帧类型（沿用 1 字节 type + 4 字节 length 的帧头，新增控制类型）：

- `FILE_BEGIN(0x84)`：`transferId`(UUID 字符串或 16B 二进制)、文件名 basename（长度前缀 UTF-8，长度上限如 255 字节）、文件大小 `Long`、文件修改时间 `Long`、能力位（支持续传/有 SHA-256）、可选 SHA-256。
- `FILE_ACCEPT(0x85)`：`transferId`、接收方确认的起始 `offset`、最终目标文件名 `finalName`（已做冲突重命名）、状态码（READY/RESUME/RESET/ERROR）。
- `FILE_DATA(0x86)`：`transferId`、`offset`(Long)、数据负载（块大小建议 64–256KB，首版可用 64KB 并保持与 frame 上限一致）。
- `FILE_END(0x87)`：`transferId`、总字节数、整文件 SHA-256（若发送方已计算）。
- `FILE_DONE(0x88)`：`transferId`、状态码（OK/FAILED/CANCELED）、最终文件名、错误码/消息（长度受限）。
- `FILE_ERROR(0x89)`：`transferId`、错误码（路径非法/空间不足/IO 错误/校验失败/超时/取消）、消息（用于日志/UI）。
- `FILE_CANCEL(0x8A)`（可选，用户取消）。
- `HEARTBEAT` 仍由 SocketService 消化；控制帧与数据帧都通过 `FileService.onReadFinished` 交给 `TransferFrameRouter`，不再直接全塞给 `FileReader`。

发送流程：

1. 取到 `QUEUED` 任务，**先校验源文件**：存在、可读、是普通文件、实际长度 == 任务记录大小（不一致则标记 FAILED，不再发送）；计算/读取 SHA-256（可后台或随首次读取计算，见 3.6）。
2. 发送 `FILE_BEGIN`，等待 `FILE_ACCEPT`（带超时，如 10s）；`FILE_ACCEPT.offset` 决定从哪继续：
   - `offset=0`：从头发送（旧 `.part` 若存在则被接收方清理/重置）；
   - `offset>0`：发送方 seek 到 offset（使用 `FileInputStream.channel.position(offset)` 或跳过读取），仅发送剩余部分。
3. 循环发送 `FILE_DATA(offset, payload)`，每块可带 CRC32（可选，第三轮开启）；发送端按接收方 `ACCEPT` 的 offset 对齐。
4. 发 `FILE_END`（总大小 + SHA-256），**等待 `FILE_DONE(OK)`**；只有收到 OK 才更新任务 SUCCESS 并通知 UI；收到错误/超时/断连进入 PAUSED 或 FAILED。

接收流程：

1. 收到 `FILE_BEGIN`：校验 `transferId`、文件名（basename、拒绝 `..`/`/`/`\`/空/NUL、长度限制）、可用空间（`StatFs` 检查目标目录剩余空间 ≥ size + 余量）；解析冲突目标名：
   - 默认策略不覆盖：若最终名已存在则自动生成 `name(1).ext`（按设置允许覆盖时才使用原名）；
   - 选择/创建 `.part` 路径（建议 `目标目录/.fastair/<transferId>.part`，或 `目标目录/<sanitized>.<transferId>.part`，必须与目标同分区以便原子 rename）；
   - 同一 `(peerId, transferId)` 已有任务且 `.part` 有效：返回 `FILE_ACCEPT(offset=有效已落盘字节)`；否则重置为 offset=0；
   - 新建 `TransferTask(RECEIVING)`，记录 finalName/partPath/size；
   - 回复 `FILE_ACCEPT`。
2. 收到 `FILE_DATA`：校验 transferId 匹配、`offset == task.bytesDone`（重复/乱序处理见 3.6），写入 `.part`；使用有界写队列/异步写，不阻塞 SocketService 读循环（保证心跳）；节流持久化进度。
3. 收到 `FILE_END`：关闭/刷新 `.part`，校验总大小与（若有）SHA-256；成功后原子 rename 到 finalName；更新任务 SUCCESS；发送 `FILE_DONE(OK, finalName)`；失败则发送 `FILE_DONE(FAILED, ...)` 并保留/清理 `.part` 按策略。
4. 收到 `FILE_ERROR/FILE_CANCEL` 或断连：关闭流；任务置 PAUSED（网络类）或 FAILED（校验/业务错误）；`.part` 保留供续传（用户取消时删除）。

### 3.4 任务模型与 Room 迁移

推荐**新增 `TransferTask` 表**（Room version 2，提供 `MIGRATION_1_2`）：

- 主键 `transferId` (String UUID)
- `recordId` (Long?)：关联历史/本地媒体 `Record`（可选）
- `direction`: SEND / RECEIVE
- `peerId`: 对端稳定设备标识（见 3.6）
- `sourcePath` / `destPath` / `partPath` / `fileName` / `finalName`
- `size` / `bytesDone`
- `checksum`（SHA-256 hex，可空）
- `state`: `PENDING_CONFIRM / QUEUED / SENDING / RECEIVING / PAUSED / SUCCESS / FAILED / CANCELED`
- `errorCode` / `errorMessage`
- `createdAt` / `updatedAt`
- 索引：`state`、`peerId+state`、`recordId`

与 `Record` 的关系：

- `Record` 继续作为本机媒体/传输历史展示实体；`HomeViewModel.write` 不再直接写 WAIT 发送队列，而是创建 `PENDING_CONFIRM` 任务；BeforeFragment 展示待确认任务；`BeforeViewModel.submit` 事务内把选中任务改为 `QUEUED`、未选中删除/取消；仅 `QUEUED` 才会被调度发送。
- 完成/失败时同步更新 `Record`（`STATE_SUCCESS/FAILED` 与最终 `path`）供现有历史/传输页复用；后续可让 UI 直接读取 `TransferTask`，但第一阶段保持 Record 镜像减少 UI 改动。
- 发送端记录不再依赖 MediaStore `_ID` 做队列主键；避免同一毫秒分享多文件主键冲突（R-28）和接收时间戳主键碰撞（R-23）。分享多文件在单次事务/批量中生成独立 `transferId`。
- DAO 提供原子操作（`@Transaction` / 条件 UPDATE 检查受影响行数）：
  - `claimNextQueued(peerId)`：只领取 `QUEUED` 且同 peer 的最早任务，原子改为 `SENDING`；
  - `updateProgress` / `markPaused` / `markSuccess` / `markFailed` / `markCanceled`；
  - `resumeOnReconnect(peerId)`：把该 peer 的 `PAUSED` 任务恢复为 `QUEUED`（或由引擎按状态直接恢复）。
- `DataBaseDataSource` 改为进程内单例 Room（或 application-scoped），所有操作检查 `DataWrap` 错误并记录/上报；迁移用 `room-testing` 在 androidTest 中验证（或真机升级验证）。

### 3.5 调度器、多文件与 UI 修复

- `FileTransferEngine` 单 pump：
  - 所有触发（`onConnected/onBind/onStartCommand/onFinished/onFailed/onResume`）只调用 `requestPump()`，不直接创建 Writer；
  - `pump` 用 `Mutex` 串行：若当前没有 outbound 活跃任务且连接可用 → `store.claimNextQueued(peerId)` 原子领取一条 → 执行发送；完成/失败/暂停后释放活跃任务并再次 `requestPump()`；
  - 删除 `lastId` 逻辑；不再依赖内存对象状态判断。
- 断连处理：`onSessionLost` 将当前 outbound / inbound 任务标记 `PAUSED`，保留 `.part` 与 `bytesDone`；不再把 Writer 直接 `cancel → FAILED`（`Writer.cancel` 改为触发“暂停/可恢复”而不是最终失败；用户取消才 FAILED/CANCELED）。连接恢复后同 peer 自动恢复 `PAUSED/QUEUED`。
- 多文件：一次只发一个 outbound，接收按帧串行；任务状态/进度按 `transferId` 归属；UI:
  - `TransferFragment` 用 `transferId/recordId` 定位列表项，不再固定更新 `itemCount - 1`；
  - `RecordAdapter.update` 改为按 record 标识查找；`TransferFragment.onStop` 清空 `mListener`（或改 WeakReference/生命周期绑定）；
  - 空文件按 size=0 正常创建/展示/成功，不再被 `Record.valid()` 过滤；`TransmitState.percentage()` 改为 `size <= 0 → 0` 或单独处理；历史/详情按实际状态显示；
  - 进度事件按时间/字节阈值节流，DB 进度落盘按任务节流（如至少 1s 或 1MB，且完成/失败/暂停时强制落盘）。

### 3.6 断点续传、校验与恢复细节

- **稳定对端身份**：握手 `deviceId` 改用首次安装生成并持久化的 UUID（SharedPreferences）或 `Settings.Secure.ANDROID_ID`（本地 P2P 不联网）；任务记录 `peerId`；只有握手 peerId 相同才自动恢复该 peer 的 `PAUSED/RECEIVING` 任务，否则保持暂停等待或提示用户重新发送/接收。
- **接收 offset 计算**：以 `.part` 实际长度与 DB `bytesDone` 的较小值为准，必要时截断 `.part` 到该长度，避免崩溃时未确认尾部；返回给发送端作为 `ACCEPT.offset`。
- **幂等/重复帧**：接收端校验 `DATA.offset == bytesDone`：
  - 完全相同 offset 的重复块可忽略或回 `FILE_ERROR` 让发送端重新对齐；
  - 小于 `bytesDone` 的重复块丢弃（幂等），大于则报错并请求从当前 offset 重传；
  - 乱序/重叠统一用 `FILE_ERROR` + 重新协商 offset，不允许静默写错位置。
- **校验**：
  - 每块 CRC32（开销低）用于定位损坏块（可第三轮启用；先设计字段）；
  - 整文件 SHA-256：发送端在任务开始前/传输中计算并存入任务（重传复用时避免重复计算）；接收端流式计算，`FILE_END` 比对；失败发送 `FILE_DONE(FAILED)` 并保留/重置 `.part`；
  - 校验失败自动重传策略（如最多 2 次从错误位置/整文件重置），超过后 FAILED 并保留错误信息。
- **服务/进程重启恢复**：服务启动初始化 DB 后，将遗留的 `SENDING/RECEIVING` 任务转为 `PAUSED`；连接建立并完成握手后，引擎按 peer 拉取 `PAUSED` 任务并恢复；接收端在收到同 transferId 的 `FILE_BEGIN` 时基于 `.part` 返回 offset。用户可取消任务（清理 `.part` 并发送 CANCEL）。
- **超时**：等待 `FILE_ACCEPT`（10s）、等待 `FILE_DONE`（按文件大小动态或最小/最大值，如 30s + 数据量系数）、单任务无进展超时；超时 → PAUSED/FAILED，避免永久挂起；连接层心跳负责察觉断链。
- **取消/清理**：用户取消 → 停止当前 writer/reader、删除 `.part`、任务 CANCELED/FAILED，通知对端 CANCEL；应用清理策略避免 `.part` 无限堆积（如超过 N 天未完成清理）。
- **大文件性能**（与协议兼容，可作为第三轮后优化项或同轮小量实施）：
  - chunk 64–256KB；复用 byte array；`BufferedInputStream/BufferedOutputStream`（256KB）；
  - 接收写盘与 socket 读解耦（有界队列 + 单写协程），背压传回读循环但不阻塞 SocketService 心跳看门狗（SocketService 已有独立心跳/看门狗；接收引擎回调需快速入队）；
  - 进度回调按时间阈值而不是每 chunk 生成对象。

### 3.7 实施分批（建议先做第二轮 A，确认后再进 B）

**第二轮 A：交付可靠性与任务模型（先实施）**

1. 协议 v2 编解码/帧类型/路由接口（pure Kotlin + JVM 测试）。
2. Room v2 `TransferTask` + migration + DAO 原子操作 + 单例 DB；拆分 `PENDING_CONFIRM/QUEUED`；修复多文件分享主键碰撞。
3. 发送端预检、`FILE_BEGIN/ACCEPT`、`FILE_DATA/DONE` 基础交付；成功只在 `DONE(OK)`；移除提前 SuccessState。
4. 接收端 `.part`、文件名校验、冲突策略、空间检查、原子改名、`DONE` 回执；空文件支持；取消/失败清理与错误上报。
5. `FileTransferEngine` 单调度器接入 `FileService`（替换 lastId/多入口直写）；断连标记 PAUSED（先不实现 offset 续传，重连后从 0 重新发送或排队，任务状态不丢）；UI 适配 `transferId`、进度归属、listener 清理、DB 单例错误检查。
6. 测试：JVM 引擎测试（假通道 + 临时目录 + 内存 TaskStore）：成功/失败/断连/重复触发/多文件/空文件/非法文件名/空间不足/源文件变化/`DONE` 丢失/DB 错误；现有 44 测试保持通过；`lintDebug`/`assembleDebug`；真机验证双机多文件/空文件/同名文件/断网后状态。

**第三轮 B：断点续传与校验恢复**

1. `FILE_ACCEPT(offset)` 续传、`bytesDone`/`.part` 恢复、进度持久化、服务/进程重启扫描恢复、peerId 校验。
2. CRC32 分块校验 + SHA-256 整文件校验、校验失败处理/重试/重置。
3. 双向同时传输与多文件续传（transferId 路由、乱序/重复帧幂等）。
4. 性能：64–256KB 块、缓冲流、写盘解耦、进度节流（若 A 未做，可在 B 一并完成）。
5. 测试：断点注入（在 20%/50%/90% 或随机字节处关闭 socket）、进程重启恢复、重复/乱序帧、校验损坏、双向互传、大文件（≥1GB）吞吐/内存；真机矩阵（息屏、切后台、Wi-Fi Direct 重建、换对端）。

**第四轮/后续**：聊天持久化/失败重试；大文件极限性能基准；HTTP 端口/安全清理。

## 四、需要确认的决策点

1. **数据库模型**：采用新增 `TransferTask` 表 + Room v2 migration（保留 `Record` 作为媒体/历史镜像），还是只扩展现有 `Record` 表？建议前者。
2. **同名文件策略**：默认“不覆盖、自动重命名”（保留设置允许覆盖）；接收方最终文件名通过 `FILE_DONE` 回传发送端显示。建议默认不覆盖。
3. **续传范围**：是否要求“连接断开 + 服务重启 + 进程被杀”后同对端自动续传（需要持久化进度 + `.part` + 启动扫描）？建议完整支持。
4. **确认流程**：是否同意把 `STATE_WAIT` 拆成“待确认（未提交不发送）”和“已确认待发送”，由 `BeforeViewModel.submit` 原子提交？建议是。
5. **对端身份**：是否允许握手 `deviceId` 改为稳定安装 UUID / ANDROID_ID（仅本地 P2P 使用），用于续传任务归属校验？
6. **协议版本**：确认将 `HandshakeCodec.PROTOCOL_VERSION` 升为 2（旧版拒绝并提示升级，延续之前“不兼容”决策）。
7. **测试依赖/范围**：允许新增 `androidx.room:room-testing` 用于 Room migration 的仪器测试（不引入 Robolectric）；先实施“第二轮 A 交付可靠性”，确认通过后再做“第三轮 B 续传与校验”？建议分批实施。
8. **性能优化时机**：64–256KB 分块 + 缓冲 IO + 写盘解耦是随第二轮 A 一起做基础版，还是放到第三轮 B 专门优化？建议基础版随协议 v2 一起做，性能调优放 B 之后。

确认以上决策后，我从“第二轮 A”开始实施，每步保持现有 44 个 JVM 测试通过并补充对应传输测试。


## 五、第二轮实施记录（已完成）

按推荐方案已实现第二轮 A（交付可靠性）与第三轮 B（断点续传/校验/恢复）的核心内容。未修改任何旧版本兼容路径：握手协议版本已升为 **2**，旧版会按既定决策在 HELLO 阶段被拒绝并提示 `connection_incompatible`。

### 5.1 已实现内容

- **协议 v2**（`io/transfer/TransferProtocol.kt`、`io/ProtocolType.kt`、`io/Handshake.kt`）
  - 新增帧类型：`FILE_BEGIN(0x84)`、`FILE_ACCEPT(0x85)`、`FILE_DATA(0x86)`、`FILE_END(0x87)`、`FILE_DONE(0x88)`、`FILE_ERROR(0x89)`、`FILE_CANCEL(0x8A)`；
  - `transferId` UUID(16B)、offset、文件大小、文件名校验上限 255 字节、SHA-256 hex；`FILE_DATA` 携带 `transferId + offset + chunk`；解码对畸形/超长/短包返回 null；
  - `HandshakeCodec.PROTOCOL_VERSION = 2`。
- **任务模型与 Room**（`io/transfer/TransferTask.kt`、`db/TransferTaskDao.kt`、`db/RoomTransferTaskStore.kt`、`db/AppDatabase.kt`、`repository/DataBaseDataSource.kt`）
  - 新增 `transfer_task` 表（UUID 主键、方向、peerId、源/目标/part 路径、大小、bytesDone、checksum、状态、错误码/消息、时间戳），Room version 1→2 迁移 `MIGRATION_1_2`；
  - 状态：`PENDING_CONFIRM / QUEUED / SENDING / RECEIVING / PAUSED / SUCCESS / FAILED / CANCELED`；
  - 原子 `claimNextOutbound(peerId)`（事务内条件更新，防重复领取）；`pauseAllActive` 启动恢复；`withTransaction` 封装；
  - `DataBaseDataSource` 改为 `AppDatabase.get(context)` 单例/共享连接，不再每次操作新建并关闭 Room；
  - 新增 `utils/RecordId.kt` 单调递增历史主键生成，修复分享多文件同毫秒主键覆盖。
- **确认流程拆分**（`HomeViewModel.kt`、`BeforeViewModel.kt`、`BeforeFragment.kt`）
  - `HomeViewModel.write` / `parseSharedIntent` 事务内写 Record 镜像 + `TransferTask(PENDING_CONFIRM)`；
  - `BeforeViewModel` 读取 `PENDING_CONFIRM` 任务映射为展示 Record；`toggle` 按 transferId 记录选择；`submit` 事务内仅把选中任务改为 `QUEUED`，未选中任务与镜像记录删除，并返回选中数量；`BeforeFragment` 结果 0 时提示且不跳转；
  - 只有 `QUEUED` 任务会被传输引擎领取；未确认任务不会被任何连接触发发送。
- **传输引擎**（`io/transfer/FileTransferEngine.kt`、`TransferFileSystem.kt`、`SingleFrameWriter.kt`）
  - 纯 Kotlin 可测引擎：单 pump 调度 outbound（DB 原子领取，移除 `lastId`，同一时刻仅一个 outbound；失败继续下一条，连接丢失停止等待重连）；单帧处理协程处理 inbound；
  - 发送端：源文件存在/可读/大小与任务一致预检；SHA-256 预计算；`FILE_BEGIN` 等 `FILE_ACCEPT`（10s 超时）；按 ACCEPT offset seek 续传；64KB 数据块；进度按 1MB/1s 节流落盘；`FILE_END` 后等待 `FILE_DONE`（30s 超时），**只有收到 DONE(OK) 才标 SUCCESS** 并通知 UI；
  - 接收端：校验文件名/路径穿越/长度；磁盘空间预检；同名默认自动重命名不覆盖；写隐藏 `.fastair/<transferId>.part`（256KB BufferedOutputStream），不触碰最终目标；校验 offset/去重重复块/拒绝 offset gap；完成后校验大小与 SHA-256，原子 rename 到最终文件，成功才回 `FILE_DONE(OK)`；失败/取消清理 `.part`；
  - 断点续传：`FILE_ACCEPT(offset)` 以接收端 `.part` 与 DB `bytesDone` 恢复；服务/进程启动 `pauseAllActiveOnStartup` 把遗留 SENDING/RECEIVING 置 PAUSED；重连同 peer 自动恢复；校验失败删除损坏 `.part`；
  - 稳定对端身份：新增 `base/DeviceIdentity.kt`（安装级持久 UUID），`TransferService` 握手使用该 deviceId；任务按 peerId 归属续传；
  - 取消：`cancelTask` 清理 `.part`、回 `FILE_CANCEL`（引擎接口已实现，UI 取消按钮暂未接入）；
  - 旧 `io/FileReader.kt`、`io/FileWriter.kt` 已删除，避免与 v2 协议并存造成误用。
- **FileService/服务适配**（`service/FileService.kt`、`TransferService.kt`、`SocketService.kt`）
  - `FileService` 改为引擎 Android 壳：每连接独立接收队列（容量 32，`trySendBlocking` 背压）+ 单帧处理协程，写盘与 SocketService 读循环解耦；连接丢失同步取消处理协程并调用 `engine.onDisconnected` 保存 PAUSED/截断 `.part`；
  - 通知/UI/Record 镜像适配：`onSendStarted/Progress/Finished`、`onReceiveStarted/Progress/Finished` 映射到现有 `State` 与 `RecordDao`；PAUSED 不发失败提示，等待自动恢复；
  - `TransferService` `onSessionStarted(peerId)` 传递握手对端标识；`SocketService` 记录 `remoteDeviceId`；
  - `SocketService` 写队列增加连接代次 `connectionGeneration`，防止断连瞬间才入队的旧任务被新连接写出；
  - `TransferFragment` 在 `onStop` 清空 `mListener`；`RecordAdapter.update` 按 record id 定位条目，支持同一任务恢复时更新原行、多文件不串行；空文件不再被 `TransferViewModel.parseState` 过滤；`State.percentage()` 处理 size=0。
- **测试与依赖**
  - 新增 `TransferProtocolTest`（5）、`FileTransferEngineTest`（12，覆盖单文件、空文件、同名冲突、路径穿越、源缺失/大小变化、多文件失败继续、重复触发、断连续传、服务重启恢复、重复 DATA 幂等、offset gap、校验失败、peer 取消）；
  - 新增 `app/src/androidTest/kotlin/com/mob/lee/fastair/db/MigrationTest.kt`（Room 1→2 迁移验证，需设备执行）；
  - `gradle/libs.versions.toml` / `app/build.gradle.kts` 添加 `androidx.room:room-testing`（androidTestImplementation，仅测试依赖）。

### 5.2 验证结果

已执行并通过：

```bash
ANDROID_HOME=/opt/android-sdk ./gradlew :app:testDebugUnitTest       # 61 个单测，0 失败
ANDROID_HOME=/opt/android-sdk ./gradlew :app:lintDebug               # 通过，无 error（134 warnings）
ANDROID_HOME=/opt/android-sdk ./gradlew :app:assembleDebug           # 通过
ANDROID_HOME=/opt/android-sdk ./gradlew :app:assembleDebugAndroidTest # 通过（含迁移测试编译）
```

尚未执行：`:app:connectedDebugAndroidTest`（无连接设备）、真机双机传输验证。

### 5.3 已知遗留/后续

- UI 未接入“取消任务/失败重试”按钮；`cancelTask` 引擎能力已具备。
- 未实现分块 CRC32（当前为整文件 SHA-256 + offset/长度校验；CRC32 可按协议扩展位在后续加入）。
- 旧版本 Room 中状态为 `STATE_WAIT` 的历史待发 Record 不迁移为 TransferTask（升级前未发送的文件需要重新选择）；成功/失败历史记录保留。
- SHA-256 在发送开始前整文件预计算，大文件启动会先读一遍源文件；后续可改成后台预计算或分块哈希优化。
- `FileService` 会话切换处使用 `runBlocking` 做同步清理（在 IO 线程，非主线程）；后续可改为串行队列/异步收尾以进一步降低阻塞风险。
- 真机验证待覆盖：双机多文件/空文件/同名文件、传输中断网后自动续传、杀进程后恢复、切后台/息屏、Wi-Fi Direct 重建、旧版握手拒绝提示、接收目录权限/空间不足提示；`MigrationTest` 需在设备上执行。
