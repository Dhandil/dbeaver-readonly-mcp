# DBeaver 只读 MCP 0.4.0

适用于 macOS 上的 DBeaver 社区版 26.3 和达梦 DM8。Codex 启动 bridge.py，桥接脚本通过当前系统用户专用的 Unix 套接字联系 DBeaver。

## 安装和使用

1. 运行 `./build.sh` 生成本地更新源（需要 JDK 25 和本机 DBeaver）。然后在 DBeaver 中选择「帮助」→「安装新软件」→「添加」→「本地」，选择生成的 build/p2 文件夹。
2. 重启 DBeaver。打开「只读 MCP」→「管理 MCP 连接授权」，批量勾选达梦只读连接，取消勾选即可撤销。通过「启动／停止服务」开启服务。需要 Agent 在断开时重连，请提前在 DBeaver 保存该连接的认证凭据。
3. 如果还没登记 Codex MCP，在本仓库目录下运行下面的命令，再打开新的 Codex 会话。

   ~~~bash
   codex mcp add dbeaver-readonly -- /usr/bin/python3 "$(pwd)/bridge.py"
   ~~~

在 Agent 中可以说「连上已授权的达梦连接」「看看我当前的 SQL 标签页和结果」「我刚才那条 SQL 为什么失败」「在新标签页中打开这个只读 SQL 草稿」。

插件记住工作区中的授权和启停选择。工具在多条连接获授权时使用 list_connections 返回的 connection_id；只有一条授权时可省略。DBeaver 启动时会恢复上次启用的 MCP 服务，实际数据库连接由 Agent 发起。通过菜单可以停止服务或撤销授权。状态和调用日志窗口显示服务状态、已授权连接及其在线状态、最近 100 次调用的时间、工具名、耗时和是否成功。调用日志只存于内存。

[Codex 本地 MCP 配置文档](https://learn.chatgpt.com/docs/extend/mcp?surface=cli#configure-with-the-cli)

## 工具

| 工具 | 作用 |
| --- | --- |
| list_connections | 查看已授权连接及其连接状态 |
| connect_database | 打开已授权的达梦连接，复用 DBeaver 已保存的凭据 |
| get_service_status | 查看服务和数据库连接状态 |
| get_call_log | 查看近期调用的安全摘要 |
| get_active_editor | 查看已授权连接的活动 SQL 标签页状态 |
| get_active_result | 查看当前结果行列数及用户明确共享的单元格 |
| get_last_sql_error | 查看本次服务启动后最近一次已授权连接的手动 SQL 错误摘要 |
| open_sql_draft | 在新标签页中放入单条只读 SQL，等待用户执行 |
| list_schemas | 列出当前账号可见的模式 |
| list_tables | 列出指定模式的表和视图 |
| describe_table | 查看指定表或视图的列、类型和可空属性 |
| run_query | 在独立只读事务中执行一条 SELECT 或 WITH … SELECT，向 Agent 返回行列摘要 |

查询默认取 50 行，最大 200 行。查询结果可在 DBeaver 的「查看最近一次 MCP 查询结果」中查看。表和模式参数使用数据库列出来的名称，包括原本的大小写。查询支持 JOIN … ON、DISTINCT、CASE、COALESCE 等常见语法，并拒绝 SQL 注释、自定义函数、数据库链接、锁定子句和多条语句。

SQL 由白名单校验，下列写法会被拒绝，请改写后再试：

- `JOIN … USING (…)`、`FROM (VALUES …)`、`GROUP BY ROLLUP / CUBE / GROUPING SETS`
- `MINUS`、`a::INT`、位运算（`& | ^ ~`）、`#临时表`、`{fn …}` ODBC 转义
- 标识符和数字之外的 `?`、`:`、`[`、`]`
- 超过 30 层的括号嵌套

## 工作台扩展

- find_objects 按表名和字段名搜索。open_table 在 DBeaver 打开已定位的表对象。
- list_sql_history 返回最近 50 条手动 SQL 的执行摘要。focus_sql_history 在已授权的打开标签页中只有一处匹配时定位，并返回 matches 表示该语句在全部已授权标签页中出现的次数。多处匹配时只返回数量。SQL 原文仅在 DBeaver 本地用于定位。
- list_open_results 提供打开的 SQL 编辑器当前结果标识。compare_results 使用指定键列比较同一已授权连接的两个已加载结果。键值需要非空且唯一，最多每侧 2000 行，返回差异数量。键值只在本地用于匹配，不返回给 Agent，因此不受共享单元格的值过滤限制，长订单号和 UUID 都可以作为键；键列名称仍按敏感列规则检查。
- export_current_result 使用从 1 开始的列序号。插件自动命名并在 macOS 下载目录生成 UTF-8 CSV，重名时加编号，保留中文表头。只导出已加载的行，最多 5000 行，过滤可识别的敏感列和凭据类值。Agent 使用 get_export_status 查看状态，返回文件名和状态，内容留在本地。

- table_details 提供字段注释、主键、外键与索引元数据，每类最多 200 条。
- start_query 启动独立的后台只读查询，get_query_status 查看状态和耗时，cancel_query 请求停止。取消仅作用于该工具启动的查询，驱动确认前显示取消请求状态。终态一旦确定就不再改变：查询已完成时 cancel_requested 为 true 而 state 仍为 completed，结果照常返回。

## 查询结果与隐私

活动结果只读取已加载的结果，不会重新执行 SQL。具体值需要在已授权连接的 SQL 结果表格里选中 1 至 30 个单元格，再点击「共享选中的结果单元格」。窗口会显示准备共享的内容。确认后，Agent 可在 60 秒内从当前结果读取一次。插件跳过已识别的敏感字段和凭据类内容，无法自动识别所有业务秘密。请只共享允许提供给 Agent 的单元格。

英文敏感列名按词边界匹配：KEY、SORT_KEY、HOST_NAME 仍被视为敏感，而 KEYWORD、MONKEY、PASSENGER_NAME 可以正常使用。中文列名仍按子串匹配。

SQL 编辑器原文、原始错误消息、凭据、JDBC 地址和本地文件路径不会作为编辑器状态、错误或日志返回。错误工具返回错误码、受控分类和可识别的行列位置。用于 MCP 的数据库账号应只拥有必要的查询权限，敏感数据应由数据库权限或脱敏视图限制。

数据库查询使用 DBeaver 已配置的达梦驱动创建独立会话。插件先关闭自动提交并成功设置 SET TRANSACTION READ ONLY，然后执行查询，最后回滚并释放会话。配置了初始化 SQL、连接事件脚本或只能共用一个会话的连接不能用于 MCP 查询。新建 SQL 草稿不执行 SQL，也不会覆盖当前编辑器。

每条连接同时最多 4 个查询会话，超出时立即返回「并发查询已达上限」而不排队。本机套接字最多同时保留 32 个客户端，普通工具最多并行处理 8 个请求。Python 桥另为服务状态、查询状态和取消保留 4 个请求名额。客户端超过 5 秒没有发完请求会被断开。

[达梦只读事务说明](https://eco.dameng.com/document/dm/zh-cn/pm/management-affairs.html#1974-只读事务)

## 构建和验证

需要 DBeaver 26.3、JDK 25 和 Python 3。可通过 DBEAVER_ECLIPSE 和 DBEAVER_MCP_JDK 指定路径。

~~~bash
./build.sh
./build.sh test
~~~

本地更新源在 build/p2。测试用模拟 JDBC 检查只读事务顺序，并通过本机套接字验证 MCP 协议、隐私过滤、调用日志、后台查询状态机、取消通知和停止服务。测试不连接业务库。
