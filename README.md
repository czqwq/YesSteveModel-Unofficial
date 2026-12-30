# YesSteveModel-Unofficial

**English** · [简体中文](README.zh-CN.md)

[![Latest release](https://img.shields.io/github/v/release/czqwq/YesSteveModel-Unofficial?label=release&color=blue)](https://github.com/czqwq/YesSteveModel-Unofficial/releases/latest)

YSMU is an unofficial backport of [Yes Steve Model](https://github.com/YesSteveModel/YesSteveModel) for **Minecraft Forge 1.7.10**. It lets you replace your player model with a custom animated model.

## Choose a model

Press **Alt + Y** in a world to open the model picker. If the server has disabled model switching, this shortcut opens settings instead.

To add your own models, put them in `config/ysmu/custom/` in your single-player instance or on the server. If the world is already running, run `/ysm reload` with the required permissions.

## Optional sounds and particles

Some models use vanilla effects added after 1.7.10, such as the sound of a thrown trident. YSMU can read these assets from a newer Minecraft installation on your computer. You can skip this setup and still use the models.

### Find your assets

Start with a local installation of Minecraft 1.20.1 or later. Find the folder that contains `assets/`.

| Launcher | Folder to use |
| --- | --- |
| Minecraft Launcher | Your `.minecraft` folder |
| Prism Launcher or MultiMC | The launcher root, for example `E:/modpack/gtnh/prismlauncher` |

Open `assets/indexes/` and find the JSON file for your version. **Use the filename without `.json` as the asset index.** For Minecraft 1.20.1, the file is `5.json`, so enter `5`.

| Minecraft version | Asset index (`HighVersionAssetVersion`) |
| --- | --- |
| 1.12.2 | `1.12.2` |
| 1.20.1 | `5` |
| 1.21.1 | `17` |
| 1.21.11 | `29` |

### Enable sounds in game

Run `/ysm setgamepath <path> <index>` in chat. This example uses the Prism Launcher folder above and the Minecraft 1.20.1 index.

```text
/ysm setgamepath E:/modpack/gtnh/prismlauncher 5
```

The command saves the path and index on your client and applies them immediately. If you haven’t configured a path yet, you’ll see a reminder in chat when you first join a world.

### Configure sounds and particles manually

Open `config/ysmu.cfg` on your client and edit the `local_assets` section. **Restart Minecraft** after saving the file.

| Setting | What to enter |
| --- | --- |
| `HighVersionGamePath` | The folder containing `assets/` |
| `HighVersionAssetVersion` | The asset index from the table above |
| `HighVersionJarVersion` | Optional. Enter the version folder name under `versions/`, such as `1.20.1`, to load particle textures from the client JAR. Leave blank to use 1.7.10 particles. |

> [!NOTE]
> **Prism Launcher and MultiMC** users can leave `HighVersionJarVersion` blank. YSMU looks for `versions/<version>/<version>.jar` under the configured folder. With the standard layout of these launchers, sounds work but YSMU can’t find that JAR for particle textures.

### Check the setup

Look for `LocalAssetProvider initialized` and `Loaded ... sound events from sounds.json` in the client log. If the index is missing or incorrect, check the log or chat for the available index names. You can keep playing while you fix the setting.

## Project history

The [legacy branch](https://github.com/Huli-fox/YesSteveModel-Unofficial/tree/legacy), based on [LgeacyYSM](https://github.com/YesSteveModel/LgeacyYSM), is no longer maintained. Development now focuses on bringing the current Yes Steve Model codebase to 1.7.10.
