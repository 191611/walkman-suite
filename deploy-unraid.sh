#!/bin/sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$SCRIPT_DIR"

if [ ! -f .env ]; then
    cp .env.example .env
    echo "Created .env from .env.example. Review the paths, then run this script again."
    exit 0
fi

docker compose up -d --build
docker compose ps
