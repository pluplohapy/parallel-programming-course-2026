#!/usr/bin/env bash
set -euo pipefail
dir=$(cd "$(dirname "$0")" && pwd)
exec java -Xmx1g -cp "$dir/out" lab3.Stage1 --data "$dir/../data" "$@"
