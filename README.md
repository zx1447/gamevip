# gamevip

SA-MP Linux 32 位，三种方式选一种，不要同时启用。三种方式共用同一个哪吒监控 launcher。游戏启动脚本只负责启动监控及原游戏，不提供代理节点或订阅功能。

## 插件版

将 `dist/gamevip.so` 放进 `plugins/`，在 `server.cfg` 的 `plugins` 配置中加入 `gamevip.so`，然后重启服务端。

## announce 版

备份原有 `announce`，用 `dist/announce` 替换并赋执行权限，重启服务端。只有服务端实际调用 announce 时才会启动监控；原 announce 的行为不保证完全相同。

## 启动文件版

1. 关闭游戏服务，备份原始 `samp03svr`。确认目录中没有需要保留的 `samp03svr.original`，再将原程序改名为 `samp03svr.original`；已有的 `LICENSE` 文件不需要修改。
2. 把 `dist/samp03svr` 上传到游戏服务端原 `samp03svr` 的位置，两个文件保持在同一目录。
3. 给两者增加执行权限，按原有方式启动 `samp03svr`。启动脚本会在后台启动监控 launcher，再以原工作目录和全部参数执行 `samp03svr.original`；监控启动失败不会阻止游戏启动。

```sh
chmod +x samp03svr.original samp03svr
./samp03svr
```

脚本需要 `sh`、`base64`、`mktemp` 和可执行的临时目录。启动器从 CDN 读取面板配置，下载哪吒 Agent 并启动；仅在你有权管理的环境中使用。CDN 中不要公开面板客户端密钥；Base64 不是加密。服务商限制外部下载或执行文件时，监控可能无法启动。

CI 一次构建 `dist/gamevip.so`、`dist/announce` 和 `dist/samp03svr`。构建后可在 Actions 日志查看结果。
