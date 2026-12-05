#!/usr/bin/env bash
# 把上游 SandyYuR/Zhongzhou-Goose 的更新并入本仓库（中州鹅·自用版）。
#
# 用法：
#   tools/sync-upstream.sh            # 看差异 -> 确认 -> --no-ff 合并
#   tools/sync-upstream.sh --yes      # 不问，直接合并（CI 用）
#   UPSTREAM_REMOTE=upstream UPSTREAM_BRANCH=Zhongzhou-Goose tools/sync-upstream.sh
#
# 基线提交记录在仓库根的 .upstream-base，合并成功后更新它。
set -euo pipefail

cd "$(dirname "$0")/.."

UPSTREAM_REMOTE="${UPSTREAM_REMOTE:-upstream}"
UPSTREAM_BRANCH="${UPSTREAM_BRANCH:-Zhongzhou-Goose}"
BASE_FILE=".upstream-base"
ASSUME_YES=0
[ "${1:-}" = "--yes" ] && ASSUME_YES=1

if ! git remote get-url "$UPSTREAM_REMOTE" >/dev/null 2>&1; then
    echo "缺少远端 $UPSTREAM_REMOTE，先执行：" >&2
    echo "  git remote add $UPSTREAM_REMOTE https://gh-proxy.com/https://github.com/SandyYuR/Zhongzhou-Goose.git" >&2
    exit 2
fi

git fetch --no-recurse-submodules --prune "$UPSTREAM_REMOTE"
TARGET="$(git rev-parse "$UPSTREAM_REMOTE/$UPSTREAM_BRANCH")"
BASE="$( [ -f "$BASE_FILE" ] && cat "$BASE_FILE" || echo "$TARGET" )"

echo "上游 $UPSTREAM_BRANCH = $TARGET"
echo "本仓库基线        = $BASE"
echo

if git merge-base --is-ancestor "$TARGET" HEAD; then
    echo "已是最新，无需合并。"
    exit 0
fi

echo "基线上游之后的提交："
git --no-pager log --oneline --no-decorate "$BASE..$TARGET" | head -60
echo
echo "上游改动涉及的文件："
git --no-pager diff --stat "$BASE" "$TARGET" | tail -40
echo

if [ "$ASSUME_YES" -ne 1 ]; then
    read -r -p "合并 $UPSTREAM_REMOTE/$UPSTREAM_BRANCH 到当前分支？[y/N] " answer
    case "$answer" in
        y|Y|yes|YES) ;;
        *) echo "已取消。"; exit 1 ;;
    esac
fi

git merge --no-ff --no-edit -m "合并上游 $UPSTREAM_BRANCH@${TARGET:0:9}" "$TARGET" || {
    echo
    echo "合并冲突。按自用版优先解决（重点看 BundledPresets.kt 与 NumberKeyboard.kt），" >&2
    echo "解决后 git add -A && git commit，再重跑本脚本更新基线。" >&2
    exit 3
}

printf '%s\n' "$TARGET" > "$BASE_FILE"
echo
echo "已更新基线：$BASE_FILE -> $TARGET"
echo "记得跑一遍：./gradlew :app:testFxDebugUnitTest"
