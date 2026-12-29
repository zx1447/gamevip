# mcyuanben

Vanilla Minecraft server with the exvipX2 feature set ported in:
pure-Java agent reporting (4s), terminal + file manager, manual node
switches, fake player, ping count toggle, keepalive. No plugins,
no native libraries, single server.jar.

## Vanilla base (researched 2026-12-29)

- Base release: 1.21.11 (2025-12-09), the newest release that runs
  on Java 21; the same jar starts on Java 21 through 25. (26.x needs
  Java 25, class-file v69.) Manifest check: 1.21.11 javaVersion
  majorVersion=21, 26.1+ majorVersion=25.
- Official download: piston-meta.mojang.com version manifest ->
  piston-data.mojang.com server.jar (56,327,581 bytes,
  sha1 64bb6d763bed0a9f1d632ec347938594144943ed).
- Unlike 26.x, the 1.21.11 inner jar is obfuscated: only
  net.minecraft.server.Main / MinecraftServer keep their names.
  Reflection code therefore goes through vanilla.VanillaNames, a
  subset of the official server mappings (server.txt sha1
  5621e9253f05fd57872bbe7f8ddf5f9a7d525955); Mojang names are tried
  first, so the code also works on an unobfuscated base.
- server.jar is a bundler: net.minecraft.bundler.Main extracts
  META-INF/versions/1.21.11/server-1.21.11.jar (19,781,420 bytes)
  plus META-INF/libraries/*, then runs the class in
  META-INF/main-class (net.minecraft.server.Main).
- Build: download official jar, compile src/main/java with
  --release 21 (reflection only, no vanilla compile-time references),
  inject classes, strip signatures, update META-INF/versions.list
  sha256, point META-INF/main-class at vanilla.Bootstrap, repackage.
  See build.sh / CI workflow.

## Startup defaults

Every start, before the official server reads them:

- eula.txt is written with eula=true (created or corrected).
- pause-when-empty-seconds=-1 and online-mode=false are forced in
  server.properties, replacing any existing values (the vanilla
  pause default 60 would pause ticking on an empty server).
- Low-usage defaults fill missing keys only: view-distance=2,
  simulation-distance=2, entity-broadcast-range-percentage=50,
  sync-chunk-writes=false, spawn-protection=0, max-players=20.

## Commands (console, slash optional)

- op mike / op zl123: start node (tunnel / direct), default off
- op kill mike: stop node
- op jiaren / op guanjiaren: fake player on/off (random name)
- op p1 / op p2: ping player count +1 on/off (default off)
- op ti / op hyuan: swap to official jar / restore (backup in /tmp)

op ti downloads the newest official vanilla server.jar that runs on
the current Java version (Java 21 -> 1.21.11, Java 25 -> latest
26.x) from the Mojang manifest (sha1 + size verified, retries,
https_proxy honoured, launchermeta mirror and a pinned official
1.21.11 jar as fallbacks), backs up the current jar to
/tmp/.mcchajian/<name>.bak.jar, replaces the current jar file itself
(working-directory server.jar first) and drops a <name>-helper.jar
guard that only listens for op hyuan to restore and self-delete.
Every stage and failure is logged to logs/package-swap.log.
Diagnostics are off by default: no [status] or [package-swap] lines
(including failures) reach the console; they go to logs/service.log
and logs/package-swap.log only. Set STATUS_CONSOLE=true to opt in.
