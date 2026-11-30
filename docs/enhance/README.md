# 网络增强模块 · 清单格式

这一页只能从 GitHub 拉模块，规则写死在代码里（`net/GithubSource.kt`、`net/EnhanceModule.kt`）。

## 地址限制

- 只接受 `https`
- 只认这几个域名：`github.com`、`raw.githubusercontent.com`、`api.github.com`、`objects.githubusercontent.com`、`codeload.github.com`
- 只允许 443 端口
- 重定向最多 3 跳，每一跳都重新校验域名

## 清单（manifest.json）

```json
{
  "modules": [
    {
      "id": "dns-common",
      "name": "常用公共 DNS",
      "version": "1.0.0",
      "kind": "dns",
      "summary": "一句话说明",
      "url": "https://raw.githubusercontent.com/用户名/仓库/main/docs/enhance/dns-common.json",
      "sha256": "64 位小写十六进制",
      "size": 334
    }
  ]
}
```

字段规则：

| 字段 | 要求 |
| --- | --- |
| `id` | 小写字母或数字开头，只能是 `a-z 0-9 . _ -`，最长 64 位。不合法整条丢弃（挡 `../` 这类路径穿越） |
| `sha256` | 必须 64 位小写十六进制。缺失或不合法整条丢弃 —— 没有哈希就不允许下载 |
| `url` | 必须通过上面的地址限制，否则整条丢弃 |
| `kind` | `dns` / `ping` / `note`，其他值按「未知类型」处理，只原样展示文本 |
| `size` | 可选，只用于列表显示，校验以 `sha256` 为准 |

单条不合格只丢那一条，不会让整份清单失效。

## 官方目录（index.json）

App 里「同步官方目录」按钮读的是这个文件，地址写死在代码里（`net/EnhanceModule.kt` 的 `OfficialCatalog.INDEX_URL`）：

```
https://raw.githubusercontent.com/popokaikai/Network-detection/main/docs/enhance/index.json
```

格式和上面的 `manifest.json` **完全一样**，一条规则都没多加。区别只在于：

- 地址是内置的，用户不用知道也不用填，进页面就能搜、能装；
- 它必须写 `url`，因为这里的模块不是从安装包里读的；
- 每条 `url` 现在指回 `app/src/main/assets/enhance/<id>.json`——也就是内置模块的**同一份字节**，避免同一份内容在仓库里存两处、改一处忘另一处。

所以改内置模块的正确顺序是：改 `assets/enhance/<id>.json` → 重算哈希 → 同时更新 `assets/enhance/manifest.json` 和本目录的 `index.json`。两个文件的 `sha256` 必须一致，否则 App 会在安装阶段提示「哈希不匹配，已丢弃」。

`docs/enhance/` 下几个早期样例文件（`dns-common.json`、`ping-common.json` 等）只是文档示例，不参与同步；**真正会被下载的是 `index.json` 里写明的地址**。

## 模块内容

- `kind: dns` → 读 `servers[]`，每项 `{ "name", "ip", "doh" }`
- `kind: ping` → 读 `targets[]`，每项 `{ "host", "note" }`
- `kind: note` → 读 `text`（纯文本）
- 其他字段一律忽略；未知类型整段按文本截断展示

## 上传前怎么算哈希

模块文件的哈希要对**字节**算，不能对转码后的字符串算。命令行：

```bash
sha256sum dns-common.json
```

输出的小写 64 位十六进制直接填到清单的 `sha256` 里。

改了模块文件就必须重算哈希、同步改清单，否则 App 会拒收（提示「哈希不匹配，已丢弃」）。

## 安全边界

- 清单 256 KB、单模块 512 KB 上限，超了立刻断开连接
- 下载回来的字节先算 SHA-256，一致才写入 `filesDir/enhance/<id>.json`
- 文件只当文本读，永远不会被当成代码执行
- 长按列表项可以移除本地副本
