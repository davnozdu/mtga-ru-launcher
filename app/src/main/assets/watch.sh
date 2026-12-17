#!/system/bin/sh
# mtga-ru: автоподхват запуска MTG Arena + сбор баз по запросу приложения.
#
# Работает как KernelSU-модуль. Приложению root не нужен вообще: общение идёт
# только через его внешний каталог /sdcard/Android/data/cz.davnozdu.mtgaru/files/
#   dict.bin        словарь для нативного агента (Zygisk; пишет приложение, читает компаньон)
#   run.js          словарь+агент для Frida (пишет приложение, если Zygisk нет)
#   db-request      запрос на копирование баз игры
#   db/             сюда копируются базы
#   update-request  запрос на установку update.apk (обновление лаунчера)
#   update-status   результат: ok / fail: …
#   module-caps     что умеет этот модуль (приложение по нему выбирает способ обновления)
#   module.log      лог модуля
#   module-status   состояние
#   journal-on      флаг из лаунчера: записывать лог игры для журнала партий
#   gamelog/        сюда пишется лог игры (только тег Unity процесса игры, пока флаг есть)
#   game-running    pid игры, пока она запущена (по нему лаунчер показывает кнопку поверх игры)
#
# Никакого опроса: watcher блокируется на logcat (событие старта процесса)
# и на inotifyd (появление файла-запроса).

# Своя группа процессов: по ней гасятся все наши циклы (logcat, inotifyd) — и при
# остановке, и когда следующий экземпляр добивает хвосты убитого. exec сохраняет pid,
# так что надзиратель из service.sh продолжает ждать этот же процесс.
if [ -z "$MTGA_RU_SID" ] && [ "$(cut -d' ' -f5 /proc/$$/stat 2>/dev/null)" != "$$" ]; then
  MTGA_RU_SID=1 exec setsid "$0" "$@"
fi

GAME=com.wizards.mtga
APP=cz.davnozdu.mtgaru
DIR=/data/adb/mtga-ru
APPDIR=/sdcard/Android/data/cz.davnozdu.mtgaru/files
DBROOT=/sdcard/Android/data/com.wizards.mtga/files/Downloads/Raw
JS=$APPDIR/run.js
INJ=$DIR/frida-inject
LOG=$APPDIR/module.log
STATUS=$APPDIR/module-status

LOCK=$DIR/watch.lock
ORPHAN_GROUP=""
LOG_MAX=262144          # лог модуля не растёт бесконечно: держим ~256 КБ
GLOG=$APPDIR/gamelog
GLOG_KEEP=8             # журнал: последних записей лога игры
GLOG_MAX=314572800      # одна запись не больше 300 МБ

log() {
  echo "$(date '+%Y-%m-%d %H:%M:%S') $*" >> "$LOG"
  size=$(stat -c %s "$LOG" 2>/dev/null || echo 0)
  if [ "$size" -gt "$LOG_MAX" ]; then
    tail -n 800 "$LOG" > "$LOG.tmp" 2>/dev/null && mv -f "$LOG.tmp" "$LOG"
  fi
}

# Живой ли наш watcher с этим pid (pid мог достаться другому процессу).
is_watcher() {
  [ -n "$1" ] && [ -r "/proc/$1/cmdline" ] && tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null | grep -q 'watch\.sh $'
}

# Один экземпляр. mkdir атомарен: два одновременных запуска не пройдут оба
# (раньше проверка pid-файла и запись шли раздельно — на телефоне висели два watcher'а).
mkdir -p "$DIR"
if ! mkdir "$LOCK" 2>/dev/null; then
  old=$(cat "$LOCK/pid" 2>/dev/null)
  # хозяин мог только что создать каталог и ещё не записать pid — даём ему секунду
  [ -z "$old" ] && { sleep 1; old=$(cat "$LOCK/pid" 2>/dev/null); }
  if is_watcher "$old" && [ "$old" != "$$" ]; then exit 0; fi
  # хозяин блокировки умер (kill -9, перезагрузка) — забираем её
  ORPHAN_GROUP=$old
  rm -rf "$LOCK"
  mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"

# Группа процессов: из service.sh watcher стартует через setsid и становится её лидером,
# тогда по TERM гасится вся группа (циклы, logcat, inotifyd) одним сигналом.
PGID=$(cut -d' ' -f5 /proc/$$/stat 2>/dev/null)

# Сироты прошлого экземпляра: если главный процесс убили kill -9, его фоновые циклы
# с logcat/inotifyd продолжали жить у init — так на телефоне оказалось два watcher'а.
# Прошлый экземпляр был лидером своей группы (setsid), её номер = его pid из блокировки:
# гасим всю группу разом. /proc умирающих процессов не читаем — на этом sh зависал.
kill_orphans() {
  [ -n "$1" ] && [ "$1" != "$PGID" ] || return 0
  # pgrep -g в toybox на Android ничего не находит — смотрим группу через ps
  ps -A -o PGID,ARGS 2>/dev/null | awk -v g="$1" '$1 == g && /watch\.sh/ { f = 1 } END { exit !f }' || return 0
  kill -9 -"$1" 2>/dev/null
}
kill_orphans "$ORPHAN_GROUP"
echo $$ > "$DIR/watch.pid"
# root-демон не должен попадать под low-memory killer
echo -1000 > /proc/$$/oom_score_adj 2>/dev/null
INOTIFY_PID=""
LOGCAT_PID=""
cleanup() {
  if [ "$PGID" = "$$" ]; then
    # мы лидер группы: свой TERM игнорируем, остальным — один сигнал на всю группу
    trap '' TERM
    kill -TERM -$$ 2>/dev/null
  fi
  for p in $INOTIFY_PID $LOGCAT_PID; do
    # список потомков собираем заранее: после смерти подоболочки они уйдут к init.
    # Сначала гасим саму подоболочку (иначе она успеет перезапустить logcat), потом потомков.
    desc=""
    for c in $(pgrep -P "$p" 2>/dev/null); do desc="$desc $c $(pgrep -P "$c" 2>/dev/null)"; done
    kill "$p" 2>/dev/null
    for c in $desc; do kill "$c" 2>/dev/null; done
  done
  INOTIFY_PID=""
  LOGCAT_PID=""
  [ "$(cat "$LOCK/pid" 2>/dev/null)" = "$$" ] && rm -rf "$LOCK"
  rm -f "$DIR/watch.pid"
}
trap cleanup EXIT
# в sh обработчик TERM/INT не завершает скрипт сам — выходим явно
trap 'cleanup; exit 0' INT TERM

# ждём монтирования /sdcard после перезагрузки
while [ ! -d /sdcard/Android/data ]; do
  sleep 2
done
mkdir -p "$APPDIR"

# Нативный агент (Zygisk-библиотека модуля) работает, если модуль включён и Zygisk запущен
# (NeoZygisk / Zygisk Next: демон zygiskd). Тогда Frida не нужна.
MODDIR=/data/adb/modules/mtga_ru
native_on() {
  [ -f "$MODDIR/zygisk/arm64-v8a.so" ] && [ ! -f "$MODDIR/disable" ] || return 1
  ps -A -o NAME 2>/dev/null | grep -q '^zygiskd'
}

log "watcher start (pid $$)"
echo "watching $$" > "$STATUS"
rm -f "$APPDIR/game-running"   # после перезапуска watcher'а прежний pid недействителен
rm -rf "$DIR"/cap-* "$DIR"/mon-*   # их циклы погибли вместе с прошлым watcher'ом
if native_on; then
  echo "update native journal" > "$APPDIR/module-caps"
  log "нативный агент (Zygisk) доступен — перевод подключается при старте игры без Frida"
else
  echo "update journal" > "$APPDIR/module-caps"
fi

collect() {
  [ -f "$APPDIR/db-request" ] || return 0
  rm -f "$APPDIR/db-request"
  log "запрос на сбор баз"
  mkdir -p "$APPDIR/db"
  for prefix in Raw_ClientLocalization Raw_CardDatabase; do
    src=$(ls -t "$DBROOT"/${prefix}*.mtga 2>/dev/null | head -1)
    if [ -n "$src" ]; then
      tmp="$APPDIR/db/${prefix}.mtga.tmp"
      dst="$APPDIR/db/${prefix}.mtga"
      if cp "$src" "$tmp" && chmod 644 "$tmp" && mv -f "$tmp" "$dst"; then
        log "$prefix скопирован"
      else
        rm -f "$tmp"
        log "$prefix ошибка копирования"
      fi
    else
      log "$prefix не найден"
    fi
  done
  echo "dbs $(date +%s)" > "$STATUS"
}

# Обновление лаунчера: APK скачал и проверил сам лаунчер (sha256, подпись).
# pm install -r не даст поставить APK с другим ключом поверх установленного,
# а --pkg — подсунуть под видом обновления другой пакет.
install_update() {
  [ -f "$APPDIR/update-request" ] || return 0
  rm -f "$APPDIR/update-request"
  apk="$APPDIR/update.apk"
  if [ ! -f "$apk" ]; then
    echo "fail: нет update.apk" > "$APPDIR/update-status"
    return 0
  fi
  size=$(stat -c %s "$apk" 2>/dev/null)
  log "обновление лаунчера: $size байт"
  # через pipe, а не перенаправлением: файл с /sdcard system_server может не прочитать (SELinux)
  out=$(cat "$apk" | pm install -r --pkg "$APP" -S "$size" 2>&1)
  code=$?
  log "pm install: код $code, $out"
  case "$out" in
    *Success*)
      rm -f "$apk"
      echo "ok $(date +%s)" > "$APPDIR/update-status"
      ;;
    *)
      # APK не трогаем: приложение попробует системный установщик
      echo "fail: $(echo "$out" | tail -1)" > "$APPDIR/update-status"
      ;;
  esac
}

collect
install_update

# канал запросов: появление файла db-request
(
  while true; do
    # вывод inotifyd: "<событие>\t<каталог>\t<файл>"
    inotifyd - "$APPDIR" 2>/dev/null | while IFS="$(printf '\t')" read -r ev dir file; do
      case "$ev:$file" in
        *[wny]*:db-request) collect ;;
        *[wny]*:update-request) install_update ;;
        *[wny]*:journal-on) capture_running ;;
      esac
    done
    collect
    install_update
    sleep 5
  done
) &
INOTIFY_PID=$!

# Журнал партий. Без читерства: пишется только то, что сама игра выводит в системный журнал
# под тегом Unity (Detailed Logs) — то же, что игра пишет в Player.log на ПК. В память и сеть
# игры ничего не лезет. Запись идёт, только пока есть флаг journal-on и жив процесс игры.
capture_start() {
  pid=$1
  [ -f "$APPDIR/journal-on" ] || return 0
  mkdir "$DIR/cap-$pid" 2>/dev/null || return 0      # одна запись на pid
  mkdir -p "$GLOG"
  # старые записи — прочь, держим последние GLOG_KEEP
  ls -t "$GLOG"/logcat-*.log 2>/dev/null | tail -n +"$GLOG_KEEP" | while read -r old; do rm -f "$old"; done
  out="$GLOG/logcat-$(date +%Y%m%d-%H%M%S).log"
  : > "$out"; chmod 644 "$out" 2>/dev/null
  log "журнал: запись лога игры pid=$pid → ${out##*/}"
  # -v raw: только текст сообщений; без -T: с начала буфера этого процесса (игра могла стартовать раньше)
  logcat -v raw --pid="$pid" -s Unity:V >> "$out" 2>/dev/null &
  echo $! > "$DIR/cap-$pid/logcat"
}

capture_stop() {
  pid=$1
  [ -d "$DIR/cap-$pid" ] || return 0
  lp=$(cat "$DIR/cap-$pid/logcat" 2>/dev/null)
  [ -n "$lp" ] && kill "$lp" 2>/dev/null
  rm -rf "$DIR/cap-$pid"
  log "журнал: запись лога игры pid=$pid остановлена"
}

# Игра запущена: метка game-running и надзор до её завершения (проверка раз в 5 с — копейки).
game_started() {
  pid=$1
  kill -0 "$pid" 2>/dev/null || return 0
  echo "$pid" > "$APPDIR/game-running"
  chmod 644 "$APPDIR/game-running" 2>/dev/null
  capture_start "$pid"
  mkdir "$DIR/mon-$pid" 2>/dev/null || return 0
  (
    while kill -0 "$pid" 2>/dev/null; do
      if [ -d "$DIR/cap-$pid" ]; then
        # флаг сняли или файл разросся — останавливаем запись
        cur=$(ls -t "$GLOG"/logcat-*.log 2>/dev/null | head -1)
        size=$(stat -c %s "$cur" 2>/dev/null || echo 0)
        if [ ! -f "$APPDIR/journal-on" ] || [ "$size" -gt "$GLOG_MAX" ]; then capture_stop "$pid"; fi
      fi
      sleep 5
    done
    capture_stop "$pid"
    [ "$(cat "$APPDIR/game-running" 2>/dev/null)" = "$pid" ] && rm -f "$APPDIR/game-running"
    rm -rf "$DIR/mon-$pid"
  ) &
}

# флаг journal-on появился во время игры — начинаем запись сразу
capture_running() {
  for pid in $(pidof "$GAME" 2>/dev/null); do capture_start "$pid"; done
}

# Подключение перевода к процессу игры. Одна инъекция на pid: атомарный
# каталог-метка + проверка потоков Frida в процессе.
injected() {
  for t in /proc/$1/task/*/comm; do
    case "$(cat "$t" 2>/dev/null)" in gum-js-loop|pool-frida) return 0 ;; esac
  done
  return 1
}

inject_pid() {
  pid=$1
  kill -0 "$pid" 2>/dev/null || return 0
  pidof "$GAME" 2>/dev/null | grep -qw "$pid" || return 0
  injected "$pid" && return 0

  # метки умерших процессов убираем, свою ставим атомарно; в метке — время старта
  # процесса, чтобы pid, доставшийся новой игре после перезагрузки, не считался занятым
  st=$(cut -d' ' -f22 "/proc/$pid/stat" 2>/dev/null)
  for m in "$DIR"/inj-*; do
    [ -d "$m" ] || continue
    mp=${m##*/inj-}
    if ! kill -0 "$mp" 2>/dev/null || [ "$(cat "$m/start" 2>/dev/null)" != "$(cut -d' ' -f22 "/proc/$mp/stat" 2>/dev/null)" ]; then
      rm -rf "$m"
    fi
  done
  mkdir "$DIR/inj-$pid" 2>/dev/null || return 0
  echo "$st" > "$DIR/inj-$pid/start"

  i=0
  while [ $i -lt 90 ]; do
    grep -q libil2cpp.so /proc/$pid/maps 2>/dev/null && break
    kill -0 "$pid" 2>/dev/null || break
    sleep 1
    i=$((i+1))
  done
  kill -0 "$pid" 2>/dev/null || return 0

  # метку ставит компаньон нативного агента, когда отдал игре словарь
  if [ -e "$DIR/native-$pid" ]; then
    echo "$pid" > "$DIR/inj-$pid/native"
    return 0
  fi
  [ -f "$JS" ] || { log "нет run.js — перевод не подключён (выберите перевод в лаунчере)"; rm -rf "$DIR/inj-$pid"; return 0; }

  log "игра стартовала: pid=$pid, подключаю перевод (Frida)"
  "$INJ" -p "$pid" -s "$JS" -e >> "$LOG" 2>&1
  code=$?
  log "инжектор pid=$pid, код $code"
  if [ $code -eq 0 ]; then
    echo "ready $pid" > "$STATUS"
  else
    rm -rf "$DIR/inj-$pid"     # не получилось — следующий подхват попробует снова
  fi
}

# Игра могла стартовать раньше watcher'а (загрузка, перезапуск модуля) — подхватываем.
catch_up() {
  for pid in $(pidof "$GAME" 2>/dev/null); do game_started "$pid"; inject_pid "$pid"; done
}

catch_up

# канал запуска игры: событие am_proc_start.
# -T 1: без старого содержимого буфера, только новые события.
# Цикл в фоне, а здесь — wait: sh выполняет обработчик TERM только после
# завершения команды переднего плана, а logcat | while не завершается никогда.
(
  while true; do
    logcat -b events -T 1 -s am_proc_start 2>/dev/null | while read -r line; do
      case "$line" in
        *"$GAME"*) ;;
        *) continue ;;
      esac
      fields=$(echo "$line" | sed -n 's/.*: \[\(.*\)\]$/\1/p')
      pid=$(echo "$fields" | cut -d, -f2 | tr -d ' ')
      [ -n "$pid" ] && { game_started "$pid"; inject_pid "$pid"; }
    done
    log "logcat отвалился, перезапуск через 3 с"
    sleep 3
    catch_up
  done
) &
LOGCAT_PID=$!

# если один из каналов умрёт — выходим целиком, надзиратель из service.sh поднимет заново
while kill -0 "$INOTIFY_PID" 2>/dev/null && kill -0 "$LOGCAT_PID" 2>/dev/null; do
  wait "$LOGCAT_PID"
done
log "канал событий завершился — перезапуск watcher'а"
exit 1
