#!/system/bin/sh
# mtga-ru: автоподхват запуска MTG Arena + сбор баз по запросу приложения.
#
# Работает как KernelSU-модуль. Приложению root не нужен вообще: общение идёт
# только через его внешний каталог /sdcard/Android/data/cz.davnozdu.mtgaru/files/
#   run.js          словарь+агент (пишет приложение)
#   db-request      запрос на копирование баз игры
#   db/             сюда копируются базы
#   module.log      лог модуля
#   module-status   состояние
#
# Никакого опроса: watcher блокируется на logcat (событие старта процесса)
# и на inotifyd (появление файла-запроса).

GAME=com.wizards.mtga
DIR=/data/adb/mtga-ru
APPDIR=/sdcard/Android/data/cz.davnozdu.mtgaru/files
DBROOT=/sdcard/Android/data/com.wizards.mtga/files/Downloads/Raw
JS=$APPDIR/run.js
INJ=$DIR/frida-inject
LOG=$APPDIR/module.log
STATUS=$APPDIR/module-status

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG"; }

# один экземпляр
if [ -f "$DIR/watch.pid" ]; then
  old=$(cat "$DIR/watch.pid" 2>/dev/null)
  if [ -n "$old" ] && kill -0 "$old" 2>/dev/null; then exit 0; fi
fi
echo $$ > "$DIR/watch.pid"
trap 'rm -f "$DIR/watch.pid"' EXIT INT TERM

log "watcher start (pid $$)"

collect() {
  [ -f "$APPDIR/db-request" ] || return 0
  log "запрос на сбор баз"
  mkdir -p "$APPDIR/db"
  for prefix in Raw_ClientLocalization Raw_CardDatabase; do
    src=$(ls -t "$DBROOT"/${prefix}*.mtga 2>/dev/null | head -1)
    if [ -n "$src" ]; then
      cp "$src" "$APPDIR/db/${prefix}.mtga" && chmod 644 "$APPDIR/db/${prefix}.mtga"
      log "$prefix скопирован"
    else
      log "$prefix не найден"
    fi
  done
  rm -f "$APPDIR/db-request"
  echo "dbs $(date +%s)" > "$STATUS"
}

collect

# канал запросов: появление файла db-request
(
  while true; do
    # вывод inotifyd: "<событие>\t<каталог>\t<файл>"
    inotifyd - "$APPDIR" 2>/dev/null | while IFS="$(printf '\t')" read -r ev dir file; do
      case "$file" in db-request) collect ;; esac
    done
    sleep 5
  done
) &

# канал запуска игры: событие am_proc_start
while true; do
  logcat -b events -s am_proc_start 2>/dev/null | while read -r line; do
    case "$line" in
      *"$GAME"*) ;;
      *) continue ;;
    esac

    fields=$(echo "$line" | sed -n 's/.*: \[\(.*\)\]$/\1/p')
    pid=$(echo "$fields" | awk -F, '{print $2}' | tr -d ' ')
    [ -n "$pid" ] || continue
    kill -0 "$pid" 2>/dev/null || continue
    pidof "$GAME" 2>/dev/null | grep -qw "$pid" || continue

    already=""
    for t in /proc/$pid/task/*/comm; do
      n=$(cat "$t" 2>/dev/null)
      case "$n" in gum-js-loop|pool-frida) already=1 ;; esac
    done
    [ -n "$already" ] && continue

    [ -f "$JS" ] || { log "нет run.js — перевод не подключён"; continue; }

    i=0
    while [ $i -lt 90 ]; do
      grep -q libil2cpp.so /proc/$pid/maps 2>/dev/null && break
      kill -0 "$pid" 2>/dev/null || break
      sleep 1
      i=$((i+1))
    done
    kill -0 "$pid" 2>/dev/null || continue

    log "игра стартовала: pid=$pid, подключаю перевод"
    "$INJ" -p "$pid" -s "$JS" -e >> "$LOG" 2>&1
    code=$?
    log "инжектор pid=$pid, код $code"
    [ $code -eq 0 ] && echo "ready $pid" > "$STATUS"
  done
  log "logcat отвалился, перезапуск через 3 с"
  sleep 3
done
