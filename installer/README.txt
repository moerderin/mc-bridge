MC Bridge {{VERSION}}
===============

Lets Claude see your running Minecraft game (blocks, entities, inventory,
recipes, quests, AE2 screens, screenshots, logs and crash reports), highlight
blocks for you and, when you ask, control your character.

Two parts:
  mod\     a Forge mod for your game. Optional on servers (see below).
  bridge\  the MCP server (Python) that Claude talks to.

You need
--------
  - Windows
  - Minecraft 1.20.1 with Forge 47 (made with Forge 47.4.28)
  - Python 3.10 or newer: https://www.python.org/downloads/
  - Claude Code, or the Claude Desktop app

Install or upgrade
------------------
  1. Close Minecraft.
  2. Unzip this whole folder somewhere. Do not run it from inside the zip.
  3. Double-click Install.cmd and pick your modpack when asked. If an older MC
     Bridge is installed it asks before moving it to mc-bridge\old-mods.
     If Windows warns about a downloaded file, read install.ps1 first if you
     want to see what it does.
  4. Start the game and join a world or server.

The installer adds:
  <instance>\mods\mcbridge-{{VERSION}}.jar
  <instance>\mc-bridge\
  <instance>\.mcp.json   (other servers in it are kept; old file saved as .bak)

Connect Claude
--------------
Claude Code:
  Open Claude Code in your instance folder. Approve the "mc-bridge" server when
  asked. Then ask: "check the game status".

Claude Desktop:
  Settings > Developer > Edit Config. Copy the "mc-bridge" entry from
  <instance>\mc-bridge\claude_desktop_config_snippet.json into "mcpServers".
  If the config has no "mcpServers" yet, add the whole block inside the outer
  braces. Save, then quit Claude Desktop completely and reopen it.

What it can do to your game
---------------------------
  - Reading changes nothing. Highlight boxes show only on your screen.
  - PLAYER CONTROL: Claude can move and turn your character, use items, attack
    and break blocks. There is NO Yes/No screen for this. Press Backspace in the
    game to stop it. Your character can get hurt. If your Claude app asks before
    using a tool, think before always allowing control_player.
  - Commands: a short list of read-only commands is sent right away. Any other
    command shows a Yes/No screen and is sent only if you click Yes.
  - Chat messages also need your Yes.
  - Changes to server files (see below) also need your Yes.
  - You can switch all of these screens off, for example to run a bot: set
    "requireApproval = false" in <instance>\config\mcbridge-client.toml.
    Claude then does these things at once, with your permissions. Limits on how
    often commands and chat are sent still apply.
  - Commands run as you, with your server permissions. read_block_entity_full
    needs op.
  - Check that your server's rules allow this kind of mod. Automating your
    character is often forbidden.

Server mod (optional)
---------------------
  You can join servers without installing anything on them. Tools whose names
  start with "server_", and read_ae2_network, need the same jar in the server's
  mods folder (restart the server). They only read, unless the server owner
  switches on file access (below).

  Server owners: by default EVERY player with the mod can read any loaded block's
  contents, and the server's logs and crash reports (these can include other
  players' chat, names, commands and positions). To limit non-ops, edit
  <world>\serverconfig\mcbridge-server.toml: allowNonOps, nonOpRange,
  nonOpBlockData, nonOpLogs. "enabled = false" turns the server part off.

Server file access (off by default)
-----------------------------------
  Set "fileAccess = true" in <world>\serverconfig\mcbridge-server.toml to let
  ops list, read, create and change text files anywhere in the server folder.
  "fileAccessLevel" is the op level needed (default 4).

  - WARNING: this includes scripts, startup files and server.properties with its
    passwords. Whoever can change them can in effect run code on the server
    machine. Switch it on only if you trust every op at that level, and whatever
    AI they connect.
  - Each change shows a Yes/No screen to the player making it, unless they
    switched it off. That screen is part of their mod, so the server itself
    relies only on the op check.
  - The old file is copied to <server>\mcbridge-backups\ first, and every file
    request that reaches the server is written to its log. Delete old backups
    yourself.
  - Off limits: changing MC Bridge's settings, jar, scripts, .mcp.json or
    backups, the logs folder, and anything in the mcbridge token folder. Only
    level 4 may change ops.json. Someone who can edit scripts or startup files
    could still get around these limits. Nothing outside the server folder is reachable.
    Links that lead outside it are refused.
  - Text files only (UTF-8, up to 1 MB). No deleting or renaming. About 30 KB of
    text per change.
  - In single player and LAN worlds the "server folder" is your instance folder.

Privacy
-------
  - On your computer the mod listens only locally and requires a secret token,
    created on first launch in <instance>\mcbridge\token.txt. Do not share it.
  - Whatever Claude reads is sent to Claude. That includes screenshots (with any
    chat on screen), logs, config files and scripts, which can contain secrets.
    IPv4 addresses are masked in text from files; server host names are not.

Turn off or remove
------------------
  Turn off: create an empty file named DISABLE (no extension) in
  <instance>\mcbridge\. Delete it to turn the bridge back on.

  Remove: close the game, delete mods\mcbridge-{{VERSION}}.jar, the mc-bridge and
  mcbridge folders, and the "mc-bridge" entry in .mcp.json (and in the Claude
  Desktop config if you added it).

Problems
--------
  "MC Bridge files not found"  Start the game once with the mod installed.
  "Cannot reach the game"      The game must be running.
  available=false              The server does not have the mod.
  Server missing in Claude     Restart Claude. Check that the Python path in
                               .mcp.json still exists.
  Moved the instance folder    Run Install.cmd again.
