# Kit Bot (made by MRNPC_120)

Meteor Client addon that delivers kit shulkers. Target: Minecraft 1.21.11.
Status: compiles on GitHub Actions, not yet tested in game.

## Build
Option A (your PC): install JDK 21, then run `gradlew.bat build` (Windows) or `./gradlew build`.
Option B (GitHub): upload all files to a repository (keep the .github folder),
open Actions, wait for "Build", download the "Kit-Bot" artifact.

The jar is in build/libs. Put it in .minecraft/mods next to Fabric Loader and Meteor Client.

## Set up the bot
1. Name your kit shulkers in an anvil, e.g. "pvp kit", "build kit".
2. Put them in chests or barrels the bot can reach without walking (about 4 blocks).
   Keep free space in them.
3. Set your bed or home there: /sethome stash
4. Keep the bot's inventory empty. /kill drops EVERYTHING it carries.
5. Open Meteor, category Kit Bot, module kit-bot. Add your kit names to "kits".
6. Ask a friend to whisper the bot once and check "whisper-regex" matches the server's format.
7. Enable the module.

## Player commands (whisper the bot)
- `/msg BotName !kits`             list kits
- `/msg BotName !kit pvp`          one pvp kit
- `/msg BotName !kit pvp 3`        three pvp kits
- `/msg BotName !kit pvp 2 build 1` mixed order

The player accepts the teleport. The bot drops the kits next to them and returns home.
Check your server's rules before running a bot.

## Advertiser
Module "kit-bot-advertiser" in the Kit Bot category sends your messages to chat slowly and backs off on spam warnings.
Set "server-filter" to your server (default 6b6t.org). Check that the server allows advertising.

## Signs on chests
Put a sign on or next to a chest or barrel and write a kit name from the "kits" list on it (exact name, any line, front or back).
The bot takes every shulker from that container as that kit, whatever the shulker is named.
Containers with a sign for a kit that is not in the order are skipped. Unsigned containers still work by shulker name,
unless "signed-containers-only" is on. Containers must still be within about 4 blocks of the bot.

## Return mode and coordinates
- return-mode KILL (default): the bot dies to drop everything. DROP_AND_HOME: it throws the shulkers on the ground and uses the home command, no death.
- home-protect-radius: the kill command is never used within this many blocks of the spot where you turned the module on.
- save-coordinates: every delivery is appended to kitbot-coordinates.txt in your .minecraft folder.

## Fixed teleport
Module "kit-bot-fixed-tp": set target-player, turn it on. The bot sends /tpa to that player, asks again until he accepts, then saves the arrival position to kitbot-coordinates.txt.

## Ranks
Settings group "Ranks". One line per rank: `name|max shulkers|cooldown seconds|priority|player1,player2|kits`
(kits optional, `*` = all). Example: `vip|10|0|1|Steve,Alex|pvp,build`. Higher priority is served first.
Turn on `require-rank` so only ranked players can order.

## Baritone
Turn on `use-baritone` (Baritone must be installed). The bot looks for kit containers/signs within `search-radius`
and walks to them. Use kit signs and `signed-containers-only` so it does not visit every chest. It walks back
to the spot where you turned the module on when idle.

## Discord
Paste a Discord webhook URL into `webhook-url`. The bot posts new orders, deliveries, stock problems and stops
to that channel. It cannot take orders from Discord. Keep the URL secret.

## Discord bot (orders and roles)
1. https://discord.com/developers/applications > New Application > Bot. Turn on MESSAGE CONTENT INTENT. Copy the token.
2. OAuth2 > URL Generator: scope `bot`, permissions View Channel, Read Message History, Send Messages. Open the link and add the bot to your server.
3. Discord > Settings > Advanced > Developer Mode. Right click the server, the channel and the roles > Copy ID.
4. In the module (Discord group) set bot-token, server-id, channel-id.
5. Rank lines get a 7th field with role IDs: `vip|10|0|1||*|ROLEID1,ROLEID2`.
6. In the channel: `!kit pvp 2 MinecraftName`. The bot checks the Discord role, applies the rank limits and queues the order.

## !discord
Set `invite-link` (Discord group). Anyone who whispers the bot `!discord` gets the link (once per 30 seconds per player).

## Linking Discord and Minecraft accounts
1. In game, whisper the bot `!link`. It answers with a code (valid 10 minutes).
2. In the Discord order channel write `!link CODE`.
3. Now the player's in game orders use the roles of the linked Discord account, and on Discord `!kit pvp 2` works without typing a name.
Remove it with `!unlink` (in game or on Discord). Links are stored in kitbot-links.json in your .minecraft folder.
`discord-only-orders`: in game orders are accepted only from linked players. `require-link`: Discord orders only for linked accounts.
