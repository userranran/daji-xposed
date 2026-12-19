#!/bin/sh
# 依次构建 modules/ 下的所有模块
set -e
cd "$(dirname "$0")"
for d in modules/*/; do
  echo "==== $d"
  (cd "$d" && sh build.sh)
done
echo "ALL DONE"
