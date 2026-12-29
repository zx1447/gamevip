#!/usr/bin/env bash
# Build dist/server.jar: official vanilla 1.21.11 bundler jar with
# src/main/java compiled and injected into the inner server jar.
#
# Flow: download (or reuse) official server.jar -> verify size+sha1 ->
# extract inner META-INF/versions/1.21.11/server-1.21.11.jar and
# META-INF/libraries -> javac src/main/java against inner jar + libraries
# -> inject classes into inner jar, strip signature files, rewrite
# MANIFEST.MF -> update inner jar sha256 in META-INF/versions.list ->
# point META-INF/main-class at vanilla.Bootstrap -> repackage bundler
# jar to dist/server.jar -> smoke test (Java >= 21).
#
# 1.21.11 is the newest release that runs on Java 21 (26.x needs
# Java 25); the same jar starts on Java 21 through 25. Its inner jar
# is obfuscated, so src/main/java goes through vanilla.VanillaNames.
#
# Env overrides:
#   VANILLA_JAR=/tmp/server.jar   use a local official jar instead of downloading
#   VANILLA_URL=...               download URL
#   MC_VERSION=1.21.11            vanilla version (inner jar path)
#   MAIN_CLASS=vanilla.Bootstrap  class the bundler should launch
#   RELEASE=21                    javac --release (default: 21)
#   JAVAC=... JAVA=... JAVA_HOME=...  toolchain (default: auto-detect)
#   STRICT=1                      fail if src/main/java has no sources
#   SMOKE=auto|1|0                smoke test (default auto: on when java >= 21)
#   SMOKE_TIMEOUT=60              seconds to wait for "Done" in smoke test
#   OUT=dist/server.jar           output path
set -euo pipefail
cd "$(dirname "$0")"

MC_VERSION="${MC_VERSION:-1.21.11}"
MAIN_CLASS="${MAIN_CLASS:-vanilla.Bootstrap}"
VANILLA_URL="${VANILLA_URL:-https://piston-data.mojang.com/v1/objects/64bb6d763bed0a9f1d632ec347938594144943ed/server.jar}"
EXPECTED_SHA1="${EXPECTED_SHA1:-64bb6d763bed0a9f1d632ec347938594144943ed}"
EXPECTED_SIZE="${EXPECTED_SIZE:-56327581}"
OUT="${OUT:-dist/server.jar}"
SMOKE="${SMOKE:-auto}"
SMOKE_TIMEOUT="${SMOKE_TIMEOUT:-60}"
BUILD_DIR="build"
WORK_DIR="$BUILD_DIR/work"
CACHE_JAR="$BUILD_DIR/cache/vanilla-$MC_VERSION.jar"
INNER_ENTRY="META-INF/versions/$MC_VERSION/server-$MC_VERSION.jar"

log() { echo "[build] $*"; }
die() { echo "[build] ERROR: $*" >&2; exit 1; }

command -v python3 >/dev/null 2>&1 || die "python3 not found (needed for jar surgery)"

# ---------------------------------------------------------------- toolchain
# Auto-select javac/java: explicit env > JAVA_HOME > PATH > local JDKs
# (~/workspace/tools/jdk-*, /usr/lib/jvm/*), newest first.
find_tool() {
  local name="$1" var="$2" cand
  if [ -n "${!var:-}" ] && [ -x "${!var}" ]; then echo "${!var}"; return; fi
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/$name" ]; then echo "$JAVA_HOME/bin/$name"; return; fi
  if command -v "$name" >/dev/null 2>&1; then command -v "$name"; return; fi
  for cand in $(ls -d "$HOME"/workspace/tools/jdk-*/bin/"$name" /usr/lib/jvm/*/bin/"$name" 2>/dev/null | sort -rV); do
    [ -x "$cand" ] && { echo "$cand"; return; }
  done
  return 1
}
JAVAC="$(find_tool javac JAVAC)" || die "javac not found (set JAVAC or JAVA_HOME)"
JAVA="$(find_tool java JAVA)" || die "java not found (set JAVA or JAVA_HOME)"
# Prefer the java sitting next to the chosen javac so versions match.
if [ -x "$(dirname "$JAVAC")/java" ]; then JAVA="$(dirname "$JAVAC")/java"; fi

tool_major() { # javac 21.0.13.1 / openjdk version "25.0.1" 2026-.. -> 21 / 25
  "$1" -version 2>&1 | head -n1 | grep -oE '[0-9]+(\.[0-9]+)*' | head -n1 | cut -d. -f1
}
JAVAC_MAJOR="$(tool_major "$JAVAC")"
JAVA_MAJOR="$(tool_major "$JAVA")"
[ -n "$JAVAC_MAJOR" ] || die "cannot parse javac version"
# Always compile to Java 21 bytecode so the jar starts on 21-25,
# whatever JDK runs the build.
RELEASE="${RELEASE:-21}"
log "javac: $JAVAC (major $JAVAC_MAJOR, --release $RELEASE)"
log "java:  $JAVA (major $JAVA_MAJOR)"

# ------------------------------------------------------------- vanilla jar
verify_vanilla() { # $1 = path; checks size + sha1 against the official values
  python3 - "$1" "$EXPECTED_SIZE" "$EXPECTED_SHA1" <<'PY'
import hashlib, os, sys
path, size, sha1 = sys.argv[1], int(sys.argv[2]), sys.argv[3]
actual = os.path.getsize(path)
if actual != size:
    sys.exit(f"size mismatch: {path} is {actual} bytes, expected {size}")
h = hashlib.sha1()
with open(path, "rb") as f:
    for chunk in iter(lambda: f.read(1 << 20), b""):
        h.update(chunk)
if h.hexdigest() != sha1:
    sys.exit(f"sha1 mismatch: {path} is {h.hexdigest()}, expected {sha1}")
print(f"[build] verified {path}: {actual} bytes, sha1 {sha1}")
PY
}

mkdir -p "$BUILD_DIR/cache" "$(dirname "$OUT")"
if [ -n "${VANILLA_JAR:-}" ]; then
  [ -f "$VANILLA_JAR" ] || die "VANILLA_JAR=$VANILLA_JAR not found"
  log "using local vanilla jar: $VANILLA_JAR"
  verify_vanilla "$VANILLA_JAR"
  SRC_JAR="$VANILLA_JAR"
elif [ -f "$CACHE_JAR" ] && verify_vanilla "$CACHE_JAR" >/dev/null 2>&1; then
  log "using cached vanilla jar: $CACHE_JAR"
  verify_vanilla "$CACHE_JAR"
  SRC_JAR="$CACHE_JAR"
else
  log "downloading official $MC_VERSION server.jar"
  log "  $VANILLA_URL"
  tmp="$CACHE_JAR.tmp"
  rm -f "$tmp"
  if command -v curl >/dev/null 2>&1; then
    curl -fL --retry 3 --retry-delay 2 -o "$tmp" "$VANILLA_URL"
  elif command -v wget >/dev/null 2>&1; then
    wget -O "$tmp" "$VANILLA_URL"
  else
    die "neither curl nor wget found"
  fi
  verify_vanilla "$tmp"
  mv "$tmp" "$CACHE_JAR"
  SRC_JAR="$CACHE_JAR"
fi

# ------------------------------------------------- extract inner + libraries
rm -rf "$WORK_DIR"
mkdir -p "$WORK_DIR/classes"
log "extracting inner jar + libraries"
python3 - "$SRC_JAR" "$WORK_DIR" "$INNER_ENTRY" <<'PY'
import os, sys, zipfile
src, work, inner_entry = sys.argv[1], sys.argv[2], sys.argv[3]
z = zipfile.ZipFile(src)
names = z.namelist()
if inner_entry not in names:
    sys.exit(f"inner jar {inner_entry} not in {src}")
with open(os.path.join(work, "inner.jar"), "wb") as f:
    f.write(z.read(inner_entry))
libs = 0
for n in names:
    if n.startswith("META-INF/libraries/") and n.endswith(".jar"):
        dest = os.path.join(work, "libraries", n[len("META-INF/libraries/"):])
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        with open(dest, "wb") as f:
            f.write(z.read(n))
        libs += 1
print(f"[build] inner jar {os.path.getsize(os.path.join(work,'inner.jar'))} bytes, {libs} libraries")
PY

# ------------------------------------------------------------------- compile
mapfile -t SOURCES < <(find src/main/java -name '*.java' 2>/dev/null | sort)
if [ "${#SOURCES[@]}" -eq 0 ]; then
  if [ "${STRICT:-0}" = "1" ]; then
    die "no .java sources under src/main/java (STRICT=1)"
  fi
  log "WARNING: no .java sources under src/main/java; packaging without injection (dry run)"
else
  CP="$WORK_DIR/inner.jar"
  while IFS= read -r lib; do CP="$CP:$lib"; done \
    < <(find "$WORK_DIR/libraries" -name '*.jar' 2>/dev/null | sort)
  printf '%s\n' "${SOURCES[@]}" > "$WORK_DIR/sources.txt"
  log "compiling ${#SOURCES[@]} source file(s) with --release $RELEASE"
  # Note: sources reference no vanilla class at compile time
  # (reflection only, names translated by vanilla.VanillaNames), so a
  # JDK 21 javac builds the whole jar.
  "$JAVAC" --release "$RELEASE" -encoding UTF-8 -proc:none \
    -cp "$CP" -d "$WORK_DIR/classes" @"$WORK_DIR/sources.txt"
  log "compiled $(find "$WORK_DIR/classes" -name '*.class' | wc -l) class file(s)"
fi
# Optional resources ride along into the inner jar.
if [ -d src/main/resources ]; then
  cp -a src/main/resources/. "$WORK_DIR/classes/" 2>/dev/null || true
fi

# ------------------------------------------- inject, strip, repackage bundler
log "injecting classes, stripping signatures, repackaging -> $OUT"
python3 - "$SRC_JAR" "$WORK_DIR" "$INNER_ENTRY" "$MAIN_CLASS" "$OUT" "$MC_VERSION" <<'PY'
import hashlib, io, os, re, sys, zipfile

src, work, inner_entry, main_class, out, version = sys.argv[1:7]
classes_dir = os.path.join(work, "classes")

# --- collect injected files (compiled classes + resources) ---
injected = {}
for root, _dirs, files in os.walk(classes_dir):
    for fn in files:
        full = os.path.join(root, fn)
        arc = os.path.relpath(full, classes_dir).replace(os.sep, "/")
        with open(full, "rb") as f:
            injected[arc] = f.read()

# --- rebuild inner jar: drop signatures, rewrite manifest, inject ---
SIG_RE = re.compile(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC)$", re.IGNORECASE)
inner_src = zipfile.ZipFile(os.path.join(work, "inner.jar"))
manifest = (
    "Manifest-Version: 1.0\r\n"
    f"Main-Class: {main_class}\r\n"
    "\r\n"
).encode()
buf = io.BytesIO()
kept = dropped = replaced = 0
with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as inner:
    written = set()
    for info in inner_src.infolist():
        name = info.filename
        if SIG_RE.match(name):
            dropped += 1
            continue
        if name == "META-INF/MANIFEST.MF":
            data = manifest
        elif name in injected:
            data = injected.pop(name)
            replaced += 1
        else:
            data = inner_src.read(name)
        zi = zipfile.ZipInfo(name, date_time=info.date_time)
        zi.compress_type = zipfile.ZIP_DEFLATED if not name.endswith("/") else zipfile.ZIP_STORED
        zi.external_attr = info.external_attr
        inner.writestr(zi, data)
        written.add(name)
        kept += 1
    if "META-INF/MANIFEST.MF" not in written:
        inner.writestr("META-INF/MANIFEST.MF", manifest)
    for name, data in sorted(injected.items()):
        inner.writestr(name, data)
        kept += 1
inner_bytes = buf.getvalue()
inner_sha256 = hashlib.sha256(inner_bytes).hexdigest()
print(f"[build] inner jar rebuilt: {len(inner_bytes)} bytes, {kept} entries, "
      f"{dropped} signature file(s) dropped, {replaced} entr(ies) replaced, "
      f"sha256 {inner_sha256}")

# --- rebuild outer bundler jar, everything else byte-for-byte ---
versions_list = f"{inner_sha256}\t{version}\t{version}/server-{version}.jar".encode()
outer_src = zipfile.ZipFile(src)
os.makedirs(os.path.dirname(out) or ".", exist_ok=True)
tmp_out = out + ".tmp"
with zipfile.ZipFile(tmp_out, "w", zipfile.ZIP_DEFLATED) as outer:
    for info in outer_src.infolist():
        name = info.filename
        if name == inner_entry:
            data = inner_bytes
        elif name == "META-INF/versions.list":
            data = versions_list
        elif name == "META-INF/main-class":
            data = (main_class + "\n").encode()
        else:
            data = outer_src.read(name)
        zi = zipfile.ZipInfo(name, date_time=info.date_time)
        zi.compress_type = info.compress_type
        zi.external_attr = info.external_attr
        outer.writestr(zi, data)
os.replace(tmp_out, out)
print(f"[build] wrote {out}: {os.path.getsize(out)} bytes")
PY

# -------------------------------------------------------------------- verify
log "verifying packaged jar"
python3 - "$OUT" "$INNER_ENTRY" "$MAIN_CLASS" <<'PY'
import hashlib, io, re, sys, zipfile
out, inner_entry, main_class = sys.argv[1:4]
z = zipfile.ZipFile(out)
assert z.testzip() is None, "outer jar corrupt"
mc = z.read("META-INF/main-class").decode().strip()
assert mc == main_class, f"main-class is {mc!r}, expected {main_class!r}"
inner_bytes = z.read(inner_entry)
sha = hashlib.sha256(inner_bytes).hexdigest()
vl = z.read("META-INF/versions.list").decode().strip()
assert vl.split("\t")[0] == sha, f"versions.list sha256 {vl.split(chr(9))[0]} != inner {sha}"
inner = zipfile.ZipFile(io.BytesIO(inner_bytes))
assert inner.testzip() is None, "inner jar corrupt"
sigs = [n for n in inner.namelist()
        if re.match(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC)$", n, re.IGNORECASE)]
assert not sigs, f"signature files still present: {sigs}"
mf = inner.read("META-INF/MANIFEST.MF").decode()
assert "SHA-384-Digest" not in mf and "SHA-256-Digest" not in mf, "manifest still has digests"
boot = main_class.replace(".", "/") + ".class"
print(f"[build] verify ok: main-class={mc}, versions.list sha256 matches inner jar, "
      f"no signatures, {boot} {'present' if boot in inner.namelist() else 'ABSENT (no sources compiled)'}")
PY
( cd "$(dirname "$OUT")" && sha256sum "$(basename "$OUT")" > "$(basename "$OUT").sha256" ) 2>/dev/null || true
ls -lh "$OUT"

# --------------------------------------------------------------------- smoke
run_smoke=0
case "$SMOKE" in
  1) run_smoke=1 ;;
  0) log "smoke test disabled (SMOKE=0)" ;;
  auto)
    if [ "$JAVA_MAJOR" -ge 21 ]; then run_smoke=1
    else log "smoke test skipped: java $JAVA_MAJOR < 21 cannot run vanilla $MC_VERSION"; fi
    ;;
  *) die "SMOKE must be auto, 1 or 0" ;;
esac

if [ "$run_smoke" = "1" ]; then
  log "smoke test: nogui start in temp dir, wait up to ${SMOKE_TIMEOUT}s for Done"
  smoke_dir="$(mktemp -d)"
  trap 'rm -rf "$smoke_dir"' EXIT
  # No eula.txt on purpose (Bootstrap must write eula=true itself) and
  # hostile pre-existing values for the two forced properties.
  printf 'pause-when-empty-seconds=60\nonline-mode=true\n' \
    > "$smoke_dir/server.properties"
  cp "$OUT" "$smoke_dir/server.jar"
  mkfifo "$smoke_dir/stdin"
  ( cd "$smoke_dir" && exec "$JAVA" -Xmx1G -jar server.jar nogui \
      < stdin > smoke.log 2>&1 ) &
  smoke_pid=$!
  exec 3<>"$smoke_dir/stdin" # <> : never blocks if java exits early
  done_seen=0
  for _ in $(seq 1 "$SMOKE_TIMEOUT"); do
    if grep -q 'Done (' "$smoke_dir/smoke.log" 2>/dev/null; then done_seen=1; break; fi
    kill -0 "$smoke_pid" 2>/dev/null || break
    sleep 1
  done
  tail -n 30 "$smoke_dir/smoke.log" || true
  if [ "$done_seen" = "1" ]; then
    log "smoke: server reached Done, sending stop"
    echo "stop" >&3 || true
    for _ in $(seq 1 30); do kill -0 "$smoke_pid" 2>/dev/null || break; sleep 1; done
  fi
  exec 3>&-
  if kill -0 "$smoke_pid" 2>/dev/null; then kill "$smoke_pid" 2>/dev/null || true; fi
  wait "$smoke_pid" 2>/dev/null || true
  # Check the forced files before cleaning the smoke dir up.
  eula_ok=0; pause_ok=0; online_ok=0
  grep -qx 'eula=true' "$smoke_dir/eula.txt" 2>/dev/null && eula_ok=1
  grep -qx 'pause-when-empty-seconds=-1' "$smoke_dir/server.properties" 2>/dev/null && pause_ok=1
  grep -qx 'online-mode=false' "$smoke_dir/server.properties" 2>/dev/null && online_ok=1
  trap - EXIT
  rm -rf "$smoke_dir"
  [ "$done_seen" = "1" ] || die "smoke test failed: no 'Done (' within ${SMOKE_TIMEOUT}s (see log above)"
  [ "$eula_ok" = "1" ] || die "smoke test failed: eula.txt is not eula=true"
  [ "$pause_ok" = "1" ] || die "smoke test failed: pause-when-empty-seconds not forced to -1"
  [ "$online_ok" = "1" ] || die "smoke test failed: online-mode not forced to false"
  log "smoke test passed (eula=true, pause-when-empty-seconds=-1, online-mode=false)"
fi

log "done: $OUT"
