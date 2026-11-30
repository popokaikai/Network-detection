# Network detection · 网络检测

一个由中国个人开发者独自完成的 Android 网络检测工具。全部界面自绘，无第三方 SDK、无广告、无后台常驻联网。

> 同一份代码发布在两条线上，任意一条能访问就能拿到更新：
>
> - **GitHub**：<https://github.com/popokaikai/Network-detection>（分支 `main`）
> - **Gitee**：<https://gitee.com/popokaikai/network-detection>（分支 `master`）

## 功能

| 模块 | 说明 |
| --- | --- |
| 网络诊断 | 运营商、信号强度、Wi-Fi/移动数据状态、时延与丢包 |
| Wi-Fi 扫描 | 周边 AP 列表、频段、加密方式、信道占用 |
| 卫星 | GNSS 卫星方位与信噪比（按星座分组） |
| 5G 详情 | NSA/SA、频段、小区标识（受系统权限限制的部分会明确标注不可读） |
| 网络增强 | 从清单下载 DNS / Ping 数据模块，下载后按 SHA-256 校验才落盘 |

界面 4 个页签由底部悬浮胶囊导航切换；胶囊是自绘的磨砂玻璃，背后内容用 `RenderNode` + `RenderEffect` 做真实高斯模糊（不是半透明白色蒙版）。

## 编译

- JDK 17、Android SDK 36（`compileSdk 36`，`minSdk 36`）
- 直接用 AndroidIDE 打开本目录，或 `./gradlew :app:assembleDebug`
- 仓库里不含 `local.properties`（SDK 路径由 IDE 生成），也不含任何签名文件

```sh
./gradlew :app:assembleDebug      # 产物：app/build/outputs/apk/debug/app-debug.apk
```

## 两条更新路

应用的更新检查**内置两条线路**，按顺序探测，第一条不通自动走第二条：

| 顺序 | 线路 | 清单地址 |
| --- | --- | --- |
| 1 | Gitee | `https://gitee.com/popokaikai/network-detection/raw/master/docs/update.json` |
| 2 | GitHub | `https://raw.githubusercontent.com/popokaikai/Network-detection/main/docs/update.json` |

Gitee 排前面是有意的：国内访问 GitHub Raw 经常超时，而 Gitee 基本秒回。上次成功的线路会被记住，下次优先走它。

也可以在「设置 → 关于本应用」里手填一个自定义清单地址，填了就**只走那一条**（不再回退）。

发布新版本的流程：

1. 改 `app/build.gradle` 的 `versionCode` / `versionName`；
2. 改 `docs/update.json`，填上新的 `versionCode`、`versionName`、`downloadUrl`、`notes`；
3. 一条命令推两条线：

```sh
./scripts/push-all.sh "release: 0.0.2"
```

脚本做的事就是 `git push github main` + `git push gitee master`，两个仓库的内容永远一致。

## 目录

```
app/src/main/kotlin/pk/wanloucs/
├── GlassNavBar.kt        底部悬浮磨砂胶囊导航（全自绘）
├── ParallaxBackdrop.kt   背景视差
├── MainActivity.kt       主页：网络诊断
├── WifiActivity.kt       Wi-Fi 扫描
├── SatelliteActivity.kt  GNSS 卫星
├── Nr5gActivity.kt       5G 详情
├── EnhanceActivity.kt    网络增强模块
├── SettingsActivity.kt   设置 / 关于 / 检查更新
└── net/                  全部网络与系统信息读取逻辑
docs/                     可直接发布的 JSON（更新清单、增强模块清单）
scripts/                  双仓库推送脚本
```

## 许可

MIT，见 [LICENSE](LICENSE)。
