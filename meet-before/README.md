# meet-before-ai（去重服务）

本目录是 JavDB 采集去重服务（Java，零依赖 JDK 实现）。
完整说明（流程、接口、部署、运维、待办）见上一级目录的 [`../README.md`](../README.md)。

快速命令：

```bash
./build.sh    # javac 编译并打成 meet-before-ai.jar
./start.sh    # 读取 config.env 后台启动（日志 logs/meet-before-ai.log）
./stop.sh     # 停止
```

服务器上由 systemd 托管：`systemctl status|restart meet-before-ai`。
