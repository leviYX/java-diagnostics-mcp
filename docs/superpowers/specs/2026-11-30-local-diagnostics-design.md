# 本机 Java 诊断 MCP v1

已确认选型：Java 21、Maven Wrapper、官方 MCP Java SDK、stdio。

## 边界与设计
MCP 工具只接受本机 JVM PID，不接受任意命令。jcmd 发现进程并驱动命名 JFR 录制；外部 asprof 执行 CPU、wall、alloc 采样。任务管理器负责单 PID 互斥、总并发限制、自动结束、手动结束、失败反馈与退出清理。只停止本工具命名的 JFR 录制；asprof 启动前检查已有会话。

默认采集 30 秒，范围 1–300 秒；默认每份产物 64 MiB，最多两个并发采集。JFR 使用 profile 配置、duration/maxsize，asprof 使用 start/stop 和 JFR 输出，之后调用官方转换器生成 HTML 火焰图。周期检测产物大小并停止超限任务；原生写入缓冲可能导致短暂超限，完成后严格校验。任务和产物目录每次运行隔离，PID 身份由进程启动时间固定，避免 PID 重用。

JFR 分析使用 RecordingFile 流式读取，输出事件计数、CPU/wall 采样热点、分配加权热点、GC 暂停、锁/park/I/O 等待摘要；指标明确单位和语义。报告是证据摘要，根因仍需结合业务验证。产物通过 MCP resource 返回有大小上限的文本内容，二进制 JFR 返回本机文件 URI，避免大文件进入模型上下文。

## 第一版工具
list_java_processes、get_jvm_info、get_capabilities、start_capture、get_capture_status、stop_capture、analyze_capture、get_artifact；额外 list_captures 便于找回任务。所有错误返回 isError，无 stdout 日志。

## 验证
JUnit 验证参数、命令超时、进程互斥与停止竞态、JFR 事件分析及资源读取限制。独立示例 JVM 通过真实 stdio MCP 客户端验证发现、采集、停止、分析和产物；asprof 安装在项目 .tools 下并验证本机支持的采样模式。

## 第一版限制
仅本机同用户、同 PID 命名空间。无远程/K8s、无 Web UI、无持久任务恢复；重启后文件保留，任务索引不恢复。采集开销与事件/频率有关，不保证零开销。JDK 21 构建运行，目标 JDK 11+ 的 JFR 和跨 JDK attach 需按环境验证。
