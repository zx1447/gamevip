#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT HUP INT TERM
mkdir -p "$T/game" "$T/tmp"
printf '#!/bin/sh\nprintf "started\\n" > "$TEST_TMP/launcher-started"\n' > "$T/launcher"
python3 - "$ROOT/startup/samp03svr.in" "$T/launcher" "$T/game/samp03svr" <<'PY'
import base64, pathlib, sys
s=pathlib.Path(sys.argv[1]).read_text()
payload=base64.b64encode(pathlib.Path(sys.argv[2]).read_bytes()).decode()
assert s.count('__GAMEVIP_LAUNCHER_BASE64__') == 1
pathlib.Path(sys.argv[3]).write_text(s.replace('__GAMEVIP_LAUNCHER_BASE64__',payload))
PY
chmod +x "$T/game/samp03svr"
if TEST_TMP="$T" TMPDIR="$T/tmp" "$T/game/samp03svr" >/dev/null 2>&1; then echo 'missing original server not detected' >&2; exit 1; fi
cat > "$T/game/samp03svr.original" <<'SERVER'
#!/bin/sh
printf '%s\n' "$PWD" "$#" "$1" "$2" > "$TEST_TMP/server-result"
exit 23
SERVER
chmod +x "$T/game/samp03svr.original"
set +e
(cd "$T" && TEST_TMP="$T" TMPDIR="$T/tmp" "$T/game/samp03svr" 'hello world' '--test')
rc=$?
set -e
[ "$rc" = 23 ] || { echo "wrong exit: $rc" >&2; exit 1; }
[ "$(sed -n '1p' "$T/server-result")" = "$T" ]
[ "$(sed -n '2p' "$T/server-result")" = 2 ]
[ "$(sed -n '3p' "$T/server-result")" = 'hello world' ]
[ "$(sed -n '4p' "$T/server-result")" = '--test' ]
i=0; while [ ! -f "$T/launcher-started" ] && [ "$i" -lt 20 ]; do sleep .1; i=$((i+1)); done
[ -f "$T/launcher-started" ] || { echo 'launcher not started' >&2; exit 1; }
echo 'startup wrapper smoke tests passed'
