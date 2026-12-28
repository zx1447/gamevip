# gamevip

SA-MP 32-bit，两种装法二选一即可：

**插件版**：`dist/gamevip.so` 放进 `plugins/`，`server.cfg` 加一行：

```
plugins gamevip.so
```

**announce 版**：`dist/announce` 覆盖服务端目录里的 `announce` 文件，保持执行权限，重启服务端即可，不用改 `server.cfg`。
