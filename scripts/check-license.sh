#!/usr/bin/env bash
# 核查候选开源项目的许可证，避免引入 GPL 系代码
# 用法: ./check-license.sh owner/repo [owner/repo ...]

set -euo pipefail

if [ $# -eq 0 ]; then
  echo "用法: $0 owner/repo [owner/repo ...]"
  exit 1
fi

printf "%-45s %-16s %s\n" "REPO" "LICENSE" "判定"
printf '%.0s-' {1..90}; echo

for repo in "$@"; do
  json=$(curl -s "https://api.github.com/repos/$repo")
  spdx=$(printf '%s' "$json" | jq -r '.license.spdx_id // "NONE"')
  case "$spdx" in
    MIT|Apache-2.0|BSD-2-Clause|BSD-3-Clause|ISC)
      verdict="✅ 可引入" ;;
    LGPL-2.1|LGPL-3.0)
      verdict="⚠️ 动态链接可用" ;;
    GPL-2.0|GPL-3.0|AGPL-3.0)
      verdict="❌ 只可读思路" ;;
    NONE|null)
      verdict="❌ 无许可证=保留所有权利" ;;
    *)
      verdict="⚠️ 人工复核" ;;
  esac
  printf "%-45s %-16s %s\n" "$repo" "$spdx" "$verdict"
  sleep 1
done
