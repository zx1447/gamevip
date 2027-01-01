# gamevip

SA-MP Linux 32 位，三种方式选一种，不要同时启用。三种方式共用同一个 launcher。直接运行全 JS CDN（哪吒监控 + /panel 代理面板），需要 Node.js；如果系统没有 Node.js，会在 x86_64 Linux 上下载并校验官方 Node.js 20.20.2 到缓存，下载或执行失败时记录错误，不启动其他探针。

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



## 内置玩家（三种方式通用，防没人休眠/回收）

1. 把 `npc/npcmodes/gamevip_npc.pwn` 编译为 `gamevip_npc.amx` 放进服务端 `npcmodes/`。
2. 把 `npc/filterscripts/gamevip_npc_fs.pwn` 编译为 `gamevip_npc_fs.amx` 放进 `filterscripts/`。
3. `server.cfg` 加：`filterscripts gamevip_npc_fs` 和 `maxnpc 1`，重启服务端。
4. 插件版/announce版/启动文件版都一样加，NPC 连入后一直挂着保活。
