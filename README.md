# 中州鹅 · 自用版（Zhongzhoueeee）

本仓库是 [SandyYuR/Zhongzhou-Goose](https://github.com/SandyYuR/Zhongzhou-Goose) 的**个人自用分支**，
只在自家设备上使用，改动只服务于我自己的输入习惯，**不提供技术支持、不同步上游的文档站、也不保证兼容别人的配置**。
需要完整、及时维护的版本，请用上游。

- 本仓库下载：[Releases](https://github.com/zghnby0825/Zhongzhoueeee/releases)（预发布 Nightly 包，与上游同一套构建产物命名）
- 上游仓库：[SandyYuR/Zhongzhou-Goose](https://github.com/SandyYuR/Zhongzhou-Goose)
- 上游手册（本仓库不维护文档分支，链接指向上游）：[用户手册](https://sandyyur.github.io/Zhongzhou-Goose/manual/DIRECT_RIME_USER_GUIDE_zh-CN)

## 相对上游的自定义

| 位置 | 改动 |
| --- | --- |
| 数字键盘 | 改成 4 行 × 5 列：`+ 1 2 3 ⌫` / `- 4 5 6 空格` / `* 7 8 9 @` / `!?# ABC 0 . 回车`；`+ - *` 上滑出 `= / %` |
| 内置键盘布局 | 只保留三套小鹤：小鹤双拼、小鹤万象 Pro、小鹤音形（首装默认**小鹤音形**）；上游 8 套布局与 4 套图标主题从内置资源移除，旧装若没改过会被自动清理 |
| 内置弹出字符 | `PopupPreset.json` 换成本机自用版本 |
| 菜单栏默认按钮 | 5 + 3：撤销、重做、浮动键盘、剪贴板、中英切换；主题、图标主题、重载配置 |
| 图标主题 | 只保留「谷歌」一套 |
| 关于页 | 源码、更新检查、致谢链接指向本仓库；手册链接仍指上游 |
| 导出 / 同步 | 部分机型（如华为鸿蒙 4.2）的 `Android/data` 目录不支持 `sendfile`，Rime 的配置备份会失败并把整条同步判为失败，导致「导出用户数据」报错；本版会检测到这种失败后关掉配置备份再重试一次（用户词典同步不受影响），导出文件名也改成本仓库前缀 `zhongzhoue-647Uni_` |

## 与上游同步

```sh
# 首次：确认远端
git remote add upstream https://gh-proxy.com/https://github.com/SandyYuR/Zhongzhou-Goose.git
# 之后一条命令查看差异并合并
tools/sync-upstream.sh
```

- 基线提交记录在 `.upstream-base`（当前 `5914302`），脚本会打印基线之后的上游记事、确认后 `--no-ff` 合并并更新记录。
- 也可以在 Actions 里手动跑 **同步上游** 工作流（`workflow_dispatch`），它做同样的事并推回本仓库。
- 冲突通常出现在 `BundledPresets.kt`（内置资源清单）与数字键盘，按自用版优先解。

## 构建

日常出包走 CI：Actions → **Commit CI** → *Run workflow*，勾选 `publish_release`，
四个 ABI 的签名构建与 JVM 测试通过后会创建 `nightly-<版本>-<时间戳>` 的预发布 Release（与上游同样的门禁与产物命名）。

本地构建：

```sh
./prepare_personal_build.sh
./gradlew -PbuildABI=arm64-v8a :app:assembleFxDebug
```

## 许可与致谢

沿用上游的 **LGPL-2.1-or-later**。前端能力来自 [Fcitx5 for Android](https://github.com/fcitx5-android/fcitx5-android)
与 [fxliang 的 fx 分支](https://github.com/fxliang/fcitx5-android)，输入引擎是 [Rime](https://rime.im/)。
感谢 [SandyYuR/Zhongzhou-Goose](https://github.com/SandyYuR/Zhongzhou-Goose) 的作者与社区贡献者。

> 应用包名与上游区分：`io.github.sandyyur.zhongzhougoose.x647Uni`（`x647Uni` 即 `.647Uni`，
> Android 要求包名每段以字母开头，所以前面加了 `x`）。因此本包可以与官方中州鹅**并存安装**，
> 数据互不影响；签名仍用自用密钥，与上游签名包不可互相覆盖升级。
