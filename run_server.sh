#!/usr/bin/env bash
# LASER POLICE FOKKER — запуск веб-сервера с доступом к USB-serial (/dev/ttyUSB0).
# Решает Errno 13 Permission denied: запускает процесс в группе dialout через sg,
# не требуя перелогина.
set -e

cd "$(dirname "$0")"      # папка проекта (laser-police-fokker)
PROJ="$PWD"

# venv: создать при отсутствии, поставить зависимости
if [ ! -d venv ]; then
  echo ">> создаю venv"
  python3 -m venv venv
  ./venv/bin/pip install -q --upgrade pip
  ./venv/bin/pip install -q django pillow pyserial python-dotenv numpy
fi

# проверка членства в dialout
if ! getent group dialout | grep -qw "$USER"; then
  echo "!! ты не в группе dialout. выполни один раз:  sudo usermod -aG dialout $USER"
  echo "   затем снова запусти этот скрипт."
  exit 1
fi

PORT="${1:-/dev/ttyUSB0}"
if [ -e "$PORT" ]; then
  echo ">> порт $PORT найден: $(ls -l "$PORT")"
else
  echo "!! $PORT не найден — гравер подключён и включён? (сервер всё равно стартует)"
fi

echo ">> старт сервера в группе dialout (http://0.0.0.0:8000)"
exec sg dialout -c "cd '$PROJ' && source venv/bin/activate && exec python manage.py runserver 0.0.0.0:8000"
