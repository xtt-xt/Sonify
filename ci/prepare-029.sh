#!/usr/bin/env bash
set -euo pipefail
base=6ae22510a3fd7726c5efe9c57e8d128e677d012b
upstream=9da9a0a7b716bf65f1df2935c7d5fdd04b59743e
git fetch --no-tags --depth=10 https://github.com/XiaoZhi0729/Sonify.git "$upstream"
for patch in download-ui download-cover avatar-feedback about; do
  git apply --index "ci/$patch.patch"
done
git diff --binary "$base" "$upstream" -- app gradle.properties | git apply --index --3way
test "$(git write-tree --prefix=app/)" = 1b27114ad3bc249ea8deff6439cf5c2f7a0e634a
test "$(git hash-object gradle.properties)" = 81f60d182b0a1ba4620cd7984d7d0e551899f614
grep -E '^APP_VERSION_' gradle.properties
