# YesSteveModel-Unofficial

[English](README.md) · **简体中文**

[![最新版本](https://img.shields.io/github/v/release/czqwq/YesSteveModel-Unofficial?label=release&color=blue)](https://github.com/czqwq/YesSteveModel-Unofficial/releases/latest)

YSMU 是 [Yes Steve Model](https://github.com/YesSteveModel/YesSteveModel) 在 **Minecraft Forge 1.7.10** 上的非官方移植版，可以用带动画的自定义模型替换玩家外观。

## 选择模型

进入世界后，默认按 **Alt + Y** 打开模型选择界面。如果服务器禁用了模型切换，这个快捷键会打开设置界面。

要添加自己的模型，请将模型放入单人游戏实例或服务端的 `config/ysmu/custom/` 目录。如果世界已经在运行，请由有权限的玩家或管理员执行 `/ysm reload`。

## 高版本音效和粒子（可选）

有些模型会用到 1.7.10 之后才加入的原版效果，例如投掷三叉戟的声音。YSMU 可以从本机安装的高版本 Minecraft 中读取这些资源。跳过配置也能正常使用模型，只是部分效果会缺失。

### 找到资源目录和资产索引

建议使用本机已安装的 Minecraft 1.20.1 或更新版本。先找到包含 `assets/` 的目录。

| 启动器 | 应填写的目录 |
| --- | --- |
| 官方启动器 | `.minecraft` 目录 |
| Prism Launcher 或 MultiMC | 启动器根目录，例如 `E:/modpack/gtnh/prismlauncher` |

打开 `assets/indexes/`，找到对应版本的 JSON 文件。**资产索引名取文件名去掉 `.json` 后的部分。** 例如 Minecraft 1.20.1 对应的文件是 `5.json`，所以填 `5`。

| Minecraft 版本 | 资产索引名（`HighVersionAssetVersion`） |
| --- | --- |
| 1.12.2 | `1.12.2` |
| 1.20.1 | `5` |
| 1.21.1 | `17` |
| 1.21.11 | `29` |

### 在游戏内启用音效

在聊天栏执行 `/ysm setgamepath <路径> <索引名>`。下面的示例使用上表中的 Prism Launcher 目录和 Minecraft 1.20.1 的索引名。

```text
/ysm setgamepath E:/modpack/gtnh/prismlauncher 5
```

命令会在客户端保存路径和索引名，并立即生效。如果还没有配置路径，第一次进入世界时，聊天栏会提示这条命令。

### 手动配置音效和粒子

打开客户端的 `config/ysmu.cfg`，修改 `local_assets` 一节。保存后**重启游戏**。

| 配置项 | 填写内容 |
| --- | --- |
| `HighVersionGamePath` | 包含 `assets/` 的目录 |
| `HighVersionAssetVersion` | 上表中的资产索引名 |
| `HighVersionJarVersion` | 可选。要从客户端 JAR 加载粒子贴图，填 `versions/` 下的版本目录名，例如 `1.20.1`。留空则沿用 1.7.10 自带的粒子。 |

> [!NOTE]
> **Prism Launcher 和 MultiMC** 用户可以将 `HighVersionJarVersion` 留空。YSMU 会在配置的目录下查找 `versions/<版本>/<版本>.jar`。这两个启动器的默认目录结构下，音效可以正常加载，但 YSMU 找不到存放粒子贴图的 JAR。

### 确认配置生效

在客户端日志中查找 `LocalAssetProvider initialized` 和 `Loaded ... sound events from sounds.json`。如果索引名缺失或填写有误，可以在日志或聊天栏中查看可用的索引名。配置有误时仍可继续游戏。

## 项目沿革

基于 [LgeacyYSM](https://github.com/YesSteveModel/LgeacyYSM) 移植的 [legacy 分支](https://github.com/Huli-fox/YesSteveModel-Unofficial/tree/legacy) 已停止维护。目前的开发重点是将新版 Yes Steve Model 移植到 1.7.10。
