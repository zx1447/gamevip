# 原版 MC 26.4.1 假人 + Ping 伪装调研

> 2026-12-29 实查 `/tmp/server.jar`（bundler，62MB）：内层
> `META-INF/versions/26.4.1/server-26.4.1.jar`，7,942 class，未混淆，
> class major 69 = Java 25，protocol 779，主类 `net.minecraft.server.Main`
> （`META-INF/main-class`）。本地只有 JDK 21
> （`~/workspace/tools/jdk-21.0.13.1+2`）：`javap` 能读 Java 25 class，
> `javac` 不能引用（`bad class file: version 69.0, should be 65.0`，已实测）。
> 结论：直连 API 代码必须在 CI 用 JDK 25 编译；纯反射代码可用 JDK 21 编译
> （产物 class 65 在 Java 25 上照常跑），代价是无编译期检查。

## 0. 结论先行

| 需求 | 纯反射/直连能做 | 必须 patch 原版 class |
|---|---|---|
| `op jiaren` 生成随机名假人进玩家列表 | ✅ 全部：`ServerPlayer` 构造 + `EmbeddedChannel` 假连接 + `PlayerList.placeNewPlayer`，都是 public | 否（但要先拿到 server 实例，见下） |
| `op guanjiaren` 移除 | ✅ `PlayerList.remove(player)` public | 否 |
| 假人不被踢（keepalive/idle） | ✅ 子类化 `Connection` 拦截 keepalive 自动回，或反射改私有字段 | 否 |
| `op p1/p2` ping 人数真实+1、sample 带假名 | ❌ 无任何 public 入口改人数 | ✅ 二选一 patch：`MinecraftServer.buildPlayerStatus()`（private）或 `ServerStatusPacketListenerImpl.handleStatusRequest()`；只改这 1 个 class 的 1 个方法，方法体里调我们自己的 `PingHook.adjust(status)` |
| 拿到 `MinecraftServer/DedicatedServer` 实例 | ❌ 无静态单例（无 `getServer()` 静态方法，`spin()` 的实例只在 Main 局部变量里） | ✅ patch 1 处捕获：`DedicatedServer` 构造尾 / `MinecraftServer` 构造尾 / `DedicatedServer.handleConsoleInputs()` 入口，调 `VanillaHooks.onServer(this)` 存静态引用。或 Bootstrap 自己起线程时……不行，Main 内部创建，外部拿不到 |
| 控制台命令拦截 `op jiaren` 等 | 若 Bootstrap 已接管 stdin 并在转发前拦截，则不需要 | 否则 patch `DedicatedServer.handleConsoleInputs()`（`this` 即 server，顺带解决实例捕获，一石二鸟） |
| 出生点区块常加载 | 26.4.1 已无 `spawnChunkRadius` gamerule（见 §5），靠假人本身站在出生点加载区块 | 否 |

最小 patch 集 = 2 个 class 各 1 个方法入口注入一行静态调用：
`DedicatedServer.handleConsoleInputs()`（实例捕获+命令拦截，若 stdin 已被
Bootstrap 接管则只需构造尾捕获）+ `MinecraftServer.buildPlayerStatus()`
返回值调整（或 status listener）。其余全是新增 `vanilla/*` 类，不动原版逻辑。

## 1. 关键签名（javap -p 实测）

```java
// net.minecraft.server.level.ServerPlayer
public ServerPlayer(MinecraftServer server, ServerLevel level,
                    GameProfile profile, ClientInformation clientInfo);
public ServerGamePacketListenerImpl connection;   // public 字段，placeNewPlayer 时赋值
public ServerLevel level();  public boolean allowsListing();
public void resetLastActionTime();  public boolean setGameMode(GameType);

// com.mojang.authlib.GameProfile（authlib 13.0.85，record）
public GameProfile(UUID id, String name);
public GameProfile(UUID id, String name, PropertyMap properties);
UUID id(); String name();

// net.minecraft.server.players.PlayerList（abstract，实际 DedicatedPlayerList）
public void placeNewPlayer(Connection conn, ServerPlayer player, CommonListenerCookie cookie);
public void remove(ServerPlayer player);
public List<ServerPlayer> getPlayers();  public int getPlayerCount(); // = players.size()
public int getMaxPlayers();  public int getViewDistance();

// net.minecraft.server.network.CommonListenerCookie（record）
public CommonListenerCookie(GameProfile, int latency, ClientInformation,
                            boolean transferred, ClientDebugInfo);
public static CommonListenerCookie createInitial(GameProfile, boolean transferred);
   // = (profile, 0, ClientInformation.createDefault(), transferred, new ClientDebugInfo())

// net.minecraft.server.level.ClientInformation（record）
public ClientInformation(String language, int viewDistance, ChatVisiblity,
    boolean chatColors, int modelCustomisation, HumanoidArm mainHand,
    boolean textFilteringEnabled, boolean allowsListing, ParticleStatus);
public static ClientInformation createDefault();
   // = ("en_us", 2, FULL, true, 0, DEFAULT_MAIN_HAND, false, false, ALL)
   // ⚠️ allowsListing=false：ping sample 里显示 "Anonymous Player"（NIL_UUID），
   //    要显示假名必须自己构造 allowsListing=true 的 ClientInformation

// net.minecraft.network.Connection extends SimpleChannelInboundHandler<Packet<?>>
public Connection(PacketFlow receiving);          // 服务端侧传 PacketFlow.SERVERBOUND
public void send(Packet<?>);                      // 未连接时进 pendingActions 队列，不 NPE
public void send(Packet<?>, ChannelFutureListener, boolean flush);
public boolean isConnected();                     // channel != null && channel.isOpen()
public boolean isMemoryConnection();              // channel instanceof LocalChannel
public String getLoggableAddress(boolean);        // address==null 时返回 "local"
public PacketListener getPacketListener();
   // ⚠️ private Channel channel / SocketAddress address 只有 channelActive() 赋值
   // ⚠️ setupInboundProtocol() 直接 channel.writeAndFlush(task)，channel==null 必 NPE

// net.minecraft.server.network.ServerGamePacketListenerImpl
public ServerGamePacketListenerImpl(MinecraftServer, Connection, ServerPlayer, CommonListenerCookie);
   // placeNewPlayer 内部自己 new，不要我们建；构造里 player.connection = this
public void tick();  public void resetPosition();  public boolean hasClientLoaded();
   // private markClientLoaded() / waitingForRespawn / clientLoadedTimeoutTimer

// net.minecraft.server.network.ServerCommonPacketListenerImpl（父类）
public void handleKeepAlive(ServerboundKeepAlivePacket);   // public，可直接调
public void send(Packet<?>);  public void disconnect(Component);
   // private keepAliveTime / keepAlivePending / keepAliveChallenge / closed / latency

// net.minecraft.server.MinecraftServer（abstract，实际 DedicatedServer）
public PlayerList getPlayerList();  public final ServerLevel overworld();
public ServerStatus getStatus();    public void invalidateStatus(); // lastServerStatus=0
public int getPlayerCount();        public int getMaxPlayers();    // DedicatedServer 覆写
public boolean hidesOnlinePlayers();// DedicatedServer 覆写，读 hide-online-players
public GameRules getGameRules();    public WorldData getWorldData();
public boolean isSameThread();      public void execute(Runnable);  // BlockableEventLoop
private ServerStatus buildServerStatus();        // ⚠️ private
private ServerStatus.Players buildPlayerStatus();// ⚠️ private，ping 人数唯一来源
// DedicatedServer: public DedicatedPlayerList getPlayerList(); getProperties();
//   public void handleConsoleInput(String); public void handleConsoleInputs();
```

## 2. placeNewPlayer 实际做了什么（字节码）

顺序：`nameToIdCache.add(nameAndId)`（假名会进 usercache.json）→ 打
`{}[{}] logged in with entity id {} at ...` 日志（address 为 null 显示
`local`，设了假地址显示假地址）→ `new ServerGamePacketListenerImpl` →
`connection.setupInboundProtocol(GameProtocols.SERVERBOUND_TEMPLATE.bind(...), listener)`
（⚠️ 这里 deref channel，裸 `new Connection(SERVERBOUND)` 必 NPE，且此时
玩家还没进列表，异常会中断）→ `suspendFlushing()` → 发一串登录包
（ClientboundLoginPacket/难度/能力/物品栏/配方/权限/记分板，全部走
`listener.send` → `connection.send`）→ `invalidateStatus()` → 广播
`multiplayer.player.joined` 黄字 → `listener.teleport(x,y,z,yaw,pitch)` →
`sendServerStatus(getStatus())` → 给假人发全员 PlayerInfo → 
`players.add(player); playersByUUID.put(uuid, player)` → 广播假人
PlayerInfo 给所有人（真人 Tab 列表出现假名）→ `sendLevelInfo` →
`level.addNewPlayer(player)`（进世界、ChunkMap 开始跟踪、加载区块）→
bossbar/effects/背包初始化 → `notificationManager.playerJoined` →
`resumeFlushing()`。

正常登录的参照实现是
`net.minecraft.server.network.config.PrepareSpawnTask$Ready.spawn(conn, cookie)`：
`waitForEntities` → `new ServerPlayer(server, spawnLevel, cookie.gameProfile(),
cookie.clientInformation())` → `loadPlayerData`（有存档才 load，假人跳过即可）
→ `player.snapTo(spawnPosition, yaw, pitch)` → `placeNewPlayer(...)`。
假人照抄这条路，只是 spawnPosition 自己取出生点、conn 换假连接。

`remove(player)`：awardStat(LEAVE_GAME) → `save(player)`（⚠️ 会写
`world/playerdata/<uuid>.dat` + stats/advancements，随机名每次新 UUID 会
攒垃圾文件；用离线 UUID `UUIDUtil.createOfflinePlayerUUID(name)` /
`NameAndId.createOffline(name)` 且名字池固定复用可避免，见 §6）→
下马/末影珍珠清理 → `level.removePlayerImmediately` → `players.remove` +
`playersByUUID/stats/advancements.remove` → 广播
`ClientboundPlayerInfoRemovePacket`。注意 remove 不发 "left" 聊天消息
（那在 `ServerGamePacketListenerImpl.removePlayerFromWorld()` 里，正常断线
路径才走），所以 `guanjiaren` 静默消失；想要 left 消息就走
`player.connection.disconnect(Component)` 让原版断线流程自己 remove
（见 §4 移除二选一）。

## 3. 假连接：EmbeddedChannel（必须，不能裸 Connection）

netty-transport 里有 `io.netty.channel.embedded.EmbeddedChannel`
（libraries 已带）。exvipX2 的 `AmbientResident.spawnFakePlayer` 已在
Paper 上实证这套打法（反射版），原版照搬：

```java
Connection conn = new FakeConnection();              // 子类，见下
EmbeddedChannel channel = new EmbeddedChannel();
channel.pipeline().addLast("packet_handler", conn);
channel.pipeline().fireChannelActive();              // -> conn.channelActive: channel/address 赋值
// 可选反射把 Connection.address 改成 127.0.0.1:随机端口，日志好看；不改显示 "local"
```

细节：
- 不需要装 decoder/encoder/UnconfiguredPipelineHandler：`setupInboundProtocol`
  写出的 `InboundConfigurationTask` 和所有出站 Packet 只会进
  EmbeddedChannel 的 outbound 队列，没人消费也无害——但队列会涨
  （区块包！），必须处理，见下。
- `isMemoryConnection()` 对 EmbeddedChannel 返回 false（不是 LocalChannel），
  `PlayerChunkSender(memoryConnection=false)` 走正常限速发区块包，
  反正我们丢弃，无所谓；想要 true 只能反射改 channel 类型，不值得。
- 出站包处理二选一：
  - **A（推荐）子类吞包**：`FakeConnection extends Connection` 覆写
    `send(Packet, ChannelFutureListener, boolean)`：keepalive 包自动回
    （§4），其余直接吞掉不调 super。零队列、零 drain。代价：
    `ChannelFutureListener` 永不回调——原版对假人发的包里没有依赖回调
    继续流程的（断线包回调是关 channel，我们自己关），可接受。
  - B 原样发送 + 每秒 `channel.runPendingTasks()` 后 drain
    `channel.outboundMessages()` 并 `ReferenceCountUtil.release`。
    注意 `Connection.sendPacket` 在非 eventLoop 线程时把发送排进
    EmbeddedEventLoop，不 `runPendingTasks()` 包根本不进 outbound 队列。
    exvipX2 用的是 B + 反射改 keepAlive 字段；原版直连子类化更干净。
- **把假连接登记进连接列表（关键一步）**：`Connection.tick()` 只由
  `ServerConnectionListener.tick()` 对其 `connections` 列表逐个调，
  而 `Connection.tick()` 内部才调 `packetListener.tick()`（即
  `ServerGamePacketListenerImpl.tick()` → `tickPlayer()` →
  `player.doTick()` + `keepConnectionAlive()`）。假连接没走握手、
  不在列表里，listener 就永不 tick：假人不做 doTick（不落地面、
  不更新区块跟踪位置）、keepalive 也不计时（不会被踢，但实体是僵的）。
  解法是 public API：`getConnections()` 返回的是活列表本身
  （字节码 `getfield connections; areturn`），placeNewPlayer 后
  `server.getConnection().getConnections().add(conn)`，stop 时
  `remove(conn)`。增删都在主线程、tick 迭代也在主线程（且 tick 内
  `synchronized(connections)`），无并发问题。登记后假人被完全当真人
  tick，§4 防踢随之成为必须项。`tickChildren` 本身只对玩家做
  suspendFlushing / chunkSender.sendNextChunks / resumeFlushing，
  不驱动 listener tick，别指望它。

## 4. 防踢三件事

1. **KeepAlive（30 秒必踢）**：`ServerCommonPacketListenerImpl.keepConnectionAlive()`
   每 tick 查：距 `keepAliveTime` ≥15000ms 且 `keepAlivePending` → 
   `disconnect(TIMEOUT)`；未 pending 则置 pending、challenge=now、发
   `ClientboundKeepAlivePacket(challenge)`。假人不回，约 30 秒被踢并走
   `onDisconnect → removePlayerFromWorld`（发 left 消息 + remove）。
   解法（A 吞包子类里顺手做）：
   ```java
   if (packet instanceof ClientboundKeepAlivePacket ka
           && getPacketListener() instanceof ServerCommonPacketListenerImpl l) {
       l.handleKeepAlive(new ServerboundKeepAlivePacket(ka.getId()));
       return; // 不转发
   }
   ```
   `handleKeepAlive` 是 public，id 对上即清 pending、更新 latency。
   反射备选（exvipX2 打法）：每秒反射把父类私有
   `keepAlivePending=false; keepAliveTime=Util.getMillis(); closed=false`。
2. **Idle timeout**：`ServerGamePacketListenerImpl.tick()` 里
   `playerIdleTimeout()>0` 且 `now-lastActionTime` 超时 → 踢
   `multiplayer.disconnect.idling`。默认 `player-idle-timeout=0` 不踢；
   保险起见守护任务每 10 秒 `player.resetLastActionTime()`（public）。
3. **Floating/移动校验**：`tickPlayer()` 的 floating 踢只在收到移动包后
   `clientIsFloating=true` 才计数，假人不发移动包，天然免疫。
   `waitingForRespawn/clientLoaded`：构造后 `hasClientLoaded()=false`
   直到收到 `ServerboundPlayerLoadedPacket` 或超时计时走完；不影响
   进列表/人数/区块跟踪（区块由 ChunkMap 按位置跟踪，不等 clientLoaded）。
   想立刻置 loaded 可反射调 private `markClientLoaded()`，非必须。
   另外假人站出生点会受重力落到地面、可能摔伤/被怪打：给
   `player.getAbilities().invulnerable = true`；不要用 SPECTATOR——
   `ChunkMap.skipPlayer` 对旁观者（且 `spectators_generate_chunks=false`）
   跳过区块加载，保活目的落空。SURVIVAL + invulnerable 是正解，
   Tab 里也像真人。

移除二选一：
- 静默：`server.getPlayerList().remove(player); channel.close();`
- 像真人下线（发 left 消息）：`player.connection.disconnect(Component.literal("..."))`
  → `Connection.disconnect` 关 channel → 下一 tick
  `handleDisconnection → listener.onDisconnect → removePlayerFromWorld`
  （left 广播 + `player.disconnect()` + `PlayerList.remove`）。
  假连接已登记进 connections 列表（§3），这条断线路径能正常触发；
  但它异步（下一 tick 才 remove），开关状态管理不如静默版干脆，
  骨架用静默版，要 left 消息就自己广播后走静默版。

## 5. 出生点与 spawnChunkRadius（26.4.1 已删除）

- `GameRules` 全表（javap 实测）无 `SPAWN_CHUNK_RADIUS`；字符串
  `spawnChunkRadius` 只出现在 `GameRuleRegistryFix`（旧存档迁移映射，
  无新规则承接）。`DedicatedServerProperties` 也无此键（只有
  `spawn-protection/view-distance/simulation-distance/max-players/
  sync-chunk-writes/hide-online-players` 等）。
  即 26.x 出生点区块不再常加载，README 里"spawn chunk radius gamerule
  set to 0"这条在 26.4.1 无对象可设，可删。`respawn_radius`
  （`GameRules.RESPAWN_RADIUS`）是重生散布半径，与区块无关，别混。
- 出生点取法（public）：`server.overworld().getRespawnData()`
  → `LevelData.RespawnData{globalPos(), yaw(), pitch()}`，
  `globalPos().pos()` 是 BlockPos；或
  `server.getWorldData().overworldData().getRespawnData()`。
  假人 `snapTo(pos.getX()+0.5, pos.getY(), pos.getZ()+0.5, yaw, pitch)`。
- 假人区块成本：`ClientInformation.viewDistance=2`（createDefault）与
  服务端 `view-distance=2` 取小，跟踪约 5×5=25 区块 + simulation-distance
  内实体 tick。这正是保活代价；viewDistance 给 2 已是默认下限附近，
  别给大。`PlayerChunkSender` 发的区块包被吞包子类丢弃，不占带宽，
  但区块本身在内存里 tick，1G 机器注意。

## 6. Ping 人数结构与 patch 点

数据流：握手 `ServerHandshakePacketListenerImpl.handleIntention`
（STATUS 分支）→ `server.getStatus()` 取缓存的 `ServerStatus` →
`new ServerStatusPacketListenerImpl(status, connection)` →
`handleStatusRequest` 直接 `connection.send(new ClientboundStatusResponsePacket(status))`，
**listener 里没有任何人数计算**，改它只能做事后变换。
缓存由 `MinecraftServer.tickServer` 每 `STATUS_EXPIRE_TIME_NANOS=5s`
重建：`status = buildServerStatus()`；`invalidateStatus()` 把
`lastServerStatus` 清零强制下一 tick 重建（placeNewPlayer/remove 路径
已调）。所以 p1 开关切换后最多等 1 tick（调 invalidateStatus）+ 客户端
刷新，人数即变。

```java
// net.minecraft.network.protocol.status.ServerStatus（record）
ServerStatus(Component description, Optional<Players> players,
             Optional<Version> version, Optional<Favicon> favicon,
             boolean enforcesSecureChat, Optional<String> contact)
// ServerStatus.Players（record）
Players(int max, int online, List<NameAndId> sample)  // max(); online(); sample();
// net.minecraft.server.players.NameAndId（record）
NameAndId(UUID id, String name);  static NameAndId createOffline(String name);
```

`buildPlayerStatus()` 原逻辑：`players = playerList.getPlayers()`；
`max = getMaxPlayers()`；`hidesOnlinePlayers()` 时
`Players(max, players.size(), List.of())`；否则 sample = 随机窗口取
最多 12 人（`MAX_STATUS_PLAYER_SAMPLE`，字节码 `min(size,12)`），
`allowsListing` 的人放 `player.nameAndId()`，否则放
`ANONYMOUS_PLAYER_PROFILE = NameAndId(NIL_UUID, "Anonymous Player")`，
shuffle 后 `Players(max, players.size(), sample)`。

patch 方案（任选一，都是 1 个方法）：
- **P-A 改 `MinecraftServer.buildPlayerStatus()` 返回值**：方法尾注入
  `return PingHook.adjustPlayers(原返回值);`。`adjustPlayers` 在 p1 开时
  返回 `new Players(max, online+1, sample+假NameAndId)`（sample 已满 12
  就替换最后一个或不加，只 +1 人数也行；exvip 旧版是真实+1 且 sample
  追加随机名，照此）。优点：legacy ping 不受影响（见下）、status 缓存
  里就是假的，`sendServerStatus` 发给进服玩家的也是同一份，一致。
- P-B 改 `ServerStatusPacketListenerImpl.handleStatusRequest()`：
  发送前 `status = PingHook.adjustStatus(status)`。优点：不碰
  MinecraftServer 大类；缺点：每个 ping 请求现算（便宜）、与缓存不一致
  无所谓。legacy 查询仍不覆盖。
- 纯反射做不到：status 是 private 字段、5 秒被原版重建覆盖，
  反射改字段最多活 5 秒且要轮询抢写，不推荐；反射只适合读
  `getStatus()` 做展示。
- Legacy ping（1.6 以前协议）：`LegacyQueryHandler.createVersion0/1Response(ServerInfo)`
  走 `ServerInfo.getPlayerCount()/getMaxPlayers()`，不走 ServerStatus。
  现代客户端/列表站都走 status 协议，legacy 可不管；要覆盖就再 patch
  `MinecraftServer.getPlayerCount()`——但它被空服暂停逻辑
  （`pauseWhenEmptySeconds`）等内部逻辑共用，改它副作用大，不推荐。
- 与假人叠加：假人本身已让 online 真实 +1；p1 是在此之外的再 +1
  （主人定版：p1 = 显示真实+1）。两者独立开关，sample 假名与假人
  随机名建议共用同一个名字生成器，避免列表里两个假名对不上。

## 7. 实例捕获与命令拦截（patch 点）

- 无静态单例：`MinecraftServer.spin(Function<Thread,S>)` 创建实例后
  只存 Main 局部变量并起 "Server thread"；`ServerConnectionListener.getServer()`
  是实例方法，鸡生蛋。Bootstrap 在 Main 之外拿不到。
- 推荐 patch：`DedicatedServer.handleConsoleInputs()` 入口注入
  `if (VanillaHooks.onConsoleInput(this, 待处理行)) 跳过原命令;`
  ——原方法从 `consoleInput` 队列 poll 一行、查 `isReady` 后
  `getCommands().performPrefixedCommand(createCommandSourceStack(), line)`。
  在 poll 后、perform 前拦截 `op jiaren/guanjiaren/p1/p2`（及斜杠版），
  其余放行；同时 `VanillaHooks.server = this` 完成实例捕获。
  注意 handleConsoleInputs 在 tickConnection 里、即服务器主线程执行，
  假人增删天然在主线程，不用再 `server.execute(...)` 排队——这是选
  这个 patch 点的最大好处。若命令来自 RCON/游戏内聊天，则不在此路径，
  需另 patch；主人定版是控制台命令，够用。
- 若 Bootstrap 已接管 stdin（自己读行再转发），则命令拦截在 Bootstrap
  做，但假人操作必须切回主线程：`server.execute(() -> ...)`（
  `BlockableEventLoop.execute`，public），实例捕获改 patch
  `DedicatedServer` 构造尾一行 `VanillaHooks.onServer(this)`。
- 线程纪律：`placeNewPlayer/remove/getPlayers` 都只在主线程碰；
  守护任务（resetLastActionTime/drain）用 `server.execute` 排队，
  不要在外部线程直接调。

## 8. 可编译骨架（直连 API，JDK 25 + 内层 jar + authlib + netty 编译）

放 `src/main/java/vanilla/`，与现有 `FakePlayerHook/PingHook` 桩对接：
把桩的 `start/stop/setEnabled` 改为调下面实现即可。名字生成按主人
定版：随机英文音节拼 5–12 字符、不叫 jiaren、不与在线重名。

```java
package vanilla;

import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.status.ServerStatus;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.ChatVisiblity;
import net.minecraft.server.level.ParticleStatus;
import net.minecraft.world.level.storage.LevelData;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class FakePlayer {
    private FakePlayer() {}

    /** patch 点 1 注入：DedicatedServer.handleConsoleInputs 入口 / 构造尾。 */
    public static final AtomicReference<MinecraftServer> SERVER = new AtomicReference<>();

    private static final AtomicBoolean PING_PLUS_ONE = new AtomicBoolean(false);
    private static volatile ServerPlayer fake;
    private static volatile EmbeddedChannel channel;
    private static volatile Connection connection;
    private static volatile NameAndId pingSample;   // p1 的 sample 假名

    // ---------- op jiaren ----------
    public static boolean start() {           // 必须在服务器主线程调用
        MinecraftServer server = SERVER.get();
        if (server == null || fake != null) return false;
        if (!server.isSameThread()) { server.execute(FakePlayer::start); return true; }

        String name = randomName(server);
        UUID uuid = NameAndId.createOffline(name).id();  // 离线 UUID，复用同名不攒存档
        GameProfile profile = new GameProfile(uuid, name);
        // allowsListing=true 才能在 ping sample / Tab 显示真名；viewDistance=2 省内存
        ClientInformation info = new ClientInformation("en_us", 2, ChatVisiblity.FULL,
                true, 0, HumanoidArm.RIGHT, false, true, ParticleStatus.MINIMAL);
        ServerLevel level = server.overworld();
        ServerPlayer player = new ServerPlayer(server, level, profile, info);
        player.getAbilities().invulnerable = true;

        LevelData.RespawnData spawn = level.getRespawnData();
        BlockPos pos = spawn.globalPos().pos();
        player.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
                spawn.yaw(), spawn.pitch());

        Connection conn = new FakeConnection();
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("packet_handler", conn);
        ch.pipeline().fireChannelActive();    // 赋值 conn.channel/address，否则 placeNewPlayer NPE

        CommonListenerCookie cookie =
                new CommonListenerCookie(profile, 0, info, false,
                        new net.minecraft.server.network.ClientDebugInfo());
        server.getPlayerList().placeNewPlayer(conn, player, cookie);
        // 登记进连接列表，listener 才会被 tick（doTick/keepalive/区块跟踪）
        server.getConnection().getConnections().add(conn);
        fake = player; channel = ch; connection = conn;
        server.invalidateStatus();
        return true;
    }

    // ---------- op guanjiaren ----------
    public static boolean stop() {            // 主线程
        MinecraftServer server = SERVER.get();
        ServerPlayer player = fake;
        if (server == null || player == null) return false;
        if (!server.isSameThread()) { server.execute(FakePlayer::stop); return true; }
        fake = null;
        Connection conn = connection; connection = null;
        if (conn != null) server.getConnection().getConnections().remove(conn);
        server.getPlayerList().remove(player);        // 静默移除，不发 left 消息
        EmbeddedChannel ch = channel; channel = null;
        if (ch != null) ch.close();
        server.invalidateStatus();
        return true;
    }

    public static boolean isRunning() { return fake != null; }

    /** 守护：外部线程每 10 秒调一次即可，内部切主线程。 */
    public static void heartbeat() {
        MinecraftServer server = SERVER.get();
        ServerPlayer player = fake;
        if (server == null || player == null) return;
        server.execute(() -> {
            if (fake == player) player.resetLastActionTime();  // 防 idle 踢
            EmbeddedChannel ch = channel;
            if (ch != null) { ch.runPendingTasks(); ch.outboundMessages().clear(); }
        });
    }

    // ---------- op p1 / p2 ----------
    public static boolean setPingPlusOne(boolean on) {
        PING_PLUS_ONE.set(on);
        if (on && pingSample == null) {
            String name = randomName(SERVER.get());
            pingSample = NameAndId.createOffline(name);
        }
        MinecraftServer server = SERVER.get();
        if (server != null) server.invalidateStatus();  // 下一 tick 重建 status
        return true;
    }
    public static boolean isPingPlusOne() { return PING_PLUS_ONE.get(); }

    /** patch 点 2 注入：MinecraftServer.buildPlayerStatus() 返回值过一遍这里。 */
    public static ServerStatus.Players adjustPlayers(ServerStatus.Players in) {
        if (!PING_PLUS_ONE.get() || in == null) return in;
        List<NameAndId> sample = new ArrayList<>(in.sample());
        NameAndId extra = pingSample;
        if (extra != null && sample.stream().noneMatch(n -> n.id().equals(extra.id()))) {
            if (sample.size() >= 12) sample.remove(sample.size() - 1);
            sample.add(extra);
        }
        return new ServerStatus.Players(in.max(), in.online() + 1, List.copyOf(sample));
    }

    // ---------- 假连接：吞包 + keepalive 自动回 ----------
    static final class FakeConnection extends Connection {
        FakeConnection() { super(PacketFlow.SERVERBOUND); }
        @Override
        public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
            if (packet instanceof ClientboundKeepAlivePacket ka
                    && getPacketListener() instanceof ServerCommonPacketListenerImpl l) {
                l.handleKeepAlive(new ServerboundKeepAlivePacket(ka.getId()));
            }
            // 其余全部吞掉：不进 EmbeddedChannel 队列，区块包不占内存
        }
    }

    private static String randomName(MinecraftServer server) {
        String[] onset = {"ba","cor","da","el","fa","gor","ha","ka","lo","mi",
                          "na","or","ra","sa","ta","va","wil","ya","ze","bri"};
        String[] coda  = {"den","ford","gard","helm","is","kin","land","more",
                          "ner","ric","son","ton","vik","win","ya","z"};
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < 64; i++) {
            String n = onset[r.nextInt(onset.length)] + coda[r.nextInt(coda.length)];
            if (r.nextBoolean()) n += r.nextInt(10, 100);
            if (n.length() < 5 || n.length() > 12) continue;
            String name = Character.toUpperCase(n.charAt(0)) + n.substring(1);
            boolean taken = server != null && server.getPlayerList().getPlayers()
                    .stream().anyMatch(p -> p.getPlainTextName().equalsIgnoreCase(name));
            if (!taken) return name;
        }
        return "Resident" + r.nextInt(1000, 10000);
    }
}
```

反射版差异（JDK 21 可编译时）：上面每个直连调用换
`Class.forName("net.minecraft...")` + `getMethod/getConstructor`，
类名/方法名与上表完全一致（未混淆，无映射表问题）；`FakeConnection`
子类化在反射版做不到（编译期父类不存在），改走 B 方案：普通
`Connection` + 每秒 drain + 反射改 `keepAlivePending/keepAliveTime`
（父类 `ServerCommonPacketListenerImpl` 私有字段，`getDeclaredField`
+ `setAccessible`，同 classloader/unnamed module 下可达，已在
exvipX2 Paper 版实证）。`adjustPlayers` 反射版同样需要 patch 入口，
只是方法体里用反射构造 `Players` record。

## 9. 风险与未实测项

- 本调研只读字节码，未真机起服验证：`placeNewPlayer` 在
  EmbeddedChannel + 吞包子类下是否还有隐藏 deref（如
  `sendServerStatus`、`teleport` 的 awaitingPosition、记分板包），
  需 CI 出包后真机冒烟：开假人 → Tab/列表人数 → 等 60 秒不被踢 →
  关假人 → p1 后刷新服务器列表看 +1 与 sample。
- `handleConsoleInputs` 注入点若用 ASM/字节码改写，注意它每 tick
  都跑、队列为空时直接返回，注入代码要先判空再比对命令，别拖 tick。
- 假人存档：remove 时写 playerdata/stats/advancements +
  usercache.json 加名。随机名每次不同 = 每次多一份存档；骨架用离线
  UUID 但名字仍随机，长期攒文件。介意就固定名字池轮换复用。
- 假人占 max-players 名额（getPlayerCount 含假人，canPlayerLogin
  满员判断会算它）；max-players=20 时无碍，设 1 时真人进不来。
- 空服暂停（pause-when-empty-seconds）：假人在列表里，服务器永不
  判定为空、不会暂停 tick——这是保活想要的效果，但也意味着 CPU
  一直跑，1G 小服注意。
- online-mode=true 时假人照样能进（不走登录验证，直接 placeNewPlayer），
  UUID 是离线 UUID，皮肤为默认；真人客户端看到的是默认皮肤假人。
