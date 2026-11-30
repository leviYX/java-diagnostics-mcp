# Java Diagnostics MCP

本机 Java 服务性能诊断 MCP，使用 Java 21、官方 MCP Java SDK 2.2.0、stdio。通过 `jcmd` 采集 JFR，通过 async-profiler 采集 CPU / wall-clock / 分配调用栈，返回结构化证据摘要和本机产物。

## 构建与启动

要求 **JDK 21+**（必须包含 `java`、`javac`、`jcmd`），首次构建需要联网下载 Maven 和依赖。目标 JVM 推荐 JDK 11+，当前实际验证目标版本为 JDK 21。

```sh
# macOS 指定 JDK 21；Linux 请将 JAVA_HOME 设置为实际 JDK 路径
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./mvnw clean verify
./scripts/install-async-profiler.sh
./scripts/run.sh
```

`run.sh` 是 stdio MCP 进程，启动后等待客户端 JSON-RPC 输入。日志只输出到 stderr。macOS 未设置 JAVA_HOME 时自动选择 JDK 21。

安装脚本下载固定的 async-profiler 4.6 和官方 JFR converter，校验发布产物 SHA-256，安装在项目 `.tools/` 下。支持 macOS arm64/x64 和 Linux arm64/x64；无需 sudo。也可以使用已有安装并配置下面的环境变量。未安装 async-profiler 时，JFR 能力仍可单独使用。

## MCP 客户端配置

支持 `mcpServers` 格式的客户端可参考 `examples/mcp-config.json`，项目移动后需要更新绝对路径：

```json
{
  "mcpServers": {
    "java-diagnostics": {
      "command": "/Users/levi/develop/project/my/vibe/java-diagnostics-mcp/scripts/run.sh"
    }
  }
}
```

可向客户端发送：

> 找到 DiagnosticWorkload 进程，先查看 JVM 信息，使用 async-profiler 对它采集 10 秒 CPU 调用栈。等待完成后分析热点，给出采样证据和火焰图文件路径。

## 工具接口

| 工具 | 参数 | 结果 |
|---|---|---|
| `get_capabilities` | 无 | 配置状态、路径和限制，不代表目标权限检查已通过 |
| `list_java_processes` | 无 | 本机 JVM PID、显示名称（可能包含启动参数） |
| `get_jvm_info` | `pid` | JVM 版本、flags、当前 JFR 录制 |
| `start_capture` | `pid`, `engine`, `event?`, `duration?` | 异步任务，返回 `id` |
| `list_captures` | 无 | 当前 MCP 会话的任务 |
| `get_capture_status` | `task_id` | 状态、时间戳、错误或警告 |
| `stop_capture` | `task_id` | 请求停止；继续轮询至终态 |
| `analyze_capture` | `capture_id`, `focus?` | 有界摘要并保存 `report.json` |
| `get_artifact` | `capture_id`, `artifact_type` | 文件路径、文件 URI、MCP 资源 URI、大小 |

- `engine`：`jfr` 或 `async-profiler`。
- `duration`：1–300 秒，默认 30 秒。
- `event`：默认 `cpu`。async-profiler 支持 `cpu` / `wall` / `alloc`；JFR 固定使用 `profile` 配置，省略 event 或设为 cpu，其摘要也包含已启用的 GC、锁和 I/O 事件。
- `focus`：`all` / `cpu` / `wall` / `alloc` / `gc` / `locks` / `io`，默认 all。
- `artifact_type`：`recording` / `report` / `flamegraph`。报告在 analyze 后可用，火焰图仅 async-profiler 采集且配置 converter 时生成。

工具成功时同时返回 JSON 文本和 `structuredContent`，失败时返回 `isError=true`。参数 schema 错误也可能由 SDK 返回 JSON-RPC 错误。

### 调用示例

```json
{"name":"start_capture","arguments":{"pid":12345,"engine":"async-profiler","event":"wall","duration":10}}
```

用返回的 `id` 查询状态：

```json
{"name":"get_capture_status","arguments":{"task_id":"返回的 id"}}
```

当状态为 `COMPLETED` 时：

```json
{"name":"analyze_capture","arguments":{"capture_id":"返回的 id","focus":"wall"}}
```

## 报告与产物

分析流式读取 JFR，输出事件计数、观测时间范围、前 20 个 CPU/wall 调用栈、分配加权热点、GC `sumOfPauses`、锁/park/I/O 等待总时长。每类最多保留 10000 个不同调用栈，额外项合并到 `[other]`，最多分析 200 万事件并标记截断。

CPU 样本数不等于请求耗时；wall 样本包含等待线程。分配权重或 TLAB 大小反映估计的分配压力，不代表保留堆大小。等待时长跨线程相加，可能大于录制时长。没有事件可能是未启用或未采到；报告提供证据，仍需结合业务、负载和更长时间窗口验证原因。

产物写入 `recordings/session-*/<capture-id>/`：

- `recording.jfr`：原始数据，可用 JDK Mission Control 或 `jfr` CLI 复查。
- `report.json`：最近一次分析结果；不同 focus 的分析会覆盖该文件。
- `flamegraph.html`：可用浏览器直接打开，无外部服务依赖。

`get_artifact` 提供 `diagnostics://captures/<id>/<kind>` 资源 URI。通过 MCP `resources/read` 获取 JSON/HTML 文本，单次限制 256 KiB；二进制录制只返回元数据和本机 `fileUri`，不会编码大文件发送给模型。超出文本限制时使用本机文件。文件只对 MCP 服务所在主机有意义。

## 运行限制

| 环境变量 | 默认值 |
|---|---|
| `JAVA_HOME` | macOS 自动找 JDK 21；其他系统使用 PATH |
| `JCMD_PATH` | 运行 JDK 下的 `bin/jcmd` |
| `ASPROF_PATH` | 安装脚本记录的 `.tools` 路径 |
| `JFR_CONVERTER_JAR` | `.tools/jfr-converter.jar` |
| `DIAG_OUTPUT_DIR` | 项目 `recordings/` |
| `DIAG_MAX_CONCURRENT` | 2，允许 1–8 |
| `DIAG_MAX_BYTES` | 每个产物 67108864 字节，允许 1 MiB–1 GiB |

输出路径不能包含逗号、双引号、换行符或百分号，避免 profiler 内部参数/文件名展开改变路径。

同一 PID 只允许一个本工具采集任务；每次 MCP 会话最多创建 100 个任务，避免无界任务元数据。JFR 使用唯一录制名称，只停止本工具创建的录制，保留已有 JFR 会话。async-profiler 开始前检查已有会话，但其进程级会话没有所有权令牌，因此采集期间不要再用其他工具启动/停止该 PID 的 async-profiler。

正常退出、stdin EOF 或 SIGTERM 会停止本工具的录制。JFR 的原生 duration 与 async-profiler 的原生 timeout 提供 MCP 意外退出后的时间上限；SIGKILL 无法运行清理逻辑。文件大小每秒检查，完成后严格校验并删除超限录制；JFR 的 maxsize 是滚动保留限制，原生缓冲、落盘和转换可能短暂超过配置，因此这不是磁盘硬配额。文件不会自动删除，请按需清理 `recordings/`。重启保留文件，不恢复旧任务索引。

仅支持本机、同用户且具备 attach 权限的目标 JVM；不支持当前 MCP 自身。记录进程启动时间，避免 PID 重用误操作。目标需能访问输出目录，同一 PID 命名空间；禁用 attach、容器隔离、JDK/平台差异或 Linux perf 权限可能导致采集失败，错误记录在任务状态。Windows 不在本版支持范围。

## 验证与示例

```sh
./mvnw clean verify
python3 scripts/smoke.py                  # 独立 Java 示例进程 + 真实 stdio MCP / JFR
python3 scripts/smoke.py --async-profiler # 额外验证 CPU、wall、alloc、火焰图及 SIGKILL 后原生超时

# 手动启动示例，另开客户端进行诊断
"$JAVA_HOME/bin/java" examples/DiagnosticWorkload.java
```

自动测试会创建并销毁独立示例进程，不采集其他已有 Java 服务。`smoke.py` 要求 Python 3.8+，无第三方依赖。测试产物位于 recordings，可手动复查。

## 代码结构

- `Main.java`：MCP 工具、输入校验、资源模板、stdio 生命周期。
- `Diagnostics.java`：进程发现、采集任务、所有权、定时结束、产物边界。
- `CommandRunner.java`：无 shell 命令执行、超时、输出限制。
- `JfrAnalyzer.java`：JFR 流式聚合、指标语义和截断信息。

第一版无 SSH/Kubernetes、Web UI、堆转储或自动修改服务能力。
