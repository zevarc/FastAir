# FastAir 可靠性问题台账与任务拆分

- 基线：`main` 分支，commit `f895a1e`（2026-11-20）
- 范围：连接生命周期、P2P 文件传输、聊天通道、本地 HTTP 服务
- 说明：本文件记录已核实的问题、证据和任务划分。第一轮（阶段 A 连接）已完成实施，进度见文末“四、实施进展”；传输协议/续传相关仍按 B/C/D 阶段推进。
- 严重级别：P0 = 数据丢失/损坏/重复/功能不可用；P1 = 异常未处理/稳定性缺陷；P2 = 性能/维护/安全；P3 = 文档/发布。

## 一、问题台账

| 编号 | 级别 | 数据流程阶段 | 问题 | 代码证据 | 触发/影响 | 关联任务 |
|---|---|---|---|---|---|---|
| R-01 | P0 | 连接 / 端口 | `FileService` 与 `HostService` 默认端口都是 9527 | `FileService.kt:26`、`HostService.kt:35` | group owner 同时开本地 HTTP 与 P2P 文件服务时 bind 失败，文件连接被永久关闭 | T-A3、T-D3 |
| R-02 | P0 | 连接 / 服务生命周期 | `ChatFragment` 退出时 `stopService(MessageService)`，重进只 `bindService`；`TransferService.onBind` 不会建连 | `ChatFragment.kt:90-95`、`TransferService.kt:26-28,31-44` | 退出聊天页再进入后 `mSocket==null`，消息发送静默失败、收不到消息 | T-A4 |
| R-03 | P0 | 连接 / P2P 生命周期 | 应用服务与 P2P 组生命周期脱节：断开只停 FileService 不停 MessageService；P2P 组丢失/重建不关闭/重建服务；旧 host 持续重连 | `HomeFragment.kt:188-189`、`DeviceViewModel.kt:265-273`、`TransferService.kt:31-44` | 切换设备/重新组网后连向旧地址；聊天服务后台无限重连耗电 | T-A4、T-A9 |
| R-04 | P1 | 连接 / 角色参数 | `p2pInfo==null` 时 `bundle()` 返回 `host=null, groupOwner=false`，客户端会被当成服务端监听；`onStartCommand(intent=null)` 同样误判监听；未显式设置 START 语义 | `DeviceViewModel.kt:294-310`、`TransferService.kt:31-44` | 组信息缺失或系统重建服务时角色错乱，双方都监听、无法连接 | T-A2 |
| R-05 | P1 | 连接 / 可恢复性 | bind 失败或异常直接 `close(e)` 进入终态 CLOSED；`TransferService` 的 `mSocket` 仍非空，后续 startService 不会重建 | `SocketService.kt:146-157,241-257`、`TransferService.kt:33,47-55` | 端口占用/瞬时异常后连接永久死亡，只能销毁服务 | T-A3、T-A4 |
| R-06 | P1 | 连接 / 握手 | 没有应用层握手、协议版本、服务类型、设备/会话 ID；任意对端连上即进入业务；客户端 TCP connect 完成就回调 `onConnected` | `SocketService.kt:185-199`、`ProtocolType.kt` | 错连其他程序/旧版本直接混帧；客户端先“已连接”而服务端尚未 accept | T-A5、T-A8 |
| R-07 | P1 | 连接 / 超时与保活 | 心跳和判死使用 `System.currentTimeMillis()`；心跳走业务写队列 `trySend`，队列满时跳过；`write()` 的 10s 超时只覆盖入队，不覆盖 socket 阻塞写；客户端阻塞 `connect()` 无超时 | `SocketService.kt:122,192,227-234,291,341-344,390-405` | 改系统时间误判；队列满时心跳停发；对端不读时写阻塞；不可达地址 connect 长时间挂起 | T-A6 |
| R-08 | P0 | 连接 / 断开通知 | 对端断开只发 `onStateChanged(RECONNECTING)`，不回调 `onDisconnected/onReadError`；`TransferService.onStateChanged` 只打日志 | `SocketService.kt:201-212,255-256,272-313`、`TransferService.kt:93-101` | 业务层不知道瞬时断链，接收中的文件和发送上下文不清理 | T-A7 |
| R-09 | P1 | 连接 / 多对端 | 服务端 `onPeerReady` 占用 `accept` 循环，同一时间只服务一个对端；新连接滞留在 backlog，无拒绝/替换策略 | `SocketService.kt:160-177,185-212`；新增边界测试 `clientReportsConnectedBeforeServerAcceptsAndServerServesOnePeerAtATime` | 新对端假象已连接但服务端不处理；重连竞态 | T-A8 |
| R-10 | P1 | 连接 / 重连 | 客户端无限退避重连，不判断 P2P 组是否存在；close 后实例不可复用；重连窗口 `write()` 直接返回 false、不保留不告知；重连成功无重新握手 | `SocketService.kt:110-141,223-236,241-257`；新增 `closeStopsReconnect...`、`reconnectWindowRejectsWrites...` | P2P 断开后长期无效重连；重连期间业务任务直接失败；重连到不同对端无校验 | T-A9 |
| R-11 | P2 | 连接 / 线程与上报 | bind/连接错误没有业务/UI 级错误出口；`onConnected/onDisconnected` 在 SocketService IO 线程直接调用 `startForeground/stopForeground` | `TransferService.kt:78-91`、`SocketService.kt:199,255-256` | 线程语义不一致；用户看不到失败原因 | T-A10、T-A3 |
| R-12 | P0 | 连接 / 服务启动 | 只被 bind 启动（无 startService）或服务被杀重建时不建立连接；服务启动语义未定义 | `TransferService.kt:26-44`（与 R-02 同根因） | 从别的页面重新进入功能时没有可用会话；后台重建后状态不确定 | T-A4 |
| R-13 | P0 | 传输 / 结束确认 | 发送端 `FileWriter` 读到文件 EOF 就回调 `SuccessState`，此时结束空帧还没写出；无对端落盘确认；`FileService.onReadFinished` 把所有帧交给 `FileReader`，没有 ACK 帧分发通路 | `FileWriter.kt:51-55,71-79`、`SocketService.kt:336-346`、`FileService.kt:39-41,105-121` | 结束帧丢失/写失败时发送端仍显示成功，接收端不完整 → 静默丢数据 | T-B3、T-C1 |
| R-14 | P0 | 传输 / 接收落盘 | 接收端收到文件名 W 帧就直接打开最终目标文件（默认覆盖），没有 `.part` | `FileReader.kt:29-38`、`utils/storage.kt:179-184` | 传输中断留下半截文件；同名原文件在开始传输时即被截断，用户数据损坏 | T-B4 |
| R-15 | P0 | 传输 / 断连清理 | 对端断开后 `FileReader` 的 `record/stream/alreadyFinished` 跨连接保留；重连可能写旧流/旧文件或泄漏；接收失败走 `onUpdateRecord(false)` 的 `update()`，但接收记录尚未 insert，数据库中不留失败记录 | `FileReader.kt:9-13,15-58`、`FileService.kt:123-136,138-146`、`SocketService.kt:201-212` | 重连后数据串文件；半截/失败传输不可见、无法重试 | T-B5、T-A7 |
| R-16 | P0 | 传输 / 队列 | 批量发送时一条失败后 `onFailedFile` 不触发 `onNewTask`，剩余 WAIT 记录停滞；失败记录标 FAILED 不再重试 | `FileService.kt:105-136` | 多文件中第一条失败后整批卡住，直到外部重新触发 | T-B2、T-B5 |
| R-17 | P0 | 传输 / 幂等 | `onNewTask` 被 `onConnected/onBind/onStartCommand/onFinishedFile` 多入口触发、无互斥；`lastId` 只是内存单值；发送开始只改内存 state，DB 仍为 WAIT；`onUpdateRecord` 与 `onNewTask` 并发 | `FileService.kt:30,44-55,105-120,138-146`、`TransferService.kt:26-27,71-85` | 同一条记录可能重复领取/重复发送；进程重启后从头重发 | T-B1、T-B2 |
| R-18 | P0 | 传输 / 断点续传 | 协议没有 transferId、offset、分块/整文件校验、续传请求；失败直接标 FAILED；无 `.part` 与进度持久化；重连只能从头 | `ProtocolByte.kt`、`ProtocolType.kt`、`FileWriter.kt`、`FileReader.kt` | 断连后大文件整文件重传，或直接失败丢失；无法恢复 | T-C1、T-C2、T-C3 |
| R-19 | P0/P1 | 传输 / 校验与安全 | 对端文件名直接拼下载目录，可路径穿越；同名默认覆盖；0 字节 `percentage()` 除零；不检查磁盘可用空间 | `FileReader.kt:29-33`、`utils/storage.kt:179-184`、`State.kt:19` | 可写到下载目录外；覆盖已有文件；空文件进度 NaN；磁盘满写到一半 | T-B4 |
| R-20 | P1 | 传输 / 协议容错 | 未收到 W 帧的 body 数据被静默丢弃但仍累加字节、`record!!` 可 NPE；重复 L/W 重建记录但不关闭旧流；发送读文件异常仍返回结束帧；写盘异常无清理；只校验总字节，无分块/整文件哈希 | `FileReader.kt:15-58`、`FileWriter.kt:60-79` | 非法/乱序/损坏数据难以发现，状态机易被破坏 | T-B4、T-B6、T-C1 |
| R-21 | P1 | 传输 / 大文件性能 | 固定 9KB 块，每帧 `ByteBuffer.allocate` 拷贝；无缓冲流；读 socket 与写盘同协程；每帧分配 `TransmitState` | `FileWriter.kt:14-18,49-60`、`SocketService.kt:295-302,336-345` | 大文件吞吐低、GC 压力大、慢磁盘阻塞读循环/心跳 | T-D1 |
| R-22 | P1 | 传输 / 聊天 | `TransferService.write()` 是 fire-and-forget，返回 true 仅表示入队；`MessageService` 丢弃返回结果；`StringWriter` 未实现 cancel；无发送失败提示/重发/持久化 | `TransferService.kt:57-67`、`MessageService.kt`、`StringWriter.kt` | 聊天消息断连时静默丢失 | T-D2 |
| R-23 | P2 | 数据层 | 发送记录主键为 MediaStore `_ID`，接收记录主键为当前毫秒，同一 `record` 表混用；`DataBaseDataSource` 每次操作新建并关闭 Room | `model/Category.kt`、`FileReader.kt:20`、`repository/DataBaseDataSource.kt` | 主键冲突 REPLACE 覆盖；高频更新性能与并发一致性差 | T-B1、T-D4 |
| R-24 | P2 | 本地 HTTP / 前端 | 本地 HTTP 无鉴权/无 TLS、解析器粗糙（多参数只取首参等）；前端构建产物 `assets/app` 被 gitignore，`frontEnd/toAssets` 未挂到 preBuild | `FastSvelte/`、`.gitignore`、`app/build.gradle.kts`、`io/http/Parser.kt`、`localhost/` | 同网段可读写手机文件/剪贴板；直接运行 APK 时 PC 页面静态资源 404 | T-D3 |
| R-25 | P3 | 文档/发布/分支 | README 仍指向 `github.com/hongui/FastAir`；最新 Release 停 v1.6.0（2023）；`origin/feat/zevhub-transport` 未合并且已删除 HTTP/Svelte | `README.md`、git 分支/Release | 文档与仓库不一致；后续方向不明确 | T-D6 |
| R-26 | P1 | 测试 | 自动化测试集中在 SocketService/ProtocolByte（现 30 个单测）；FileService/FileReader/FileWriter/Room/服务生命周期/P2P 流程/HTTP 无自动化 | `app/src/test`、`app/src/androidTest`（仅 1 个分享 Uri 测试） | 可靠性回归无保护，本次新增 `ConnectionBoundaryTest` 8 例固定连接层边界 | T-A11、T-C5、T-D5 |

## 二、按数据处理流程的任务划分

### 阶段 A：设备发现 → 会话建立 → 连接保活 → 断开 → 自动重连（第一轮）

| 任务 | 内容 | 覆盖问题 | 优先级 | 验收/测试 |
|---|---|---|---|---|
| T-A1 | 核实并规范 P2P 发现/组网边界：权限、P2P 开关、discover BUSY 重试、系统停扫重启退避、离开页面停扫、15s 组网超时 | R-26 | P1 | 现有发现逻辑保持；补仪器/真机场景清单（见连接边界文档） |
| T-A2 | 角色与 Session 参数校验：只有组已形成且 host/groupOwner 完整才建连；`p2pInfo==null`/`intent==null` 不猜角色；`START_NOT_STICKY` | R-04 | P0 | 提取可测的 `SessionSpec` 解析并单测；手测系统重建/缺参场景 |
| T-A3 | 端口与绑定失败治理：集中端口常量并分离 HTTP 与 P2P 端口；bind 失败可观测、可重试/重建，不把服务留在死 socket | R-01、R-05、R-11 | P0 | 端口常量不等断言；端口占用单测/手测；Host 同时开与文件传输场景 |
| T-A4 | 连接生命周期协调：P2P 组形成启动、组丢失/断开停止所有会话与重连、组重建按新地址重建；Chat 退出不 stopService；bind/start 入口统一幂等；服务被杀重建语义 | R-02、R-03、R-12 | P0 | 服务生命周期测试（Robolectric/仪器）+ 真机：退出聊天再进入、断开重连、换设备 |
| T-A5 | 握手与会话身份：HELLO 帧（协议版本、服务类型、设备/会话 ID）；握手成功才 CONNECTED/onConnected；错误对端拒绝并上报 | R-06 | P0 | 新增 `HandshakeTest`：合法/版本不符/服务类型不符/超时 |
| T-A6 | 建连超时、心跳与写超时：connect 超时；单调时钟；心跳独立于业务队列（不交错）；阻塞写看门狗/超时；静默对端判死重连 | R-07 | P0/P1 | 可注入 dialer/clock 的单测；现有+新增静默对端测试；写阻塞下心跳往返测试 |
| T-A7 | 断连语义与业务清理：明确瞬时断链回调（至少 `RECONNECTING` + 新增 lost/cause 回调）；`TransferService` 丢链即清理接收/发送上下文，不允许跨连接复用 | R-08（联动 R-15） | P0 | 回调契约单测；FileService 清理单测；断连续传前的清理验证 |
| T-A8 | 服务端多对端策略显式化：明确单对端拒绝/排队或替换策略；accept 循环不被单连接阻塞；被拒客户端不假 CONNECTED | R-09、R-06 | P1 | 单测覆盖 busy/reject/replace；现有单 peer 边界用例更新为期望契约 |
| T-A9 | 重连策略：仅 P2P 组存在时重连；退避上限/抖动；重连续航期写拒绝有明确返回；恢复后重新握手并重建业务会话；close/stop 后停止重连 | R-10、R-03 | P1 | 现有+新增重连窗口/关闭终止用例；P2P 消失停连真机场景 |
| T-A10 | 线程/前台服务/错误上报：`startForeground/stopForeground` 切主线程；通知异常兜底；连接错误统一原因码与 UI 提示 | R-11 | P2 | 代码审查 + instrumentation/手测各失败场景 |
| T-A11 | 连接测试基线：保持现有 22 + 新增 8 用例；第一轮补齐握手/超时/生命周期/聊天重进/端口测试；定义真机矩阵 | R-26 | P0 | 单测 + 仪器/真机矩阵（见连接边界文档） |

### 阶段 B：传输任务创建 → 协商 → 传输 → 落盘确认（第二轮，不含续传）

| 任务 | 内容 | 覆盖问题 | 优先级 | 验收/测试 |
|---|---|---|---|---|
| T-B1 | 任务模型与 Room 迁移：新增 `TransferTask`（transferId/方向/peer/path/size/offset/state/checksum）或明确扩展方案；发送记录与媒体 `Record` 分离 | R-17、R-23 | P0 | migration 单测；DAO 原子领取测试 |
| T-B2 | 发送调度器：单一调度入口 + 互斥 + DB 原子状态迁移（QUEUED→SENDING）；成功/失败独立落库；失败后自动继续下一任务 | R-16、R-17 | P0 | 多入口并发触发只发一次；多文件一条失败后继续；进程重启不重发 |
| T-B3 | 结束确认与帧分发：新增 END/DONE（或 v2 控制帧）；FileService 按帧类型分发接收数据与发送 ACK；只有收到 DONE(OK) 才标成功 | R-13 | P0 | 发送端 DONE 前不报成功；断在结束帧前不误报；帧分发单测 |
| T-B4 | 安全落盘与输入校验：`.part` 临时文件；文件名 basename/路径校验；同名冲突策略；磁盘空间预检；空文件专门流程；IO 异常捕获上报 | R-14、R-19、R-20 | P0 | 中断不破坏原文件；同名/路径穿越拒绝；空文件；磁盘满模拟；IO 错误发 FILE_ERROR |
| T-B5 | 接收失败记录与断连清理：接收任务在 BEGIN 即持久化；失败/断连插入/更新失败记录；关闭流；不留半截最终文件 | R-15、R-16 | P0 | 断连后 DB 有失败/暂停记录；无流泄漏；重连不复用旧 Reader |
| T-B6 | 协议状态机加固：明确帧顺序状态机；非法帧序/重复 L/W/先 body 报错；发送读文件异常不伪造正常结束帧 | R-20 | P1 | 乱序/重复/半包/畸形帧单测 |

### 阶段 C：断点续传与恢复（第三轮）

| 任务 | 内容 | 覆盖问题 | 优先级 | 验收/测试 |
|---|---|---|---|---|
| T-C1 | 协议 v2 控制帧与校验：`FILE_BEGIN/FILE_ACCEPT(offset)/FILE_DATA(offset)/FILE_END/FILE_DONE/FILE_ERROR/RESUME`、transferId、CRC/SHA-256 | R-13、R-18、R-20 | P0 | 编解码单测；校验失败重传/报错 |
| T-C2 | 收发 offset 续传：接收端返回已落盘 offset，发送端 seek；重复块幂等；offset 连续性校验 | R-18 | P0 | 任意百分比断连续传只传剩余；重复/乱序帧幂等 |
| T-C3 | 进度持久化与重启恢复：节流落盘 offset；启动扫描 PAUSED/RECEIVING；`.part` 保留/清理策略 | R-18、R-17 | P0 | 杀进程/服务重启后恢复；幂等（同 transferId 不覆盖） |
| T-C4 | 双向/多文件队列续传：按 transferId 路由双向帧；多文件顺序调度；单文件暂停不阻塞后续策略 | R-17、R-18 | P1 | 双向互传；多文件断连各自恢复 |
| T-C5 | 续传测试矩阵：断连注入、大文件、多文件、重复/乱序、磁盘错误、重启恢复 | R-26 | P0 | JVM 模拟双端 + 真机矩阵 |

### 阶段 D：大文件性能、聊天、HTTP 与基础设施（第四轮/独立）

| 任务 | 内容 | 覆盖问题 | 优先级 |
|---|---|---|---|
| T-D1 | 大文件吞吐与缓冲 IO：64–256KB 块、Buffered 流、复用缓冲、写盘解耦、进度节流 | R-21 | P1 |
| T-D2 | 聊天可靠性：发送结果可观测、失败提示/重试；消息持久化（可选） | R-22 | P1 |
| T-D3 | 本地 HTTP/前端/端口规划：鉴权、TLS/绑定策略、解析器修复、端口方案、前端构建挂接 preBuild 与 assets 产物 | R-24、R-01 | P2 |
| T-D4 | 数据层优化：Room 单例/事务、发送与接收主键语义整理、并发 DAO | R-23 | P2 |
| T-D5 | 测试基础设施与真机矩阵：Robolectric/仪器测试/模拟弱网断连/双机回归清单 | R-26 | P1 |
| T-D6 | 文档/发布/分支决策：README 地址、Release/tag 流程、`feat/zevhub-transport` 合入或放弃决策 | R-25 | P3 |

## 三、实施轮次建议

1. **第一轮（当前）**：阶段 A 连接全流程，先修 P0 连接/生命周期/握手/超时/断连清理与端口冲突；不改传输协议主体（ACK/续传留阶段 B/C）。
2. **第二轮**：阶段 B 任务持久化、单调度器、最小 ACK 落盘确认、`.part` 与失败清理。
3. **第三轮**：阶段 C 协议 v2 与断点续传。
4. **第四轮**：阶段 D 性能、聊天、HTTP 与基础设施。

每个任务的修复标准、边界核实与第一轮修复方案见 `docs/connection-boundaries.md`。


## 四、实施进展（第一轮 · 阶段 A 连接修复）

已完成并验证（JVM 单测 44 个全绿，`:app:lintDebug`、`:app:assembleDebug` 通过）：

| 问题 | 状态 | 说明 |
|---|---|---|
| R-01 端口冲突 | 已修复 | 新增 `Ports` 常量：FILE=9527、MESSAGE=9528、HTTP=9533；`HostService`/`HostFragment` 改用 `Ports.HTTP` |
| R-02 Chat 重进无连接 | 已修复（待真机验证） | 去掉页面 `stopService`；进入页面经 `ConnectionCoordinator.ensureSession` 幂等启动服务，绑定不再负责建连 |
| R-03 服务与 P2P 生命周期脱节 | 已修复（待真机验证） | P2P 组形成/丢失、用户 disconnect 统一调用 `ConnectionCoordinator` 启停 File/Message 服务并取消重连 |
| R-04 角色/地址/null intent | 已修复 | 新增 `SessionSpec` 严格校验 groupFormed/host；`TransferService` 缺参返回 `START_NOT_STICKY` 并停止；删除 `unBundle` 猜测逻辑 |
| R-05 bind 失败不可恢复 | 已修复 | 失败进入 `FAILED` 状态并回调 `onConnectionFailed`；可再次 `open` 重试，服务层清理死 socket 允许重建 |
| R-06 无握手/身份校验 | 已修复 | 新增 `HELLO`（协议版本、服务类型、设备标识）与 `HELLO_REJECT`；握手成功才 `CONNECTED`/`onConnected`；旧协议不兼容，两端需同时升级 |
| R-07 时钟/心跳/写超时/连接超时 | 已修复（部分真机验证待补） | 注入单调时钟；心跳绕过业务队列并按帧加锁写出；独立看门狗处理心跳超时与写阻塞；客户端连接改为 Selector 超时（默认 5s）；写队列满时 `write()` 超时仍保留 |
| R-08 断连无业务通知 | 已修复（最小清理） | 新增瞬时断链回调 `onConnectionLost`、致命失败 `onConnectionFailed`、对端拒绝 `onPeerRejected`；`TransferService.onConnectionLost` 驱动业务清理 |
| R-09 多对端阻塞 accept | 已修复 | 服务端 accept 循环不再被单个对端阻塞；单对端策略下新连接回复 `HELLO_REJECT(busy)` 并关闭 |
| R-10 重连策略/终止/恢复 | 部分修复 | P2P 组丢失/断开/销毁会停止服务从而停止重连；close 后实例不可复用由协调器重建；重连窗口仍返回 false（会在第二轮配合任务暂停/续传）；握手/重连流程已补 |
| R-11 线程与错误上报 | 已修复（真机验证待补） | 前台通知/stopForeground 切主线程；新增 `ConnectionEvents` + `ContainerActivity` 统一 toast；错误按资源文案去重上报 |
| R-12 只 bind 不建连 | 已修复 | `onBind` 只触发已有连接的任务派发；ChatFragment/TransferFragment 进入前经 `ConnectFragment.ensureSessionStarted()` / 协调器确保会话 |
| R-15 接收断连清理 | 部分修复 | 断链回调触发 `FileReader.cancel` 关闭流并清空跨连接状态；接收失败改用 upsert 落库；`.part` 与续传在第二轮 |
| R-16 失败后队列停滞 | 部分修复 | 连接仍在时 `onFailedFile` 继续派发下一条；完整原子调度/重试在第二轮 |
| R-22 聊天发送结果静默 | 部分修复 | `TransferService.submit` 返回结果；`MessageService.write` 回调结果，ChatFragment 失败提示 `send_failed`；持久化/重试仍在第四轮 |
| R-13/R-14/R-17/R-18/R-19/R-20/R-21/R-23/R-24/R-25/R-26 | 未完成（后续轮次） | ACK/`.part`/任务表/续传/性能/HTTP/文档等按台账阶段 B/C/D 推进；R-17 已将 `FileService.onNewTask` 加互斥锁作为最小防护，完整状态机仍待第二轮 |


## 五、第二轮传输层核实补充问题（2026-12，核实后待修）

第一轮实施后对传输层做了逐段核实，补充问题如下（详细核实与方案见 `docs/transfer-layer-verification-and-plan.md`）：

| 编号 | 级别 | 阶段 | 问题 | 证据 | 关联任务 |
|---|---|---|---|---|---|
| R-27 | P0 | 任务创建/确认 | `STATE_WAIT` 同时表示“待用户确认”和“待发送”：写入 WAIT 后任意触发（进入聊天等）可能越过确认页直接发送；`BeforeFragment` 忽略 submit 返回数量，0 条也跳转 | `HomeViewModel.kt:179-190`、`BeforeViewModel.kt:20-45`、`BeforeFragment.kt:31-39`、`FileService.kt:61-78` | T-B1、T-B2 |
| R-28 | P0 | 任务创建/分享 | 多文件分享时每条 `Record.id = System.currentTimeMillis()`，同毫秒碰撞被 REPLACE 覆盖，可能只剩一个文件 | `HomeViewModel.kt:206-218`、`RecordDao.kt:41-42` | T-B1 |
| R-29 | P0 | 发送/预检 | 源文件未预检：先发 L/W 后打开文件；源文件缺失会先让接收端创建/截断目标文件；源文件大小变化时接收端校验失败但发送端仍报成功 | `FileWriter.kt:36-55`、`FileReader.kt:37-40` | T-B3、T-B4 |
| R-30 | P1 | 发送/异常 | 读文件异常触发两次 FailedState 且仍返回结束空帧 E；协议无错误中止语义 | `FileWriter.kt:62-79` | T-B3、T-B6 |
| R-31 | P1 | 接收/空文件 | 空文件被 `Record.valid()` 过滤导致传输页不显示；`percentage()` 除零 | `Record.kt:25`、`TransferViewModel.kt:59-63`、`State.kt:19`、`RecordAdapter.kt:32` | T-B4 |
| R-32 | P0 | 帧路由/ACK | `FileService.onReadFinished` 把所有入站帧交给唯一 FileReader，无 ACK 路由；发送端收不到 DONE，也无法区分双向控制帧 | `FileService.kt:55-58`、`FileReader.kt:15-90` | T-B3、T-C1 |
| R-33 | P1 | UI/DB | 进度不落盘；DB 更新异步且忽略错误；`TransferFragment` onStop 不清 mListener；`RecordAdapter.update` 固定更新最后一项 | `FileService.kt:126-177`、`DataBaseDataSource.kt:12-24`、`TransferFragment.kt:74-93`、`RecordAdapter.kt:111-117` | T-B1、T-B5 |
| R-34 | P1 | 恢复/身份 | 握手 deviceId 为 `Build.MODEL-Build.ID`，不唯一；断点续传/任务归属缺少稳定 peerId 校验 | `TransferService.kt:72-83`、`Handshake.kt` | T-C3 |

以上问题与 R-13/R-14/R-17/R-18/R-19/R-20/R-23 等既有条目一起进入第二轮/第三轮传输修复。


## 六、第二轮传输层实施进展（2026-12）

按推荐方案完成协议 v2、任务表与迁移、确认流程拆分、传输引擎/调度器、`.part` 安全落盘、DONE 确认、断点续传、SHA-256 校验、稳定 peerId、UI 适配与测试（JVM 单测 61 个全绿；lintDebug/assembleDebug/assembleDebugAndroidTest 通过）。

| 问题 | 状态 | 说明 |
|---|---|---|
| R-13 结束确认 | 已修复 | 发送端仅在收到 `FILE_DONE(OK)` 后标 SUCCESS；新增 v2 控制帧与帧路由 |
| R-14 接收落盘 | 已修复 | 写 `.part`，校验成功后原子改名；默认不覆盖、自动重命名，原文件不截断 |
| R-15 断连清理 | 已修复 | 连接丢失暂停任务/关闭流/清理跨连接状态；失败记录 upsert |
| R-16 队列失败停滞 | 已修复 | 原子领取单 outbound；失败后继续下一条；PAUSED 可恢复 |
| R-17 重复发送/幂等 | 已修复 | 移除 `lastId`，TransferTask 原子 claim + 单 pump + transferId/offset 幂等 |
| R-18/断点续传 | 已修复 | `FILE_ACCEPT(offset)`、`.part`/bytesDone 持久化、启动扫描恢复、进程重启恢复、SHA-256 |
| R-19 路径/空间/同名/空文件 | 已修复 | 文件名校验、空间预检、冲突自动改名、空文件正常流程、percentage 防除零 |
| R-20 协议状态机 | 大部分修复 | v2 帧状态校验、offset/重复块/illegal frame 处理；分块 CRC32 暂未实现 |
| R-21 大文件性能 | 部分改善 | 64KB 块、256KB 缓冲流、接收队列与读循环解耦、进度节流；SHA-256 预计算与进一步性能优化留后续 |
| R-27 确认/发送混淆 | 已修复 | 新增 PENDING_CONFIRM/QUEUED；BeforeViewModel 提交才入队；0 条不跳转 |
| R-28 分享多文件主键碰撞 | 已修复 | 新增 `RecordId.next()` 单调生成；分享批量创建独立任务 |
| R-29 源文件预检 | 已修复 | 发送前检查存在/可读/大小一致，失败不发 W/L 不创建接收文件 |
| R-30 读错误双失败/结束帧 | 已修复 | 旧 FileWriter 删除，新引擎读错误直接失败，不发送伪造结束帧 |
| R-31 空文件 | 已修复 | parseState 改按 date 判断；percentage 0-safe；空文件可正常传输/展示 |
| R-32 帧路由/ACK | 已修复 | FileService 帧先进入处理器队列，由引擎路由 BEGIN/ACCEPT/DATA/END/DONE/ERROR/CANCEL |
| R-33 UI/DB | 已修复（主要项） | TransferFragment 清 listener；RecordAdapter 按 id 更新；Room 单例；进度持久化节流；镜像 DB 仍为尽力异步 |
| R-34 稳定设备身份 | 已修复 | 新增 `DeviceIdentity` 安装级 UUID，握手携带并用于 peerId 续传归属 |
| R-22 聊天持久化/重试 | 部分完成 | 发送结果提示已有；消息持久化/重试仍未做 |
| R-23 Record 主键语义 | 部分完成 | 任务表使用 UUID；Record 镜像仍用数值 id（分享/接收使用单调 RecordId，降低碰撞）；长期可完全改由任务表驱动历史 |
| R-24/R-25 | 未完成 | 本地 HTTP/前端产物、README/发布/分支决策留后续 |

仍未执行真机/仪器验证：双机多文件/空文件/同名文件、断网续传、杀进程恢复、息屏/后台、`MigrationTest`（需设备）。
