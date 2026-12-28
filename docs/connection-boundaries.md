# 连接全流程边界、测试基线与第一轮修复方案

- 基线：`main` 分支 commit `f895a1e`
- 核实方式：逐段核对 `DeviceViewModel`、`DiscoverFragment`、`TransferService`、`FileService`、`MessageService`、`SocketService` 与现有测试；新增 `app/src/test/kotlin/ConnectionBoundaryTest.kt` 8 个连接边界用例。
- 当前验证结果：第一轮修复实施后共 **44 个 JVM 单测全绿**（`ConnectionBoundaryTest` 8、`ConnectionHandshakeTest` 7、`SessionSpecTest` 7 + 原有 22）；`:app:lintDebug`、`:app:assembleDebug` 通过。真机/仪器矩阵待执行。
- 说明：P2P 框架、Android Service 生命周期依赖真机/仪器环境，仓库目前没有 Robolectric/Mockito；对应边界先列为仪器/真机验收项，第一轮修复会尽量把纯逻辑（角色解析、握手、超时、策略）抽到 JVM 可测层。

## 一、状态定义

| 层 | 状态 | 含义 |
|---|---|---|
| P2P | `P2pState.IDLE/CONNECTING/CONNECTED/FAILED` | 组网尝试，`CONNECTED` 以 `groupFormed==true` 为准；`FAILED` 由 15s 超时驱动 |
| Socket | `ConnectionState.IDLE/CONNECTING/CONNECTED/RECONNECTING/FAILED/CLOSED` | `CLOSED` 是永久关闭终态；`FAILED` 为可重试/重建的建立失败（如 bind 占用）；对端丢失为 `RECONNECTING` + `onConnectionLost` |
| 服务 | `TransferService.mSocket` 是否存在、`isConnected`、`closed` | `Base` 服务：`FileService`(9527)、`MessageService`(9528)；另有 `HostService`(HTTP 9527) |
| 会话 | `SessionSpec(host, isHost)` + `HandshakeConfig(协议版本、服务类型、设备ID)` | 第一轮已引入：严格参数校验 + 建连后 HELLO/HELLO_REJECT 握手；旧协议不兼容 |

## 二、连接全流程边界

### 2.1 发现（P2P Discovery）

| 边界项 | 正常边界 | 异常边界 | 当前实现 / 证据 | 覆盖现状 |
|---|---|---|---|---|
| 权限与初始化 | Android 33+ `NEARBY_WIFI_DEVICES`，<=32 `ACCESS_FINE_LOCATION` 已授予；`WifiP2pManager.initialize` 成功；`init` 幂等 | 无权限：弹设置引导；`WifiP2pManager` 不可用；`hasPermission` 拦截所有 manager 调用；注册的广播在 Activity destroy 时注销 | `DeviceViewModel.kt:114-153,325-360`、`DiscoverFragment.kt:91-122` | 仅代码核实；需真机/仪器 |
| 开始扫描 | `discoverPeers` 成功 → `scanning=true`、重试计数清零 | `onFailure(reason)`；`BUSY` 最多重试 3 次并 `disconnect`；P2P 关闭；页面无权限时不调用 | `DeviceViewModel.kt:157-186`、`DiscoverFragment.kt:142-153`、`p2p/ActionListener.kt` | 无自动化 |
| 扫描结果 | 收到 `PEERS_CHANGED` 后请求设备列表，按名称排序更新 UI | 空列表；系统扫描被停（`DISCOVERY_STOPPED`）→ 按退避重启，最多 20 次；连接中不重启；离开页面彻底停扫 | `DeviceViewModel.kt:56-101,132-155,180-211,275-280`、`DiscoverFragment.kt:156-165` | 无自动化 |
| 发起组网 | 权限满足、点击非 CONNECTING 设备：取消上一次邀请与待重启扫描 → `p2pState=CONNECTING`、启动 15s 超时 | 无权限/被拒；`WifiP2pManager.connect` 失败（BUSY/UNSUPPORTED/INNER）；`groupFormed` 前反复 false 不立即判失败（交给超时）；超时后 `cancelConnect` + `FAILED` 并 toast + 重新扫描 | `DeviceViewModel.kt:66-90,215-235`、`DiscoverFragment.kt:49-52,66-90` | 无自动化 |
| 离开/取消 | 离开 Discover 页停扫，连接中取消邀请并置 IDLE；组已形成后 `cancelConnect` 不拆组 | 组已形成后离开不应破坏连接；系统重建/权限变化 | `DiscoverFragment.kt:156-165`、`DeviceViewModel.kt:242-250` | 无自动化 |
| 组已形成跳转 | `p2pInfo.groupFormed==true` → 保存 `p2pInfo`、`p2pState=CONNECTED`、停扫、启动 File/Message 服务并携带 `host/groupOwner` | `p2pInfo==null` 或 host 缺失时当前仍会 `bundle()` 出 `host=null, groupOwner=false`，客户端会被当成服务端监听（**R-04**） | `DeviceViewModel.kt:66-78,294-310`、`DiscoverFragment.kt:79-86,167-183` | 无自动化；**第一轮修** |
| 组丢失 | `groupFormed=false`：清 `p2pInfo`、`connectState=false`；若不在 CONNECTING 则 `p2pState=IDLE` | 当前不停止已启动的 File/Message 服务、不取消 Socket 重连（**R-03**）；连接中 false 不算失败（正确） | `DeviceViewModel.kt:66-90`、`HomeFragment.kt:185-194` | 无自动化；**第一轮修** |

### 2.2 建立连接（会话建立）

| 边界项 | 正常边界 | 异常边界 | 当前实现 / 证据 | 覆盖现状 |
|---|---|---|---|---|
| 角色与参数 | group owner（服务端）监听；另一侧（客户端）连接 group owner 的 host；必须组已形成且 host 合法 | `p2pInfo==null` → host=null 被当服务端；`onStartCommand(intent==null)` → `unBundle(null)` 得到 `(null,false)` 误监听；服务只被 bind 启动不建连（**R-02/R-04/R-12**） | `DeviceViewModel.kt:294-310`、`TransferService.kt:26-44` | 无自动化；**第一轮修** |
| 服务端 bind/listen | `ServerSocketChannel.bind(port)` 成功，进入 `CONNECTING` 等待对端 | 端口被占用/权限等异常：当前直接 `close(e)` 进入永久 `CLOSED`，无重试/重建；与 `HostService` 默认端口冲突（**R-01/R-05**） | `SocketService.kt:146-158`、`HostService.kt:35` | 新增 `serverBindFailureIsTerminalAndReported` 固定现状；第一轮改为可恢复并更新契约 |
| 客户端连接 | 等待 `INITIAL_DELAY_MS=500ms` 后 `connect`；失败按 500→1000→2000→4000→8000→10000(cap) 退避，成功后 attempt 归零 | `connect` 是阻塞调用且**没有连接超时**（OS 级超时不可控）；`SocketChannel.open` 异常清理；close 中断重试。重连期间 `write` 直接返回 false（不排队） | `SocketService.kt:110-141,223-236,443-449` | 现有 `clientKeepsRetrying...`、`clientConnectsAfterPeerStartsLate`、`clientReconnectsAfterPeerDrops`；新增 `reconnectWindowRejectsWrites...`、`closeStopsReconnect...` |
| 建连成功 | 对端 TCP 就绪后置 `CONNECTED`、`isConnected=true`、启动读/写/心跳、回调 `onConnected(channel, extra)` | 客户端只完成 TCP 握手就回调 `onConnected`，服务端可能尚未 accept；无应用层握手/版本/服务类型/身份校验（**R-06**）；`extra` 始终为 null | `SocketService.kt:185-199`、`TransferService.kt:39-40,78-86` | 新增 `clientReportsConnectedBeforeServerAccepts...` 固定现状；第一轮加握手并更新契约 |
| 服务端多对端 | 一个对端断开后 `onPeerReady` 返回、回到 `CONNECTING` 继续 accept 下一个 | 第一个对端存活期间 `onPeerReady` 阻塞 accept，第二个连接滞留 backlog；内存/线程无并发对端处理，也无拒绝/替换策略（**R-09**） | `SocketService.kt:160-177,185-212` | 现有 `serverSurvivesPeerDropAndAcceptsNext`；新增单 peer 用例固定现状 |
| 握手（缺失，待补） | 建连后双方先交换 HELLO：协议版本、服务类型、设备/会话 ID；校验通过后才进入 `CONNECTED`/业务回调 | 版本不符/服务类型不符/身份不符/握手超时：拒绝并上报原因，不触发业务 `onConnected`；对端忙时返回明确 BUSY | 当前无实现 | 第一轮新增 `HandshakeTest`（合法/版本错/服务类型错/超时/BUSY） |

### 2.3 已连接（保活与数据通道）

| 边界项 | 正常边界 | 异常边界 | 当前实现 / 证据 | 覆盖现状 |
|---|---|---|---|---|
| 数据帧收发 | 5 字节帧头（1 字节类型 + 4 字节长度），最大帧 8MB；读写循环运行；`onReadFinished/onWriteFinished` 回调 | 负长度/超 8MB：回调 `onReadError` 并断开；半包 EOF：不下发业务并回 `CONNECTING`；读异常/写异常回调并断开；旧连接排队任务被丢弃/取消，不串新对端 | `SocketService.kt:272-361,367-384`；`ProtocolByte.kt` | 现有 `oversizedFrameLengthDropsConnection`、`SocketServiceWriteTest` 5 例；新增 `incompleteFrameIsNotDelivered...`、`staleQueuedTaskNeverReachesReplacementPeer` |
| 心跳与判死 | 每 3s 发心跳，收到任意字节刷新 `lastReadAt`；超过 10s 无字节关闭 channel 触发重连；心跳不交给业务 | 当前心跳用 `System.currentTimeMillis()`（改时间可误判）；心跳走业务写队列 `trySend`，队列满时跳过（**R-07**）；静默对端 12s 左右判死 | `SocketService.kt:192,291,390-405,459-461` | 现有 `heartbeatIsConsumedInternallyAndKeepsLinkAlive`；新增 `silentPeerIsDetectedByHeartbeatAndTriggersReconnect` |
| 写队列与背压 | 有界队列 32；满时 `write()` 挂起最多 10s，返回 false；逐帧惰性写出；`ensureActive` 支持断连中断 | 10s 只覆盖入队等待，不覆盖 socket 阻塞写；正在写的 Writer 断开时靠关闭 channel 使阻塞写抛异常；队列满时心跳被跳过（**R-07**） | `SocketService.kt:223-236,318-361` | 5 个写队列测试；第一轮补写阻塞/心跳抢占测试 |
| 断连清理（业务侧） | 连接丢失后业务应停止当前接收/发送并保留可恢复状态 | 当前对端丢失只发 `onStateChanged(RECONNECTING)`；`TransferService` 只记日志；`FileReader` 状态跨连接残留；`FileService` 无清理（**R-08/R-15**） | `SocketService.kt:201-212`、`TransferService.kt:93-101`、`FileService.kt:39-41` | 第一轮修（连接回调 + FileService 清理）；本轮新增 `peerDropReportsReconnectingWithoutDisconnected` 固定回调契约 |
| 前台服务/线程 | 连接可用时前台通知；服务销毁释放 WifiLocks/Socket/监听；IO 不占主线程 | `onConnected/onDisconnected` 在 IO 线程直接 `startForeground/stopForeground`（**R-11**）；bind-only 无连接（R-02/R-12）；通知权限被拒 | `TransferService.kt:47-56,78-91`、`Notification.kt` | 需 instrumentation/真机；第一轮切主线程并补测试 |

### 2.4 断开（正常与异常）

| 边界项 | 正常/异常边界 | 当前行为 | 证据/测试 |
|---|---|---|---|
| 用户主动断开 | 正常：用户选择断开 → 停止所有相关会话、取消重连、释放锁/端口、remove P2P group | 只 `stopService(FileService)`，不停 `MessageService`；`DeviceViewModel.disconnect` 只 removeGroup/cancelConnect 不改服务（**R-03**） | `HomeFragment.kt:185-194`、`DeviceViewModel.kt:265-273`；第一轮修 |
| 服务销毁 | 正常：Service `onDestroy` 幂等清理监听、关闭 socket、释放 WifiLocks、停止前台通知 | 清理基本完整；但若 socket 处于 `CLOSED` 后 `TransferService.mSocket` 仍非空，后续 start 不重建（**R-05/R-12**）；前台通知在 onDestroy 未主动 stopForeground | `TransferService.kt:47-56`；第一轮修 |
| 对端正常关闭 | 对端 close → 本端 read EOF → 清理队列/通道 → 客户端 `RECONNECTING`，服务端 `CONNECTING` | 可自动恢复；不回调 `onDisconnected`（仅 `close()` 永久关闭才回调）；旧 Writer 取消；服务端返回 accept | 现有 `serverSurvivesPeerDrop...`/`clientReconnects...`；新增半包/旧任务/断连回调用例 |
| 异常断开（心跳超时/写失败/读异常/非法帧） | 回调错误/状态；清理队列与资源；进入重连或终态 | 状态切 `RECONNECTING`；业务层无清理；`close` 只在显式调用或 bind 失败等异常路径调用；非法长度 `onReadError` + 断链 | `SocketService.kt:284-310,347-359,390-405`；新增静默对端/半包/非法帧相关用例 |
| P2P 组丢失 | 组断开后应停止会话、取消重连、UI 提示；不应把瞬时 groupFormed=false 当失败 | 当前只更新 LiveData，不停止服务；Socket 无限重连旧 host（**R-03/R-10**） | `DeviceViewModel.kt:66-90`；第一轮修 |
| 系统重建服务（intent=null） | 明确 `START_NOT_STICKY` 或校验 intent，缺参不自称监听 | 当前当作 `host=null, isHost=false` 启动监听（**R-04**） | `TransferService.kt:31-44`；第一轮修 |
| 端口占用/bind 失败 | 报告错误并允许重建或重试，不保留死 socket | 当前永久 CLOSED，不重试；重复 start 不重建（**R-05**）；且与 HostService 9527 冲突（**R-01**） | 新增 `serverBindFailureIsTerminalAndReported` 固定现状；第一轮修 |

### 2.5 可用后自动重连

| 边界项 | 正常边界 | 异常边界 | 当前实现/证据 | 覆盖 |
|---|---|---|---|---|
| 客户端重连循环 | 对端不可用/丢失 → `RECONNECTING` → 退避重试 → 对端出现后 `CONNECTING` → `CONNECTED`，每次新连接触发一次 `onConnected` | 无 P2P 状态判断、无上限；不可达 connect 无超时；close 终止循环；closed 实例不可复用；重连窗口 write 拒绝且不保留 | `SocketService.kt:110-141,223-257` | 现有重连/late peer 用例；新增 `closeStopsReconnect...`、`reconnectWindowRejectsWrites...`、`staleQueuedTask...` |
| 服务端恢复 | 对端断开后监听 socket 保持，回到 `CONNECTING` 接受下一个对端 | `onPeerReady` 阻塞 accept（单对端）；被 backlog 接收的新客户端会先收到 onConnected（无握手） | `SocketService.kt:146-212` | 现有 `serverSurvives...`；新增单 peer + 旧任务隔离用例 |
| 重连后状态与业务 | 重连成功状态回到 `CONNECTED`；业务重新触发队列调度；不把旧连接半截任务当作已发送 | `TransferService.onConnected` 每次重连都会 `onNewTask`，`FileService` 无并发保护；`FileReader` 残留；无重新握手；恢复后 `extra=null` | `TransferService.kt:78-86`、`FileService.kt:44-55`、`SocketService.kt:185-212` | 现有写队列/重连用例；第一轮补业务清理，完整幂等/续传在第二轮/三轮 |
| 重连终止/实例生命周期 | 用户断开、服务销毁、P2P 组丢失后停止重连并释放资源；需要恢复时重建 Session | 用户断开只停 File；P2P 丢失不停止；bind 失败后实例不可恢复；close 后 open 无操作 | `SocketService.kt:241-257`、`HomeFragment.kt:185-194` | 新增 `closeStopsReconnectAndClosedInstanceCannotReopen`；第一轮修生命周期 |

### 2.6 业务服务衔接（当前与目标的差异）

| 场景 | 当前行为 | 目标行为 |
|---|---|---|
| 发现页组网成功 | `startService(MessageService)`、`startService(FileService)` 各带 `host/groupOwner`；`onStartCommand` 创建各自 Socket | 由连接协调器统一启动，参数校验通过才启动；重复调用幂等 |
| 从首页再次进入聊天 | `ChatFragment` 只 `bindService`；若此前离开时已 `stopService`，新服务 `onBind` 不建连 → 无可用 socket（R-02） | 进入聊天前由协调器确保会话存在（或首次组网后服务常驻，由 group 生命周期管理）；页面只 bind/unbind，不 stopService |
| 首页断开 | 只 stop `FileService` + removeGroup；`MessageService` 继续重连 | 协调器统一停止 File + Message，取消 P2P 组，停止重连，释放锁 |
| P2P 组丢失/重建 | 服务不受影响，仍用旧 host/角色；新组可能换 host | 组丢失停止全部会话；重建后按新的 `SessionSpec` 新建会话 |
| 进程被杀/服务重建 | `onStartCommand(intent=null)` 可能误监听；邻接页面 bind 不建连 | `START_NOT_STICKY` + 缺参拒绝；界面进入时由协调器用当前/持久化的组信息重建会话，失败给出可操作提示 |

## 三、测试覆盖矩阵

### 3.1 已有单测（22 个）

- `ProtocolByteTest`（3）：编解码/类型/长度。
- `ProtocolByteSliceTest`（4）：`bytes()` 切片与偏移。
- `SocketServiceTest`（10）：退避封顶、close 释放端口、服务端/客户端收发、无对端持续重试、对端晚启动、服务端对端断开接受下一个、客户端重连到替代对端、心跳保活且不泄漏业务、close 幂等、超大帧断链。
- `SocketServiceWriteTest`（5）：未连接拒写、对端断开释放排队任务、close 释放未消费任务、close 后拒写、对端不读时进行中任务被释放。

### 3.2 第一轮新增测试（22 个，全部通过；总 44）

`ConnectionBoundaryTest`（8 个）：

| 用例 | 覆盖边界 |
|---|---|
| `bindFailureIsReportedAndInstanceCanListenAgain` | 端口占用 → `FAILED` + `onConnectionFailed`；端口释放后同实例重新 `open` 可监听并通信 |
| `closeStopsReconnectAndClosedInstanceCannotReopen` | close 终止重连；closed 实例再次 open 不生效 |
| `serverServesOnePeerAtATimeAndRejectsBusyPeer` | 握手模式下第二个对端收到 BUSY 拒绝；第一个断开后第二个重试接入 |
| `peerDropReportsReconnectingWithoutDisconnected` | 对端丢失：`RECONNECTING` + `onConnectionLost`，不回调 `onDisconnected`；永久 close 才回调 `onDisconnected` |
| `incompleteFrameIsNotDeliveredAndListenerRecovers` | 半包帧不下发业务；监听端丢链后恢复接受下一个对端 |
| `staleQueuedTaskNeverReachesReplacementPeer` | 丢链取消遗留队列任务，不串到新对端 |
| `silentPeerIsDetectedByHeartbeatAndTriggersReconnect` | 静默对端在心跳判死窗口后断链并重连；心跳不泄漏业务（注入短超时，毫秒级） |
| `reconnectWindowRejectsWritesAndAcceptsAfterPeerReturns` | 重连窗口 write 返回 false；对端恢复重连后可写并送达 |

`ConnectionHandshakeTest`（7 个）：

| 用例 | 覆盖边界 |
|---|---|
| `handshakeSucceedsAndDataFlows` | 合法 HELLO 握手成功并收发数据 |
| `handshakeRejectsProtocolVersionMismatch` | 协议版本不匹配双方均拒绝，不触发 onConnected |
| `handshakeRejectsServiceTypeMismatch` | 文件/消息服务类型错连拒绝 |
| `handshakeTimesOutWhenPeerNeverReplies` | 对端不回 HELLO 时按握手超时拒绝 |
| `connectTimeoutIsPassedToDialerAndRetried` | 连接超时参数传入 dialer，失败进入 RECONNECTING |
| `writeWatchdogAbortsBlockedWrite` | 对端不读导致写阻塞时被写看门狗断开，Writer 被 cancel |
| `heartbeatIsNotStarvedByFullWriteQueue` | 业务写队列塞满且持续写时，心跳仍能直达对端 |

`SessionSpecTest`（7 个）：`groupFormed` 校验、客户端 host 缺失/空白拒绝、服务端不要求 host、host 去空白、端口互异、HELLO 编解码往返与畸形负载拒绝。

### 3.3 仍需真机/仪器验证的边界

- **发现/组网**：无权限、P2P 不支持/关闭、discover BUSY 重试、系统停扫重启退避上限、离开页面取消连接、15s 超时、组丢失/重建。
- **服务与页面生命周期**：首次 start 建连、重复 start 幂等、仅 bind 行为、null intent 不监听、Chat 退出再进入、断开同时停 File/Message、服务 `onDestroy` 释放端口/锁/通知、P2P 组丢失停止重连。
- **业务断连清理**：断连后 `FileReader` 不跨连接复用、半截流关闭、失败记录 upsert（JVM 侧缺 Android Context 测试）。
- **真机双机矩阵**：Android 24/33/37；息屏/切后台/关闭 Wi-Fi/Wi-Fi Direct/P2P 组重建/换对端；同一设备 Host 与文件传输并存；两端版本不一致拒绝；大文件断连（第三轮）。

## 四、修复标准（第一轮验收）

| 编号 | 修复标准 | 验收测试/方式 | 关联任务 |
|---|---|---|---|
| F-C01 | 端口集中定义且互不冲突：File/Message/Host 不使用同一端口；Host 端口变更后本地 HTTP 功能可用 | 端口常量不相等单测；真机同时开 Host 与文件传输 | T-A3 |
| F-C02 | 连接生命周期统一：组形成幂等启动会话；组丢失/用户断开停止所有服务与重连；Chat 退出再进入可收发；重复 start 不重复建连/不泄漏；只 bind 不承担建连且调用方有明确保证 | 服务生命周期测试（Robolectric/仪器）；真机退出聊天再进/断开/换设备 | T-A4 |
| F-C03 | 角色参数必须完整：只有 `groupFormed==true` 且 `isGroupOwner || host 非空` 才启动；`intent==null` 不监听（`START_NOT_STICKY`）；错误提示可操作 | `SessionSpec` 纯逻辑单测；手测系统重建/缺参 | T-A2 |
| F-C04 | 连接建立完成 HELLO 握手：版本/服务类型/设备会话标识匹配才 `CONNECTED`/`onConnected`；不匹配/BUSY/超时拒绝并回调错误，不进入业务 | `HandshakeTest` 5 类场景；双机两端版本不一致/服务类型错连 | T-A5 |
| F-C05 | 客户端连接有超时（建议 5s）并进入正常退避，不无限阻塞；可注入 dialer 便于测试 | `ConnectTimeoutTest`（成功/拒绝/超时）；真机对端关闭场景 | T-A6 |
| F-C06 | 心跳与判死使用单调时钟；心跳不占业务写队列且不与数据帧交错；阻塞写有超时/看门狗；静默对端按窗口判死重连 | 现有 `heartbeatIsConsumed...` + 新增静默对端/写阻塞心跳测试；真机息屏/切后台 | T-A6 |
| F-C07 | 瞬时断链有明确业务回调（`RECONNECTING`/丢失原因）；`TransferService` 清理当前接收/发送上下文，不让 `FileReader` 跨连接复用；不把不完整接收标成功 | 回调契约测试；断连后 FileReader 重置单测；真机断连观察 | T-A7（部分联动 T-B5） |
| F-C08 | bind 失败不形成不可恢复死 socket：有明确失败原因，允许重试/由协调器重建；失败后释放资源并可再次启动成功 | 更新 bind 失败契约测试（期望可恢复/重建）；端口占用真机测试 | T-A3、T-A4 |
| F-C09 | 服务端多对端策略显式：明确单对端 BUSY 拒绝或替换策略；accept 循环不被单个连接阻塞；被拒客户端收到明确原因而非假 CONNECTED | 单测覆盖 BUSY/拒绝/替换；更新现有单 peer 现状用例 | T-A8 |
| F-C10 | 重连仅发生在 P2P 组存在期间；退避有上限（可加抖动）；重连窗口写请求拒绝并告知业务；恢复后重新握手并重建会话；close/stop 后不再重连；closed 实例不可复用需由协调器重建 | `closeStopsReconnect...`/`reconnectWindow...` 保持 + P2P 丢失停连真机 | T-A9 |
| F-C11 | `startForeground/stopForeground` 全部主线程；服务销毁完整清理监听、socket、WifiLocks、通知；Android 12+ 前台服务启动限制下可用 | 代码审查 + instrumentation/真机（后台/息屏/权限拒绝） | T-A10 |
| F-C12 | 连接错误统一可观测：端口占用、P2P 失败、权限、握手失败、对端忙、超时均有日志 + 状态/原因；UI 能提示而非静默失败 | 错误映射单测 + 手测各失败场景 | T-A10、T-A2 |
| F-C13 | 测试基线：现有 30 个单测保持通过（被有意改变契约的用例同步更新）；第一轮新增握手/超时/回调/生命周期/端口测试；真机矩阵通过 | `:app:testDebugUnitTest`、`:app:lintDebug`、`:app:assembleDebug`、仪器/真机清单 | T-A11 |

## 五、第一轮修复方案（阶段 A：连接问题）

> 本轮只处理连接生命周期、握手、超时/保活、断开与重连、端口冲突及必要的业务清理衔接；**不实现文件级 ACK、`.part`、任务表与断点续传**（第二轮/第三轮），避免范围失控。

### 5.1 改动模块与设计

1. **连接参数与协调器（新增纯逻辑 + 管理器）**
   - 新增 `SessionSpec`：`host: String`、`isHost: Boolean`、`groupFormed: Boolean`；从 `DeviceViewModel.p2pInfo`/Intent 严格解析，不满足条件返回错误而不是 `(null,false)`。
   - 新增 `ConnectionCoordinator`（建议 `base/ConnectionCoordinator.kt`）：
     - `onGroupFormed(context, spec)`：幂等启动 File/Message（或按需启动）会话，带严格校验后的参数；
     - `onGroupLost(context)` / `disconnect(context)`：停止 File + Message、取消重连、释放资源（`DeviceViewModel.disconnect` 与广播 `groupFormed=false` 均调用）；
     - `ensureSession(context, serviceClass)`：页面进入时确保已有会话（从当前 P2P 信息或最后已知 spec 重建），失败给出 UI 提示而不是悄悄无连接；
     - 一次组网/断开只对应一组会话，避免 Fragment 直接 `stopService`。
   - `DiscoverFragment.jump()` 改走协调器；`HomeFragment` 断开走协调器；`ChatFragment` 移除 `onDestroy` 里的 `stopService`，只 bind/unbind，进入时调用 `ensureSession`。
   - `TransferService`：`onStartCommand(null/缺参)` 返回 `START_NOT_STICKY` 并 `stopSelf`；`onBind` 不再创建 socket；`ensureSocket` 只在参数合法时调用 `open`；socket 进入不可用终态时清空 `mSocket`、释放锁以允许协调器重建。

2. **握手与连接建立**
   - `ProtocolType` 新增 `HELLO`（及拒绝原因帧/字段），草稿：`HELLO` 携带魔数 `FA`、协议版本（1）、服务类型（FILE/MESSAGE）、设备标识/会话随机 ID、能力位；长度上限受控。
   - `SocketService` 构造参数新增 `SessionOptions(serviceType, protocolVersion, deviceId, handshakeTimeoutMs)`；读循环在建连后先完成握手，成功才置 `CONNECTED`、启动心跳/业务并回调 `onConnected`；失败调用新增的 `onConnectionFailed(cause)`（或统一错误回调）并关闭连接，不进入业务回调。
   - 服务端接受连接后先握手：若已有活动对端（显式单 peer 策略），回 BUSY 拒绝并关闭新连接，不占用 accept 循环；旧对端断开后恢复接受。
   - 新增 `ConnectionState.FAILED`（或明确失败终态）用于 bind 失败/握手失败/不可恢复错误；`TransferService` 对失败终态清理并允许重建；`onDisconnected(exception)` 仅保留给显式 `close()` 的永久关闭语义。

3. **超时、时钟、心跳与写保护**
   - 为 `SocketService` 注入单调时钟 `now: () -> Long`（默认 `System.nanoTime()/1_000_000`，跨 JVM/Android 可用，避免 `System.currentTimeMillis` 调时问题）；`lastReadAt`、判死窗口改用该时钟。
   - 客户端连接改为带超时（建议 5s）：非阻塞 `SocketChannel` + `Selector`/轮询 `finishConnect` 到 deadline，失败关闭 channel 进入退避；将 dialer 注入为可测试函数。
   - 心跳/控制帧不走业务 `writers` 队列：业务写循环与心跳通过同一个写互斥锁按“整帧”写出，心跳可绕过满队列但不与数据帧交错；增加 `writeWatchdog`（记录当前帧写开始/进度，超过阈值如 10s 关闭 channel 触发重连）。
   - 断连时保留既有 `discardPendingWriters`/`channel !== c` 等保证；新增瞬时断链回调（`onConnectionLost(cause)` 默认方法，或扩展 `onStateChanged` 携带原因）供业务清理；`onConnected/onDisconnected/前台通知` 回调切到主线程（`Dispatchers.Main` 或主线程 Handler）。
   - `close()` 不变：终止重连、幂等、释放端口；明确“实例 closed 后不可复用，必须新建”，由协调器/服务负责。

4. **断开/重连策略**
   - 客户端仅在 P2P 组存在且未用户停止/服务销毁时重连；组丢失/用户断开/服务销毁停止；退避保持 500ms→10s 上限，可加抖动；`close` 终止。
   - 重连前不保留旧业务写入队列（沿用取消），重连成功后必须重新握手；业务层在 `onConnectionLost` 清理当前会话状态，`onConnected` 重新触发队列。
   - 服务端对端丢失回 `CONNECTING`，监听 socket 不关闭；监听失败按 5.1.2 进入可观测失败并允许重建。

5. **端口与前台服务**
   - 新增 `Ports` 常量对象：`FILE=9527`、`MESSAGE=9528`、`HTTP=9533`（或经确认的其他值）；`HostService.DEFAULT_PORT` 使用 `Ports.HTTP`；`FileService/MessageService` 使用常量；增加端口不相等单测。
   - `TransferService`/`HostService` 的通知操作切主线程；服务销毁调用 `stopForeground` 并确保 `WifiLocks.release` 与 `mSocket=null` 只执行一次。

6. **业务侧最小断连云清理（不进入续传协议）**
   - `FileService` 覆写断链回调：丢弃/关闭当前接收 `FileReader`（关闭 stream、标记当前接收失败并写 DB，不将半截文件视为成功），下次连接使用新的 `FileReader` 实例，禁止跨连接复用；发送端现有 `Writer.cancel` 行为保持，第二轮再改为 PAUSED + 续传。
   - `MessageService.write` 改为可观测返回（`Boolean`/回调或 `suspend` 返回值），`ChatFragment` 对失败给出提示；不改聊天持久化（第四轮）。
   - `FileService.onFailedFile` 至少保证批量队列继续派发下一次任务（修 R-16 的最小部分；完整原子调度/TransferTask 表在第二轮）。
   - 以上属于连接断连的边界清理，不涉及新文件协议/续传字段。

### 5.2 实施步骤与每步验证

1. **步骤 1：端口与参数校验**（T-A3/T-A2）
   - 引入 `Ports`、`SessionSpec`；改 `HostService` 默认端口、`DeviceViewModel.bundle/startService`、`DiscoverFragment` 传参、`TransferService.onStartCommand` 校验/null intent。
   - 验证：新增 `SessionSpecTest`/端口常量测试；`./gradlew :app:testDebugUnitTest`；真机确认 Host 页面端口与文件传输可同时工作。
2. **步骤 2：连接协调器与服务生命周期**（T-A4/T-A10）
   - 实现 `ConnectionCoordinator`；改 `DiscoverFragment`、`HomeFragment`、`ChatFragment`、`DeviceViewModel` 断开/组丢失路径、`TransferService` 建连入口与销毁清理；通知线程切主。
   - 验证：退出聊天重进可收发；断开/组丢失后服务停止且重连停止；重复 start 不重复建连；服务销毁端口/锁/通知释放；补充对应仪器/真机记录。
3. **步骤 3：SocketService 时钟、连接超时与回调**（T-A6/T-A7）
   - 注入时钟/dialer；5s 连接超时；`onConnectionLost`（或带原因状态）；心跳/写看门狗；回调线程修正。
   - 验证：新增 `ConnectTimeoutTest`、`HeartbeatBackpressureTest`；现有 30 单测按契约调整后全绿（特别是 bind 失败/单 peer/客户端先 CONNECTED 的现状断言按新契约更新）。
4. **步骤 4：握手与多对端策略**（T-A5/T-A8）
   - 新增 HELLO/拒绝控制帧、握手状态机、BUSY 策略；服务端 accept 循环不与单连接阻塞；更新 `TransferService` 会话参数。
   - 验证：`HandshakeTest`（合法、版本错、服务类型错、超时、BUSY）；双机版本不一致测试；旧对端断开后新对端可握手接入。
5. **步骤 5：业务断连清理最小闭环**（T-A7，联动 T-B5 最小项）
   - `FileService` 断链清理/新建 FileReader；`onFailedFile` 继续派任务；`MessageService.write` 返回结果并在 `ChatFragment` 提示。
   - 验证：断连后无跨连接写文件/无旧流泄漏；失败记录可见；多文件一条失败后继续下一条。
6. **步骤 6：回归与真机验证**（T-A11）
   - 运行单测、lint、assembleDebug；真机双机矩阵；记录遗留问题进入第二轮。

验证命令：

```bash
ANDROID_HOME=/opt/android-sdk ./gradlew :app:testDebugUnitTest
ANDROID_HOME=/opt/android-sdk ./gradlew :app:lintDebug
ANDROID_HOME=/opt/android-sdk ./gradlew :app:assembleDebug
# 有设备时：
ANDROID_HOME=/opt/android-sdk ./gradlew :app:connectedDebugAndroidTest
```

真机验收清单（第一轮）：
- 组网成功 → 文件页/聊天页均有可用连接；退出聊天再进入仍可收发。
- 断开/关闭 Wi-Fi Direct/切设备后：File 与 Message 服务均停止，不再后台重连；重新组网按新 host/role 正常建立。
- 同一设备开启 Host 本地 HTTP 再发起 P2P 文件传输：无端口占用，二者均正常。
- 两端版本不一致/错误服务占用端口/关闭 Wi-Fi：给出明确错误提示，不出现假“已连接”。
- 息屏/切后台 1 分钟：连接不断（WifiLock）且心跳不误判；强制断开对端后可在恢复后自动重连。
- 断连时正在接收文件：不出现跨连接写旧文件；失败/暂停记录可见（半截清理/续传在第二轮完善）。
- 系统回收服务后重建：不出现 null intent 误监听；从界面重新进入可恢复会话。

### 5.3 风险与待确认项

1. **握手兼容性**：HELLO 引入后旧版客户端会握手失败；需确认是否“两端必须同时升级，旧版直接提示升级”（建议）或需要 v1 兼容。
2. **连接层公开 API 变更**：新增 `ConnectionState.FAILED`、`onConnectionLost`/错误回调、构造参数（时钟/dialer/SessionOptions）会使现有契约测试断言更新；确认可以在本轮更新这些测试。
3. **单 peer 策略**：建议“单对端 + 新连接返回 BUSY 并拒绝”；备选是“新对端替换旧对端”。需确认。
4. **Host 端口改动**：建议改 `HostService` 默认端口为 9533（不动 P2P 文件 9527/聊天 9528）；确认是否接受用户侧本地 Host 端口变化。
5. **测试框架**：服务/Discover 生命周期若需要自动化，需引入 Robolectric（或只做 instrumentation/真机）。是否允许新增测试依赖？第一轮至少保持 JVM 层纯逻辑 + 单测，真机清单人工验证。
6. **本轮是否包含最小业务清理**：`FileService` 断连清理 `FileReader`、`onFailedFile` 继续派发、`MessageService.write` 返回结果属于连接断连的必要闭环，但会触碰传输服务代码。若要求第一轮严格只改连接层，可先把业务清理列到第二轮，但断连后仍有跨连接残留风险（建议纳入第一轮最小清理）。
7. **不纳入第一轮**：文件协议 v2、ACK、`.part`、TransferTask 表、断点续传、大文件缓冲优化、HTTP 鉴权/前端产物修复（按台账进入第二至四轮）。

确认以上范围与决策点后，按 5.2 的步骤实施第一轮。


## 六、第一轮实施记录（已按确认决策完成）

确认的决策：旧协议不兼容（两端需同时升级，HELLO 校验失败提示升级）；Host 端口改 9533；单对端 BUSY 拒绝；接受新增 `FAILED` 状态与连接回调、时钟/dialer/超时注入；不引入 Robolectric，保持 JVM 纯逻辑/协议单测 + 真机清单；第一轮包含最小业务断连清理。

### 6.1 新增/修改文件

- 新增：
  - `base/Ports.kt`：文件/消息/HTTP 端口集中定义（HTTP=9533）
  - `base/SessionSpec.kt`：严格连接参数解析（groupFormed、客户端 host 校验）
  - `base/ConnectionCoordinator.kt`：组形成/丢失/断开/进入页面时统一启停 File/Message 会话
  - `base/ConnectionEvents.kt`：连接错误单向事件通道
  - `io/Handshake.kt`：HELLO 编解码、服务类型常量、握手配置
  - 测试：`SessionSpecTest.kt`、`ConnectionHandshakeTest.kt`
- 修改：
  - `io/ConnectionState.kt`：新增 `FAILED`
  - `io/ProtocolType.kt`：新增 `HELLO`、`HELLO_REJECT`
  - `io/SocketService.kt`：
    - 建连改为非阻塞 connect + Selector 超时（默认 5s）；时钟注入（单调时钟）
    - 建连后 HELLO 握手（版本/服务类型），失败回调 `onPeerRejected` 且不置 CONNECTED
    - 服务端 accept 循环不阻塞；单对端 BUSY 拒绝（握手模式回 `HELLO_REJECT`）；bind 失败进入 `FAILED` 可重新 `open`
    - 心跳绕过业务写队列、按帧互斥写出；独立看门狗处理心跳超时与写阻塞（10s 默认）
    - 新增回调：`onConnectionLost`（瞬时断链）、`onConnectionFailed`（bind 等致命失败）、`onPeerRejected`（单对端握手拒绝）
    - 握手前发布 channel 保证 close 可打断；`onConnected` 在读循环启动前回调，避免业务重置与首帧竞争
  - `service/TransferService.kt`：
    - 严格解析 `SessionSpec`，缺参/空 intent 返回 `START_NOT_STICKY` 并 `stopSelf`
    - 服务参数/会话变化时重建 socket；socket 失败终态可清空重建
    - 统一构建握手配置；`onConnected/onDisconnected` 前台通知切主线程；错误去重上报到 `ConnectionEvents`
    - `submit(writer)` 返回是否入队；`onSessionStarted()` / `onSessionLost()` 业务钩子
  - `service/FileService.kt`：端口常量；每连接/断链创建与清理 `FileReader`；`onFailedFile` 改为 upsert 并继续派发下一条；`onNewTask` 互斥锁 + 连接检查
  - `service/MessageService.kt`：端口常量、服务类型、发送结果回调
  - `fragment/ConnectFragment.kt` / `ChatFragment.kt` / `TransferFragment.kt`：进入页面前确保会话；Chat 不再 stopService，发送失败提示
  - `fragment/DiscoverFragment.kt` / `HomeFragment.kt` / `viewmodel/DeviceViewModel.kt`：组形成/丢失/断开走协调器；`sessionSpec()` 替代 `bundle()/startService/unBundle`；空 host/未组网不允许建连
  - `fragment/HostFragment.kt` / `service/HostService.kt`：默认端口改用 `Ports.HTTP`（9533）
  - `ContainerActivity.kt`：观察并消费 `ConnectionEvents` 提示
  - `io/StringWriter.kt`：实现 `cancel`
  - `io/FileReader.kt`：显式清理/`cancel`；非法帧序不再静默计字节；重复 L/W 关闭旧流；成功后清空跨文件状态
  - 4 个 `strings.xml`：新增 `connection_incompatible` 提示

### 6.2 验证结果

已执行并通过：

```bash
ANDROID_HOME=/opt/android-sdk ./gradlew :app:testDebugUnitTest   # 44 tests, 0 failed
ANDROID_HOME=/opt/android-sdk ./gradlew :app:lintDebug           # 通过
ANDROID_HOME=/opt/android-sdk ./gradlew :app:assembleDebug       # 通过
```

尚未执行：`:app:connectedDebugAndroidTest`（无连接设备）、真机双机验收清单（见 5.2/6.3）。没有引入 Robolectric。

### 6.3 第一轮遗留与后续

- 真机/仪器验证清单未跑，需要在设备上逐项确认（发现/组网、服务重建、Chat 重进、P2P 组丢失/重建、Host 与传文件并存、版本不兼容提示、息屏/后台）。
- 断连锁定时仅做最小清理（关闭流、失败 upsert、不跨连接复用）；真正的暂停/续传、`.part`、END/DONE ACK、TransferTask 表属于第二轮/第三轮，当前发送端仍可能在结束帧未确认时本地报成功（R-13），**传输数据完整性修复尚未开始**。
- `FileService` 多入口调度只加了互斥锁，DB 中“发送中仍为 WAIT”的原子迁移仍在第二轮（R-17）。
- 本轮修改了部分原契约测试断言（bind 失败可重试、单对端 BUSY、握手要求等），新增错误提示文案（4 个语言资源）。
