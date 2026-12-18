#!/system/bin/sh
MODDIR=${0%/*}
D=/data/adb/mtga-ru
mkdir -p "$D"

i=0
while [ $i -lt 60 ]; do
  [ "$(getprop sys.boot_completed)" = "1" ] && break
  sleep 2
  i=$((i+1))
done

if [ -f "$MODDIR/frida-inject" ]; then
  cp -f "$MODDIR/frida-inject" "$D/frida-inject" && chmod 755 "$D/frida-inject"
fi

PKG=""
i=0
while [ $i -lt 30 ]; do
  PKG=$(pm path cz.davnozdu.mtgaru 2>/dev/null | head -1 | sed 's/^package://')
  [ -n "$PKG" ] && break
  sleep 2
  i=$((i+1))
done

if [ -n "$PKG" ]; then
  LIB=$(dirname "$PKG")/lib/arm64/libfridainject.so
  [ -f "$LIB" ] && cp -f "$LIB" "$D/frida-inject" && chmod 755 "$D/frida-inject"
  # нативный агент обновляется вместе с лаунчером (Zygisk подхватит его со следующей загрузки)
  NAT=$(dirname "$PKG")/lib/arm64/libmtgaru_native.so
  if [ -f "$NAT" ] && ! cmp -s "$NAT" "$MODDIR/zygisk/arm64-v8a.so"; then
    mkdir -p "$MODDIR/zygisk" && cp -f "$NAT" "$MODDIR/zygisk/arm64-v8a.so.tmp" \
      && chmod 644 "$MODDIR/zygisk/arm64-v8a.so.tmp" && mv -f "$MODDIR/zygisk/arm64-v8a.so.tmp" "$MODDIR/zygisk/arm64-v8a.so"
  fi
fi

if [ -f "$MODDIR/journal-buffer" ]; then
  cp -f "$MODDIR/journal-buffer" "$D/journal-buffer" && chmod 755 "$D/journal-buffer"
fi
cp -f "$MODDIR/watch.sh" "$D/watch.sh" && chmod 755 "$D/watch.sh"
rm -f "$D/run.js"          # старое место словаря: теперь run.js лежит в каталоге лаунчера
rm -rf "$D/watch.lock" "$D"/inj-* "$D"/native-* "$D"/cap-* "$D"/mon-* "$D"/limited-*   # после перезагрузки старые блокировки недействительны

# Надзиратель: если watcher упадёт или его убьют, через 10 с он поднимется снова.
# Второй экземпляр watch.sh сразу выходит (блокировка), так что цикл ничего не дублирует.
setsid sh -c 'echo -1000 > /proc/$$/oom_score_adj 2>/dev/null
  while true; do "'"$D"'/watch.sh"; sleep 10; done' >/dev/null 2>&1 &
