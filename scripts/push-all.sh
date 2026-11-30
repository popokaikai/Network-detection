#!/bin/sh
# 一条命令把改动推到两条更新路线：GitHub(main) + Gitee(master)。
#
#   sh scripts/push-all.sh "feat: 胶囊贴合放大"   # 提交 + 推两条
#   sh scripts/push-all.sh                        # 不提交，只推当前 HEAD
#   FORCE=1 sh scripts/push-all.sh "init"         # 首次推 Gitee，历史无关时必须放开
#
# 为什么不用「一个 remote 挂两个 pushurl」：
# 两条路的分支名不一样（GitHub 默认 main，Gitee 默认 master），
# 而 pushurl 只能给同一个分支指定同一个目标名，做不到「main 推成 master」。
# 所以老老实实两个 remote + 两次显式 refspec。

set -u

force=""
if [ "${FORCE:-0}" = "1" ]; then
    force="--force-with-lease"
fi

msg="${1:-}"
if [ -n "$msg" ]; then
    git add -A || exit 1
    if git diff --cached --quiet; then
        echo "==> 没有需要提交的改动，只做推送。"
    else
        git commit -m "$msg" || exit 1
    fi
fi

if ! git rev-parse --abbrev-ref HEAD >/dev/null 2>&1; then
    echo "当前目录不是 git 仓库" >&2
    exit 1
fi

failed=0

echo "==> 路线 1/2：GitHub → main"
if ! git push $force github "HEAD:main"; then
    failed=1
    echo "    GitHub 没推上去。首次推送或历史不一致时试：FORCE=1 sh scripts/push-all.sh"
fi

echo "==> 路线 2/2：Gitee → master"
if ! git push $force gitee "HEAD:master"; then
    failed=1
    echo "    Gitee 没推上去。首次推送（两个仓库历史无关）一般需要：FORCE=1 sh scripts/push-all.sh"
fi

if [ "$failed" = "0" ]; then
    echo "==> 两条路线都已完成。"
else
    echo "==> 至少一条路线失败，见上。" >&2
fi
exit "$failed"
