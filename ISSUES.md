# 问题清单

DBeaver 只读 MCP（v0.4.0，仅达梦 DM8）的代码审查结论与处理状态。

- 已修复：30 项
- 已排除（初判有误）：1 项
- 保留：1 项

## 已修复

### 第一组：低风险修补

| # | 问题 | 修复 | 位置 |
| --- | --- | --- | --- |
| 1 | `get_export_status` 不返回文件名，与 README 承诺不符 | `exportState` 由 `String` 改为 `Map`，保存 `filename` / `rows` / `columns` | `WorkbenchTools` |
| 2 | `queryStatus` 的 `elapsed_ms` 在查询结束后仍持续增长 | `QueryJob` 增加 `end` 字段，终态写入后固定耗时 | `DatabaseTools` |
| 3 | `start_query` 漏捕 `Error`，导致后台查询槽位被永久占用 | `catch (Throwable)`，并在 `finally` 写入结束时刻 | `DatabaseTools` |
| 4 | `Error` 逃逸可永久杀死服务线程，且无法通过菜单恢复 | `dispatch` / `serve` 兜住非致命 `Error`；新增 `alive()`；`startServer` 检测死线程后先 `stopServer()` 再重启；`statusText` 增加「服务异常停止」 | `SocketServer`、`McpPlugin` |
| 5 | 授权偏好 JSON 损坏会让状态对话框和启停命令抛未捕获异常 | `approvedProfiles` 捕获解析异常，写入 `approvalProblem` 并返回空列表 | `McpPlugin` |
| 6 | `rollback()` 失败会掩盖原始异常 | 异常路径改用 `addSuppressed`，成功路径仍上报回滚失败 | `DamengReadOnly` |
| 7 | `activeResult()` 无条件消耗共享快照，切换标签页即丢失 | 仅在快照有效或已过期时清除，编辑器不匹配时保留 | `WorkbenchTools` |
| 8 | `bridge.py` 的标识符长度上限（128）与插件侧（80）不一致 | 新增 `RESULT_ID`（maxLength 80），用于 `execution_id` / `left_result_id` / `right_result_id` / `query_id` | `bridge.py` |
| 9 | 多处缺 null 检查 | `McpCommands.activePlugin()` 统一处理插件未启动；`dialog.getResult()` 判空；`activeEditor` 判 `getTitle()` 为 null；状态对话框在插件消失时停止刷新 | `McpCommands`、`WorkbenchTools` |
| 10 | 草稿标题计数器每次启动归零，会与已有标签页重名 | `uniqueDraftTitle()` 先扫描已打开编辑器标题，跳过被占用的编号 | `WorkbenchTools` |
| 11 | 导出大小限制按字符数计，中文场景实际文件可达约 6MB | 新增 `utf8Size()`，按 UTF-8 字节累计 | `WorkbenchTools` |
| 12 | `getCloseTime()` 为 0 时把未完成的执行记成 1970 年 | `closeTime <= 0` 直接跳过 | `WorkbenchTools` |
| 13 | `authorize()` 无条件清空审计日志 | 仅在服务曾启用时清理 | `McpPlugin` |

### 第二组：并发正确性与性能

| # | 问题 | 修复 | 位置 |
| --- | --- | --- | --- |
| 14 | `start_query` 完成/取消竞态：已成功的查询被迟到的取消请求改写成 `canceled`，结果被静默丢弃 | `QueryJob` 改为 `synchronized` 状态机，终态不可变；`summary` 仅在 `state == "canceled"` 时为空；`statement.cancel()` 移出锁外 | `DatabaseTools` |
| 15 | `compare` / `export` 在 UI 线程逐单元格跑正则，最多约 15 万次匹配，界面冻结数秒 | UI 线程只做 `capture()` 快照，隐私过滤、键值匹配、CSV 拼接与写盘全部下沉到 worker 线程 | `WorkbenchTools` |

### 第三组：服务可用性与安全边界

| # | 问题 | 修复 | 位置 |
| --- | --- | --- | --- |
| 16 | `readLine` 无超时，同用户进程连上后保持沉默即可永久卡死服务 | 改非阻塞轮询，5 秒内没发完请求即断开 | `SocketServer` |
| 17 | 单线程串行处理，一个慢请求会阻塞包括 `cancel_query` 和 `get_service_status` 在内的全部请求 | `serve()` 只负责 accept，每个连接交给虚拟线程 | `SocketServer` |
| 18 | 并发后无会话数上限，可能耗尽达梦连接 | 每条连接 `Semaphore(4)`，超出立即返回「并发查询已达上限」而不排队 | `DatabaseTools` |
| 19 | `PRIVATE_FIELD` 子串匹配误伤普通列名 | 改词边界匹配：`KEYWORD` / `MONKEY` / `PASSENGER_NAME` 不再被拦，`KEY` / `SORT_KEY` / `HOST_NAME` 仍算敏感；中文列名保持子串匹配 | `WorkbenchTools` |
| 20 | `PRIVATE_VALUE` 拦掉 16 位订单号和无连字符 UUID，而这些正是 `compare_results` 键列的典型取值 | 新增 `keyValue()`：键值只在本地用于匹配、从不返回给 Agent，跳过值过滤；键列名称仍按敏感列规则检查 | `WorkbenchTools` |
| 21 | `boundedValue` 对 `Number` 调用 `toString()`，在 UI 线程最多执行 12.8 万次 | 只对 `String` 判长度，`Number` / `Boolean` 交给 worker 线程处理 | `WorkbenchTools` |
| 22 | `focus_sql_history` 用 `indexOf` 只能定位到首个匹配 | 返回 `matches` 次数，大于 1 时调用方可知道定位不唯一 | `WorkbenchTools` |
| 23 | 旧单连接授权格式从不写回，无法扩展为多连接 | 新增 `migrateApproved()`，在 `restore()` 和 `toggle()` 中一次性迁移 | `McpPlugin` |
| 24 | `bridge.py` 不处理 `notifications/cancelled`，取消后仍阻塞到超时 | `tools/call` 移到工作线程，主循环继续读 stdin；被取消的调用不再返回结果；stdin 关闭后 join 在途线程避免响应丢失 | `bridge.py` |
| 25 | `smoke.py` 按响应位置断言，并发后顺序不再保证 | 改为按 id 匹配，新增取消用例（Java 端遇到 `SLOW` 关键字 sleep 2 秒） | `tests/smoke.py`、`tests/io/github/dhandil/dbeaver/mcp/Smoke.java` |
| 26 | README 与实现不符（语法支持面、导出状态、取消语义、键值规则） | 补充被拒绝的 SQL 写法、并发上限与读取超时、键值放宽、取消终态语义、敏感列词边界规则 | `README.md` |

### 第四组：复查后的补充修复

| # | 问题 | 修复 | 位置 |
| --- | --- | --- | --- |
| 27 | 停止或重启后，已接受的旧请求可能使用新服务的授权 | 停止时关闭现有客户端。请求绑定接受它的服务及其授权快照 | SocketServer、McpPlugin |
| 28 | JDBC 会话有上限，但套接字客户端和桥接线程没有上限 | 限制套接字客户端和普通在途请求，为桥接的状态和取消调用预留容量 | SocketServer、bridge.py |
| 29 | 后台查询尚未结束时，重复取消会再次调用 JDBC 驱动 | 同一个查询只接受一次取消请求 | DatabaseTools |
| 30 | 多个标签页有相同 SQL 时，历史定位可能误报唯一匹配 | 统计全部已授权的打开标签页，只在唯一匹配时定位 | WorkbenchTools |

旧插件 ID 的卸载和重新授权步骤已补充到 README。


## 已排除（初判有误）

**`table_details` 的模式转义不一致** —— 最初认为 `getColumns` 用转义后的模式而 `getPrimaryKeys` / `getImportedKeys` / `getIndexInfo` 传原始名是 bug。核对 JDBC 规范后确认：`getColumns` 的 schema/table 参数确实是 pattern（需转义），而另外三个方法的 table 参数要求「must match the table name as it is stored in the database」，是精确名。现有实现正确，无需修改。

## 保留问题

### `connect()` 在驱动阻塞期间无超时

**现象**

`DatabaseTools.connect()` 调用 `container.connect(new VoidProgressMonitor(), true, true)`。`VoidProgressMonitor` 不可取消、无超时。若 TCP 连接建立后数据库不回认证包（半开连接、实例假死、防火墙丢包），该调用会无限期阻塞。

**后果**

阻塞的线程会占住该连接的一个并发 slot（上限 4 个）。bridge 侧 35 秒超时后 Agent 收到错误，但插件侧线程仍挂着。连续重试 4 次后 4 个 slot 全部占满，该连接的所有工具开始返回「并发查询已达上限」，且不会自愈，只能重启 DBeaver。

**已验证的事实**（来源：DBeaver `devel` 分支源码 + 达梦官方《DM JDBC 编程指南》）

1. `DataSourceDescriptor.connect` 全流程只有两个 `monitor.isCanceled()` 检查点：驱动文件校验之后、连接建立之后。真正耗时的 `openDataSource` 期间没有检查点。
2. DBeaver 在第二个检查点处有明确注释：`A driver may return successfully after ignoring interruption during initialization.` —— 官方承认驱动可能忽略中断。
3. `JDBCExecutionContext.connect` 内没有任何 `monitor.isCanceled()`，也没有 `DriverManager.setLoginTimeout` 或 `Connection.setNetworkTimeout`。
4. `DBPConnectionConfiguration` 没有 `connectTimeout` / `loginTimeout` / `socketTimeout` / `queryTimeout` / `networkTimeout` 任何字段，只有 `keepAliveInterval` / `closeIdleConnection` / `closeIdleInterval` 三个保活与空闲回收设置。连接超时完全依赖驱动属性。
5. 达梦驱动支持的连接串属性（官方表 4.2）：

   | 属性 | 含义 | 单位 | 默认值 |
   | --- | --- | --- | --- |
   | `connectTimeout` | 连接数据库超时 | 毫秒 | 5000（5 秒），`0` = 无限制 |
   | `socketTimeout` | 网络通信链路超时 | 毫秒 | `0` = 不限制 |
   | `sessionTimeout` | 会话超时 | 秒 | `0` = 暂未设置，`-1` = 无限制 |

   **`loginTimeout` 不在达梦的属性表中**，网上连接池示例里的 `loginTimeout` 是 MySQL 驱动风格参数，达梦大概率忽略。

**结论**

- 自定义 monitor 超时的方案不可行：驱动阻塞期间没有任何代码会读取取消标志。
- `connectTimeout` 默认已有 5 秒，TCP 握手阶段不会无限挂起。
- 真正没有兜底的是 `socketTimeout` 默认 `0`（不限时），它覆盖登录认证与后续通信。

**候选方案**

| 方案 | 做法 | 代价 |
| --- | --- | --- |
| A | `connect_database` 校验 `socketTimeout`，为 `0` 或缺失则拒绝连接 | 破坏性变更：现存连接绝大多数是默认值，升级后需逐个补配置 |
| B | `connect()` 放虚拟线程 + `future.get(20s)` 超时返回错误 | 悬挂线程仍占 slot，slot 耗尽问题依然存在，收益有限 |
| C | 不改连接行为，README 写明建议配置 `socketTimeout`；`connect_database` 连接失败时在错误里附带提示（只提示，不拒绝） | 零风险，但耗尽问题仍然存在 |

**当前决定**：保留问题，暂不修改。倾向方案 C。

**补充说明**

- `raw.githubusercontent.com` 在本环境不可直接抓取，源码通过 `cdn.jsdelivr.net/gh/dbeaver/dbeaver@devel/...` 读取。`devel` 分支与本地 26.3 可能有细微差异。
- 有第三方资料称 `connectTimeout` 默认是 `0`，与官方文档的 `5000` 矛盾，建议以实测为准。

## 验证状态

`./build.sh test` 通过，覆盖：SQL 校验、只读事务（模拟 JDBC）、MCP 往返、隐私过滤、调用日志、后台查询状态机（含 500 轮竞态）、取消通知、停止服务、旧协议响应拒绝。

以下改动依赖 DBeaver UI，冒烟环境无法覆盖，需要在 DBeaver 中实测：

- `get_export_status` 导出后是否返回 `filename`
- 连续两次 `open_sql_draft`，标题是否不重复
- 共享单元格后切走标签页再切回，`get_active_result` 是否还能读到
- `focus_sql_history` 对重复语句返回的 `matches` 是否大于 1
- 用 `SORT_KEY` / `KEYWORD` 作 `compare_results` 的键列，以及用 UUID 或 16 位单号作键值
- 同时发 5 个以上 `run_query`，第 5 个是否返回「并发查询已达上限」
