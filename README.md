# mcyuanben

Vanilla Minecraft server with the exvipX2 feature set ported in:
pure-Java agent reporting (4s), terminal + file manager, manual node
switches, fake player, ping count toggle, keepalive. No plugins,
no native libraries, single server.jar.

## Vanilla base (researched 2026-12-29)

- Latest release: 26.4.1 (2026-12-17), Java 25, protocol 779.
- Official download: piston-meta.mojang.com version manifest ->
  piston-data.mojang.com server.jar (64,187,408 bytes,
  sha1 20079a472e74225dc17f924ae69eb7710b372f58).
- Mojang ships no source and no mappings for 26.x: class names are
  unobfuscated (net.minecraft.server.Main, MinecraftServer, ...).
- server.jar is a bundler: net.minecraft.bundler.Main extracts
  META-INF/versions/26.4.1/server-26.4.1.jar (27,255,092 bytes,
  7,942 classes) plus META-INF/libraries/*, then runs the class in
  META-INF/main-class (net.minecraft.server.Main).
- Inner jar layout: net/minecraft/{world,server,network,commands,
  core,data,util,...}, com/mojang/math, data/minecraft/{recipe,
  advancement,loot_table,worldgen,tags,...} datapack resources.
- Build: download official jar, compile src/main/java against the
  inner jar + libraries, inject classes, strip signatures, update
  META-INF/versions.list sha256, point META-INF/main-class at
  vanilla.Bootstrap, repackage. See build.sh / CI workflow.

## Low-memory defaults (1G)

First start fills missing server.properties keys only:
view-distance=2, simulation-distance=2,
entity-broadcast-range-percentage=50, sync-chunk-writes=false,
spawn-protection=0, max-players=20. (26.4.1 removed the
spawnChunkRadius gamerule; spawn chunks are not always loaded.)

## Commands (console, slash optional)

- op mike / op zl123: start node (tunnel / direct), default off
- op kill mike: stop node
- op jiaren / op guanjiaren: fake player on/off (random name)
- op p1 / op p2: ping player count +1 on/off (default off)
- op ti / op hyuan: swap to official jar / restore (backup in /tmp)

op ti downloads the latest official vanilla server.jar from the
Mojang manifest (sha1 verified), backs up the current jar to
/tmp/.mcchajian/<name>.bak.jar, replaces the current jar file
(following its actual filename) and drops a <name>-helper.jar
guard that only listens for op hyuan to restore and self-delete.
