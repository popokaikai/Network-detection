# docs —— 应用自己读的两份 JSON

这个目录里的东西不是给编译器读的，是给**运行时的 App** 读的。它们跟着代码一起被推到两个仓库，
App 直接从仓库的 raw 地址取。

## 两条更新线路

同一份内容同时存在于两个仓库，App 内置了这两条线路，按顺序探测：

| 顺序 | 线路 | 默认分支 | 清单地址 |
| --- | --- | --- | --- |
| 1 | Gitee | `master` | `https://gitee.com/popokaikai/network-detection/raw/master/docs/update.json` |
| 2 | GitHub | `main` | `https://raw.githubusercontent.com/popokaikai/network-detection/main/docs/update.json` |

- Gitee 排第一：国内访问 `raw.githubusercontent.com` 经常超时，Gitee 基本秒回。
- 一条不通自动换下一条；**上次成功的那条会被记住**，下次优先走它。
- 两条都失败时，界面会把两条线路各自的失败原因都列出来（例如 `Gitee：连不上；GitHub：HTTP 404`），
  这样一眼能分清是网络问题还是清单写错了。
- 设置页那个输入框留空 = 走内置两条线路；填了自定义地址 = **只走那一条，不回退**。

两条线路的 URL 写在 `UpdateChecker.Route` 里。**改仓库默认分支名必须同步改那里**，否则两条线路一起 404。

## 1. 更新清单 → `update.json`

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `versionCode` | 强烈建议 | 整数，单调递增。**只有这个字段可靠**，比较时优先用它 |
| `versionName` | 是 | 展示用版本号，如 `1.2.0` |
| `downloadUrl` | 否 | 新版本 APK 的 https 地址。有它就多出一个「下载 x.y.z」按钮；留空则只提示版本号 |
| `notes` | 否 | 这一版改了什么，一行话 |

规则补充：

- 只有 `versionCode` 和本机的都大于 0 时才按数字比较；否则退回字符串比较，
  且**只判断是否相同**——宁可漏报，也不误报「有新版本」。
- 当前这份写的是 `0.0.1 / 1`，与 `app/build.gradle` 里的版本一致，所以装完点检查会显示
  「已是最新版本」。**发新版时才把它改大**，改完两条线路自然都生效（同一个提交推两个仓库）。
- 只接受 https。

## 2. 增强模块清单 → `enhance/manifest.json`

在「网络增强模块」页填它的地址。字段规则、三种 `kind` 的内容结构、
SHA-256 怎么算，全部写在 [`enhance/README.md`](enhance/README.md) 里。

注意：增强模块这一路仍然**只允许 GitHub 域名**（`GithubSource` 的白名单），
没有做 Gitee 线路 —— 因为它要下载文件、比对哈希，攻击面比「读一个版本号」大得多。
要加 Gitee 支持必须先在那份白名单里显式放行，不能顺手放。

## 一句话区别

- `update.json` 回答「我是不是旧版本」，只有一个版本号，不涉及任何文件落盘。
- `enhance/manifest.json` 回答「有哪些数据模块可以下载」，每条都要过 SHA-256 校验。
