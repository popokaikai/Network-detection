#!/bin/sh
# 一条命令把改动推到两条更新路线：GitHub(main) + Gitee(master)。
#
#   sh scripts/push-all.sh "feat: 胶囊贴合放大"   # 提交 + 推两条
#   sh scripts/push-all.sh                        # 不提交，只推当前 HEAD
#   FORCE=1 sh scripts/push-all.sh "init"         # 首次推 / 历史无关时必须放开
#
# 凭据二选一，脚本自动挑：
#   1) SSH（推荐，一次配好长期免输）
#      GitHub：公钥加到 https://github.com/settings/keys
#      Gitee ：公钥加到 https://gitee.com/profile/sshkeys
#   2) Token（本机没配 SSH 时用，临时）
#      GH_TOKEN=ghp_xxx GITEE_TOKEN=yyy sh scripts/push-all.sh
#      GitHub 用 classic PAT 勾 repo；Gitee 用「设置 → 私人令牌」
#
# 为什么不用「一个 remote 挂两个 pushurl」：
# 两条路的分支名不一样（GitHub 默认 main，Gitee 默认 master），
# 而 pushurl 只能给同一个分支指定同一个目标名，做不到「main 推成 master」。
# 所以老老实实两个 remote + 两次显式 refspec。

set -u

GH_OWNER=popokaikai
GH_REPO=Network-detection
GH_BRANCH=main
GE_OWNER=popokaikai
GE_REPO=network-detection
GE_BRANCH=master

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

head_sha=$(git rev-parse HEAD)
failed=0

# $1=branch $2=url $3=label $4=force-opt
push_one() {
    branch=$1
    url=$2
    label=$3
    fopt=$4
    echo "==> $label → $branch"
    remote_sha=$(git ls-remote --heads "$url" "refs/heads/$branch" 2>/dev/null | cut -f1)
    if [ "$remote_sha" = "$head_sha" ]; then
        echo "    远端已是 $head_sha，跳过"
        return 0
    fi
    out=$(git push $fopt "$url" "HEAD:$branch" 2>&1)
    code=$?
    printf '%s\n' "$out" | sed 's/x-access-token:[^@]*/x-access-token:***/g; s#://[^/]*:[^@]*@#://***:***@#g'
    if [ "$code" -ne 0 ]; then
        return 1
    fi
    after=$(git ls-remote --heads "$url" "refs/heads/$branch" 2>/dev/null | cut -f1)
    if [ "$after" = "$head_sha" ]; then
        echo "    成功，远端 $branch = $head_sha"
        return 0
    fi
    echo "    推送命令成功但远端 SHA 不符（$after），检查权限" >&2
    return 1
}

# ---------- 路线 1：GitHub ----------
if [ -n "${GH_TOKEN:-}" ]; then
    gh_url="https://x-access-token:$GH_TOKEN@github.com/$GH_OWNER/$GH_REPO.git"
    gh_hint="token 可能没 write 权限：classic PAT 要勾 repo 全部"
else
    gh_url="git@github.com:$GH_OWNER/$GH_REPO.git"
    gh_hint="公钥没加到 GitHub？https://github.com/settings/keys"
fi
gh_force=""
if [ "${FORCE:-0}" = "1" ]; then
    if [ -n "${GH_TOKEN:-}" ]; then gh_force="--force"; else gh_force="--force-with-lease"; fi
fi
push_one "$GH_BRANCH" "$gh_url" "路线 1/2：GitHub" "$gh_force" || {
    failed=1
    echo "    $gh_hint" >&2
    echo "    首次推送/历史不一致：FORCE=1 sh scripts/push-all.sh" >&2
}

# ---------- 路线 2：Gitee ----------
if [ -n "${GITEE_TOKEN:-}" ]; then
    ge_url="https://$GE_OWNER:$GITEE_TOKEN@gitee.com/$GE_OWNER/$GE_REPO.git"
    ge_hint="私人令牌没推送权限？Gitee → 设置 → 私人令牌，勾 projects"
else
    ge_url="git@gitee.com:$GE_OWNER/$GE_REPO.git"
    ge_hint="公钥没加到 Gitee？https://gitee.com/profile/sshkeys"
fi
ge_force=""
if [ "${FORCE:-0}" = "1" ]; then
    if [ -n "${GITEE_TOKEN:-}" ]; then ge_force="--force"; else ge_force="--force-with-lease"; fi
fi
push_one "$GE_BRANCH" "$ge_url" "路线 2/2：Gitee" "$ge_force" || {
    failed=1
    echo "    $ge_hint" >&2
    echo "    首次推送/历史不一致：FORCE=1 sh scripts/push-all.sh" >&2
}

echo ""
if [ "$failed" = "0" ]; then
    echo "==> 两条路线都已完成，HEAD = $head_sha"
else
    echo "==> 至少一条路线失败，见上。" >&2
fi
exit "$failed"