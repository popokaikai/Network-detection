#!/bin/sh
# 用 GitHub API 创建仓库并首次推送。
# 用法：GH_TOKEN=ghp_xxxxxxxx sh scripts/create-github-repo.sh
# 需要一个 token：classic PAT 勾 repo；或 fine-grained 勾 Administration: Repositories = Read and write
set -u

OWNER=popokaikai
REPO=Network-detection
BRANCH=main
DESC="网络检测与诊断工具（悬浮导航 / 网络诊断 / Wi-Fi / 卫星 / 5G / 增强模块）"

if [ -z "${GH_TOKEN:-}" ]; then
    echo "缺少 GH_TOKEN。用法：GH_TOKEN=ghp_xxx sh scripts/create-github-repo.sh"
    exit 1
fi

api() {
    method=$1
    path=$2
    body=${3:-}
    if [ -n "$body" ]; then
        curl -sS -m 30 -X "$method" \
            -H "Authorization: Bearer $GH_TOKEN" \
            -H "Accept: application/vnd.github+json" \
            -H "X-GitHub-Api-Version: 2022-11-28" \
            -d "$body" "https://api.github.com$path"
    else
        curl -sS -m 30 -X "$method" \
            -H "Authorization: Bearer $GH_TOKEN" \
            -H "Accept: application/vnd.github+json" \
            -H "X-GitHub-Api-Version: 2022-11-28" \
            "https://api.github.com$path"
    fi
}

# ---- 1. 只看 token 是谁，顺便验证 token 有效 ----
echo "== 校验 token"
me=$(api GET /user)
case "$me" in
    *'"login"'*) echo "   身份：$(printf '%s' "$me" | sed -n 's/.*"login": *"\([^"]*\)".*/\1/p' | head -1)" ;;
    *) echo "   token 无效或网络不通："; printf '%s\n' "$me" | head -6; exit 1 ;;
esac

# ---- 2. 仓库是否已存在 ----
echo "== 检查仓库 $OWNER/$REPO"
exist=$(api GET "/repos/$OWNER/$REPO")
case "$exist" in
    *'"full_name"'*) echo "   已存在，跳过创建" ;;
    *)
        echo "   不存在，创建中"
        made=$(api POST /user/repos "{\"name\":\"$REPO\",\"description\":\"$DESC\",\"private\":false,\"has_issues\":true,\"has_wiki\":false}")
        case "$made" in
            *'"full_name"'*) echo "   创建成功：$OWNER/$REPO" ;;
            *) echo "   创建失败："; printf '%s\n' "$made" | head -12; exit 1 ;;
        esac
        ;;
esac

# ---- 3. 首次推送（空库或 stub 提交，必须 force）----
# 用 token 走 HTTPS 推送，这样即使 SSH 公钥还没加到 GitHub 也能一次成功。
echo "== 推送本地 main -> github/$BRANCH"
url="https://x-access-token:$GH_TOKEN@github.com/$OWNER/$REPO.git"
git push "$url" "HEAD:$BRANCH" --force 2>&1 | sed 's/x-access-token:[^@]*/x-access-token:***/g'
head_sha=$(git rev-parse HEAD)
remote_sha=$(git ls-remote --heads "$url" "refs/heads/$BRANCH" 2>/dev/null | cut -f1)
if [ "$remote_sha" = "$head_sha" ]; then
    echo "   推送成功，远端 $BRANCH = $head_sha"
else
    echo "   推送失败：远端 $BRANCH = ${remote_sha:-无}，本地 HEAD = $head_sha"
    echo "   token 可能没有 write 权限（classic 要勾 repo）"
    exit 1
fi

# 顺手把 remote 的 fetch 地址保持为 SSH（日常推送仍走 ssh）
git remote get-url github >/dev/null 2>&1 || \
    git remote add github "git@github.com:$OWNER/$REPO.git"

# ---- 4. 收尾 ----
echo "== 完成"
echo "   仓库：https://github.com/$OWNER/$REPO"
echo "   若仓库设置里许可证显示为 Unknown，等 1 分钟让 GitHub 自动识别 LICENSE（MIT）"
echo "   开关自动流程：sh scripts/push-all.sh   （一条命令同步 GitHub + Gitee）"
