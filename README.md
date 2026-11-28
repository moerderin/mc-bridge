# MC Bridge

An MCP server and Forge mod that let Claude see a running Minecraft 1.20.1 game:
blocks, entities, inventory, recipes, quests, AE2 screens, screenshots, logs and
crash reports. It can also highlight blocks and, when asked, control the player.

## Install

1. Download `mc-bridge-0.9.0.zip` from [Releases](../../releases/latest) and unzip it.
2. Close Minecraft and double-click `Install.cmd`, or tell your Claude agent:
   "Read SETUP_FOR_CLAUDE.md and set up MC Bridge for me."

Requirements: Windows, Minecraft 1.20.1 with Forge 47, Python 3.10 or newer, and
Claude Code or Claude Desktop.

**Read [installer/README.txt](installer/README.txt) first.** It covers what the
tools can do to your game (player control has no in-game approval), what is sent to
Claude, and the permissive defaults of the optional server mod.

## Layout

| Path | Contents |
|---|---|
| `src/` | Forge mod (Java) |
| `bridge/` | MCP server (Python, standard library only) |
| `installer/` | Installer and instructions shipped in the release zip |

## Build

With JDK 17:

```powershell
.\gradlew.bat build
```

The jar is written to `build\libs\`.

The `installer/` scripts run from the unzipped release, where `mod/` and `bridge/`
sit beside them.
