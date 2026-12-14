#!/system/bin/sh
# mtga-ru: автоподхват запуска MTG Arena.
#
# Никакого опроса: скрипт блокируется на потоке logcat и просыпается только когда
# система пишет событие am_proc_start. Пока игра не запускается — работы ноль,
# батарею не трогает.
#
# Файлы рядом: run.js (словарь+агент), frida-inject (бинарь), last_inject (состояние).

GAME=com.wizards.mtga
DIR=/data/adb/mtga-ru
JS=$DIR/run.js
INJ=$DIR/frida-inject
STATE=$DIR/last_inject
LOG=$DIR/watch.log

patched() {
  for t in /proc/$1/task/*/comm; do
    n=$(cat "$t" 2>/dev/null)
    case "$n" in gum-js-loop|pool-frida) return 0;; esac
  done
  return 1
}

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG"; }

# один экземпляр на устройство
if [ -f "$DIR/watch.pid" ]; then
  old=$(cat "$DIR/watch.pid" 2>/dev/null)
  if [ -n "$old" ] && kill -0 "$old" 2>/dev/null; then exit 0; fi
fi
echo $$ > "$DIR/watch.pid"
trap 'rm -f "$DIR/watch.pid"' EXIT INT TERM

log "watcher start (pid $$)"

while true; do
  logcat -b events -s am_proc_start 2>/dev/null | while read -r line; do
    case "$line" in
      *"$GAME"*) ;;
      *) continue ;;
    esac

    fields=$(echo "$line" | sed -n 's/.*: \[\(.*\)\]$/\1/p')
    pid=$(echo "$fields" | awk -F, '{print $2}' | tr -d ' ')
    [ -n "$pid" ] || continue
    kill -0 "$pid" 2>/dev/null || continue          # событие из истории — процесс уже умер
    pidof "$GAME" 2>/dev/null | grep -qw "$pid" || continue
    patched "$pid" && continue                      # уже переведён
    [ -f "$JS" ] || { log "нет run.js"; continue; }
    [ -x "$INJ" ] || { log "нет frida-inject"; continue; }

    log "игра стартовала: pid=$pid, ждём il2cpp"
    i=0
    while [ $i -lt 90 ]; do
      grep -q libil2cpp.so /proc/$pid/maps 2>/dev/null && break
      kill -0 "$pid" 2>/dev/null || break
      sleep 1
      i=$((i+1))
    done
    if ! kill -0 "$pid" 2>/dev/null; then log "процесс исчез"; continue; fi

    "$INJ" -p "$pid" -s "$JS" -e >> "$LOG" 2>&1
    code=$?
    log "инжектор pid=$pid завершился с кодом $code"
    if [ $code -eq 0 ]; then
      echo "$pid $(stat -c %Y "$JS" 2>/dev/null)" > "$STATE"
    fi
  done
  log "logcat отвалился, перезапуск через 3 с"
  sleep 3
done
