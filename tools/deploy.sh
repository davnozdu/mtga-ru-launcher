#!/usr/bin/env bash
# deploy.sh [device_serial] — запустить MTG Arena с русским оверлеем.
#
# Ничего не копируется на телефон: агент целиком передаётся через frida.
# На телефоне нужен только frida-server (root, KernelSU уже есть).
set -euo pipefail
cd "$(dirname "$0")"

DEV="${1:-}"
ADB=(adb)
[ -n "$DEV" ] && ADB=(adb -s "$DEV")

command -v frida >/dev/null 2>&1 || {
  echo "нет frida-tools. Поставь:  python3 -m pip install --user frida-tools"
  exit 1
}

if [ -z "$DEV" ]; then
  DEV="$("${ADB[@]}" devices | awk '$2=="device"{print $1; exit}')"
  [ -n "$DEV" ] || { echo "телефон не найден (adb devices)"; exit 1; }
  ADB=(adb -s "$DEV")
fi
echo "устройство: $DEV"

[ -f mtga_ru.built.js ] || python3 build_agent.py

# frida-server: поднять, если ещё не запущен
"${ADB[@]}" shell 'su -c "pgrep -f frida-server >/dev/null 2>&1 || (nohup /data/local/tmp/frida-server -l 127.0.0.1 >/dev/null 2>&1 &)"'
sleep 1
if ! "${ADB[@]}" shell 'su -c "pgrep -f frida-server >/dev/null 2>&1"'; then
  echo "frida-server не запущен. Скачай frida-server-<та же версия, что у frida-tools>-android-arm64,"
  echo "распакуй в /data/local/tmp/frida-server  (chmod 755, su -c /data/local/tmp/frida-server &)"
  exit 1
fi

exec frida -D "$DEV" -f com.wizards.mtga -l mtga_ru.built.js --runtime=v8
