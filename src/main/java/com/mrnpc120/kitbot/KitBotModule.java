package com.mrnpc120.kitbot;

import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.game.ReceiveMessageEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.pathing.PathManagers;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.Utils;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.SignBlockEntity;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Kit Bot, made by MRNPC_120. */
public class KitBotModule extends Module {
    private enum State { IDLE, WALK, OPEN, TRANSFER, TELEPORT, WAIT_TARGET, DROP, WAIT_DEATH, RESPAWN, HOME }
    public enum ReturnMode { KILL, DROP_AND_HOME }

    private record Order(String player, LinkedHashMap<String, Integer> kits, int priority, String rank) {}
    private record Rank(String name, int max, int cooldown, int priority, Set<String> players, Set<String> kits, Set<String> roles) {}
    private record Link(String name, String discordId) {}
    private record Pending(String player, long expires) {}
    private record RoleEntry(long expires, Set<String> roles) {}

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgControl = settings.createGroup("Control");
    private final SettingGroup sgTiming = settings.createGroup("Timing");
    private final SettingGroup sgSafety = settings.createGroup("Safety");
    private final SettingGroup sgRanks = settings.createGroup("Ranks");
    private final SettingGroup sgBaritone = settings.createGroup("Baritone");
    private final SettingGroup sgDiscord = settings.createGroup("Discord");

    private final Setting<List<String>> kitNames = sgGeneral.add(new StringListSetting.Builder()
        .name("kits").description("Kit names. A shulker matches if its name contains the kit name.")
        .defaultValue("pvp", "build").build());
    private final Setting<Boolean> useSigns = sgGeneral.add(new BoolSetting.Builder()
        .name("use-signs").description("A sign next to a chest or barrel with a kit name on it marks that container as the source of that kit.")
        .defaultValue(true).build());
    private final Setting<Boolean> signedOnly = sgGeneral.add(new BoolSetting.Builder()
        .name("signed-containers-only").description("Only take shulkers from containers that have a kit sign next to them.")
        .defaultValue(false).visible(useSigns::get).build());
    private final Setting<Boolean> debug = sgGeneral.add(new BoolSetting.Builder()
        .name("debug").description("Prints in chat what the bot understood from every message that contains !kit.")
        .defaultValue(false).build());
    private final Setting<Integer> maxPerOrder = sgGeneral.add(new IntSetting.Builder()
        .name("max-shulkers-per-order").defaultValue(5).range(1, 36).sliderRange(1, 36).build());
    private final Setting<String> tpCommand = sgGeneral.add(new StringSetting.Builder()
        .name("tp-command").defaultValue("/tpa {player}").build());
    private final Setting<String> homeCommand = sgGeneral.add(new StringSetting.Builder()
        .name("home-command").defaultValue("/home stash").build());
    private final Setting<String> killCommand = sgGeneral.add(new StringSetting.Builder()
        .name("kill-command").defaultValue("/kill").build());
    private final Setting<ReturnMode> returnMode = sgGeneral.add(new EnumSetting.Builder<ReturnMode>()
        .name("return-mode").description("KILL: drop everything by dying, then respawn. DROP_AND_HOME: throw the shulkers on the ground and use the home command, no death.")
        .defaultValue(ReturnMode.KILL).build());
    private final Setting<Double> homeProtectRadius = sgGeneral.add(new DoubleSetting.Builder()
        .name("home-protect-radius").description("Never use the kill command within this many blocks of the spot where the module was turned on (your home). 0 = off.")
        .defaultValue(32).min(0).sliderRange(0, 200).build());
    private final Setting<Boolean> saveCoords = sgGeneral.add(new BoolSetting.Builder()
        .name("save-coordinates").description("Append every delivery (player, kits, dimension, x/y/z) to a text file.")
        .defaultValue(true).build());
    private final Setting<String> coordsFile = sgGeneral.add(new StringSetting.Builder()
        .name("coordinates-file").description("File name inside your .minecraft folder.")
        .defaultValue("kitbot-coordinates.txt").visible(saveCoords::get).build());
    private final Setting<Double> tpDistance = sgGeneral.add(new DoubleSetting.Builder()
        .name("teleport-distance-threshold").defaultValue(24).min(8).sliderRange(8, 100).build());
    private final Setting<Double> dropRange = sgGeneral.add(new DoubleSetting.Builder()
        .name("drop-range").description("The requester must be this close before the bot drops.")
        .defaultValue(6).min(1).sliderRange(1, 16).build());

    private final Setting<String> messageRegex = sgControl.add(new StringSetting.Builder()
        .name("whisper-regex").description("Group 1 = player, group 2 = message. Match it to your server.")
        .defaultValue("^(\\w{3,16}) whispers(?: to you)?: (.+)$").build());
    private final Setting<Boolean> fallbackDetection = sgControl.add(new BoolSetting.Builder()
        .name("fallback-detection").description("If the whisper-regex does not match, accept any chat line where an online player's name comes before !kit.")
        .defaultValue(true).build());
    private final Setting<String> replyCommand = sgControl.add(new StringSetting.Builder()
        .name("reply-command").defaultValue("/msg {player} {message}").build());
    private final Setting<Boolean> whitelistOnly = sgControl.add(new BoolSetting.Builder()
        .name("whitelist-only").defaultValue(false).build());
    private final Setting<List<String>> whitelist = sgControl.add(new StringListSetting.Builder()
        .name("whitelist").defaultValue().visible(whitelistOnly::get).build());
    private final Setting<Integer> cooldown = sgControl.add(new IntSetting.Builder()
        .name("cooldown-seconds").defaultValue(60).min(0).sliderRange(0, 600).build());

    private final Setting<Boolean> requireRank = sgRanks.add(new BoolSetting.Builder()
        .name("require-rank").description("Only players listed in a rank below can order. Everyone else is told they need a rank.")
        .defaultValue(false).build());
    private final Setting<List<String>> ranks = sgRanks.add(new StringListSetting.Builder()
        .name("ranks").description("One rank per line: name|max shulkers|cooldown seconds|priority|player1,player2|kits (or *)|discord role ids. Higher priority is served first. Example: vip|10|0|1|Steve,Alex|*|123456789012345678")
        .defaultValue().build());

    private final Setting<Boolean> useBaritone = sgBaritone.add(new BoolSetting.Builder()
        .name("use-baritone").description("Walk to containers that are farther away (needs Baritone installed with Meteor).")
        .defaultValue(false).build());
    private final Setting<Integer> searchRadius = sgBaritone.add(new IntSetting.Builder()
        .name("search-radius").description("How far to look for kit containers and signs.")
        .defaultValue(24).range(6, 64).sliderRange(6, 64).visible(useBaritone::get).build());
    private final Setting<Boolean> walkHome = sgBaritone.add(new BoolSetting.Builder()
        .name("walk-home-when-idle").description("When there is no order, walk back to the spot where the module was turned on.")
        .defaultValue(true).visible(useBaritone::get).build());

    private final Setting<String> discordUrl = sgDiscord.add(new StringSetting.Builder()
        .name("webhook-url").description("Discord webhook URL (Channel settings > Integrations > Webhooks). Empty = off. Keep it secret.")
        .defaultValue("").build());
    private final Setting<Boolean> discordCoords = sgDiscord.add(new BoolSetting.Builder()
        .name("send-coordinates").description("Include the delivery coordinates in the Discord message.")
        .defaultValue(false).build());

    private final Setting<Boolean> discordStatus = sgDiscord.add(new BoolSetting.Builder()
        .name("status-updates").description("Post every step of an order to Discord (collecting, teleporting, delivering, going home).")
        .defaultValue(true).build());
    private final Setting<Boolean> discordOnly = sgDiscord.add(new BoolSetting.Builder()
        .name("discord-only-orders").description("In game orders are only accepted from players who linked their Discord account (whisper !link). Others get the invite link.")
        .defaultValue(false).build());
    private final Setting<Boolean> requireLink = sgDiscord.add(new BoolSetting.Builder()
        .name("require-link").description("Discord orders only work for Discord accounts that linked a Minecraft account (!link).")
        .defaultValue(false).build());
    private final Setting<String> discordInvite = sgDiscord.add(new StringSetting.Builder()
        .name("invite-link").description("Sent to anyone who whispers the bot !discord. Empty = the bot does not answer !discord.")
        .defaultValue("").build());
    private final Setting<String> discordToken = sgDiscord.add(new StringSetting.Builder()
        .name("bot-token").description("Discord bot token. SECRET: stored in plain text in your Meteor config, never share it. Empty = bot off.")
        .defaultValue("").build());
    private final Setting<String> discordGuild = sgDiscord.add(new StringSetting.Builder()
        .name("server-id").description("Discord server (guild) ID, used to read the roles of the people who order.")
        .defaultValue("").build());
    private final Setting<String> discordChannel = sgDiscord.add(new StringSetting.Builder()
        .name("channel-id").description("ID of the channel where the bot reads orders like: !kit pvp 2 MinecraftName")
        .defaultValue("").build());
    private final Setting<Integer> discordPoll = sgDiscord.add(new IntSetting.Builder()
        .name("poll-seconds").description("How often the bot checks the channel for new orders.")
        .defaultValue(5).range(3, 60).sliderRange(3, 30).build());

    private final Setting<Integer> clickDelay = sgTiming.add(new IntSetting.Builder()
        .name("click-delay-ticks").defaultValue(4).range(1, 40).sliderRange(1, 40).build());
    private final Setting<Integer> commandDelay = sgTiming.add(new IntSetting.Builder()
        .name("command-delay-ticks").defaultValue(40).range(10, 200).sliderRange(10, 200).build());
    private final Setting<Integer> timeout = sgTiming.add(new IntSetting.Builder()
        .name("timeout-ticks").description("How long to wait for a teleport, chest or death.")
        .defaultValue(600).range(100, 2400).sliderRange(100, 2400).build());

    private final Setting<Double> minHealth = sgSafety.add(new DoubleSetting.Builder()
        .name("low-health-stop").description("Disables the bot at or below this health. 0 = off.")
        .defaultValue(8).min(0).sliderRange(0, 20).build());

    private final LinkedList<Order> queue = new LinkedList<>();
    private static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newHttpClient();
    private final Map<String, Long> lastOrder = new HashMap<>();
    private final Map<String, Long> lastInvite = new HashMap<>();
    private final Map<String, Link> links = new HashMap<>();
    private final Map<String, Pending> pending = new HashMap<>();
    private final Map<String, RoleEntry> roleCache = new ConcurrentHashMap<>();
    private final java.security.SecureRandom random = new java.security.SecureRandom();
    private final Deque<BlockPos> chests = new ArrayDeque<>();
    private final Map<BlockPos, String> signKit = new HashMap<>();
    private State state = State.IDLE;
    private Order order;
    private Map<String, Integer> needed;
    private boolean stashing;
    private int ticks, delay, taken, walkTries;
    private BlockPos standPos;
    private boolean walkAnnounced;
    private Vec3d startPos, homePos;
    private Object homeDimension;
    private Object startDimension;

    public KitBotModule() {
        super(KitBotAddon.CATEGORY, "kit-bot", "Delivers kit shulkers to players. Made by MRNPC_120.");
    }

    @Override
    public void onActivate() {
        if (mc.player != null && mc.world != null) {
            homePos = mc.player.getEntityPos();
            homeDimension = mc.world.getRegistryKey();
            info("Home position saved: %.0f %.0f %.0f", homePos.x, homePos.y, homePos.z);
        }
        info("Kit Bot is on. Listening for !kit. Whitelist-only: %s (%d names).", whitelistOnly.get() ? "ON" : "off", whitelist.get().size());
        if (whitelistOnly.get() && whitelist.get().isEmpty()) warning("Whitelist-only is ON and the whitelist is empty, so everyone is ignored!");
        for (String raw : ranks.get()) {
            if (parseRank(raw) == null) warning("Invalid rank line (ignored): %s", raw);
        }
        if (useBaritone.get() && PathManagers.get().getName().equalsIgnoreCase("none")) {
            warning("use-baritone is on, but Baritone was not found. Install Baritone, or turn use-baritone off.");
        }
        loadLinks();
        roleCache.clear();
        startDiscordBot();
        queue.clear();
        reset();
    }

    @Override
    public void onDeactivate() {
        stopPath();
        stopDiscordBot();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        queue.clear();
        reset();
    }

    private void reset() {
        state = State.IDLE;
        order = null;
        ticks = delay = 0;
    }

    private void setState(State next, int wait) {
        state = next;
        ticks = 0;
        delay = wait;
    }

    // Requests

    @EventHandler
    private void onMessage(ReceiveMessageEvent event) {
        if (mc.player == null) return;
        String line = event.getMessage().getString();
        String[] parsed = parse(line);
        if (debug.get() && (line.toLowerCase(Locale.ROOT).contains("!kit") || line.toLowerCase(Locale.ROOT).contains("!discord"))) {
            info("Chat line: %s | understood: %s", line, parsed == null ? "NOT understood" : parsed[0] + " -> " + parsed[1]);
        }
        if (parsed == null) return;

        String player = parsed[0];
        String[] args = parsed[1].trim().toLowerCase(Locale.ROOT).split("\\s+");
        if (player.equalsIgnoreCase(mc.player.getGameProfile().name())) return;
        if (args[0].equals("!link") || args[0].equals("!unlink")) {
            gameLink(player, args[0]);
            return;
        }
        if (args[0].equals("!discord")) {
            String link = discordInvite.get().trim();
            long now = System.currentTimeMillis();
            // Answer each player at most once every 30 seconds.
            if (!link.isEmpty() && now - lastInvite.getOrDefault(player.toLowerCase(Locale.ROOT), 0L) > 30_000L) {
                lastInvite.put(player.toLowerCase(Locale.ROOT), now);
                reply(player, "Join our Discord: " + link);
            }
            return;
        }
        if (!args[0].equals("!kit") && !args[0].equals("!kits")) return;
        if (whitelistOnly.get() && whitelist.get().stream().noneMatch(player::equalsIgnoreCase)) {
            if (debug.get()) info("Ignored %s: whitelist-only is on and they are not on the whitelist.", player);
            return;
        }

        if (args[0].equals("!kits") || args.length == 1) {
            reply(player, "Kits: " + String.join(", ", kitNames.get()) + " | Use: !kit <name> [amount]");
            return;
        }

        Link link = links.get(player.toLowerCase(Locale.ROOT));
        if (discordOnly.get() && link == null) {
            reply(player, "Link your Discord account to order: whisper me !link." + inviteSuffix());
            return;
        }
        if (link != null && poller != null) {
            // The rank comes from the roles of the linked Discord account.
            String name = player;
            String[] orderArgs = args;
            try {
                poller.execute(() -> {
                    Set<String> roles = null;
                    try {
                        roles = rolesOf(link.discordId());
                    } catch (Exception ignored) {}
                    Set<String> found = roles;
                    mc.execute(() -> handleOrder(name, orderArgs,
                        bestRank(found == null ? null : rankFromRoles(found), rankOf(name)), message -> reply(name, message)));
                });
                return;
            } catch (java.util.concurrent.RejectedExecutionException ignored) {}
        }
        handleOrder(player, args, rankOf(player), message -> reply(player,
            message.startsWith("Only ranked") ? message + " Whisper me !link to connect your Discord rank." + inviteSuffix() : message));
    }

    /** Shared by in-game whispers and Discord. args[0] is !kit, the rest are kit names and amounts. */
    private void handleOrder(String player, String[] args, Rank rank, Consumer<String> say) {
        if (requireRank.get() && rank == null) {
            say.accept("Only ranked players can order kits.");
            return;
        }
        int maxAllowed = rank != null ? rank.max() : maxPerOrder.get();
        int cooldownSeconds = rank != null ? rank.cooldown() : cooldown.get();

        LinkedHashMap<String, Integer> kits = new LinkedHashMap<>();
        int total = 0;
        for (int i = 1; i < args.length; i++) {
            String requested = args[i];
            String kit = kitNames.get().stream().filter(requested::equalsIgnoreCase).findFirst().orElse(null);
            if (kit == null) {
                say.accept("Unknown kit: " + requested);
                return;
            }
            if (rank != null && rank.kits() != null && !rank.kits().contains(kit.toLowerCase(Locale.ROOT))) {
                say.accept("Your rank cannot order the " + kit + " kit.");
                return;
            }
            int amount = 1;
            if (i + 1 < args.length && args[i + 1].matches("\\d{1,2}")) amount = Integer.parseInt(args[++i]);
            if (amount < 1) return;
            kits.merge(kit, amount, Integer::sum);
            total += amount;
        }
        if (total > maxAllowed) {
            say.accept("Maximum " + maxAllowed + " shulkers per order.");
            return;
        }
        if ((order != null && order.player.equalsIgnoreCase(player)) || queue.stream().anyMatch(o -> o.player.equalsIgnoreCase(player))) {
            say.accept("You already have an order.");
            return;
        }
        long wait = lastOrder.getOrDefault(player.toLowerCase(Locale.ROOT), 0L) + cooldownSeconds * 1000L - System.currentTimeMillis();
        if (wait > 0) {
            say.accept("Please wait " + (wait / 1000 + 1) + " seconds.");
            return;
        }
        Order placed = new Order(player, kits, rank != null ? rank.priority() : 0, rank != null ? rank.name() : "default");
        int position = enqueue(placed);
        say.accept("Order accepted. Position in queue: " + position);
        discord("[Kit Bot] Order from " + player + " (rank: " + placed.rank() + "): " + kits + " - queue position " + position);
    }

    /** Higher priority goes first; equal priority keeps the order of arrival. */
    private int enqueue(Order o) {
        int i = 0;
        for (Order q : queue) {
            if (q.priority() < o.priority()) break;
            i++;
        }
        queue.add(i, o);
        return i + 1;
    }

    private Rank rankOf(String player) {
        Rank best = null;
        for (String raw : ranks.get()) {
            Rank r = parseRank(raw);
            if (r != null && r.players().contains(player.toLowerCase(Locale.ROOT)) && (best == null || r.priority() > best.priority())) best = r;
        }
        return best;
    }

    /** name|max|cooldown|priority|player1,player2|kit1,kit2 (last field optional, * = all). */
    private Rank parseRank(String raw) {
        String[] f = raw.split("\\|", -1);
        if (f.length < 5) return null;
        try {
            Set<String> players = new HashSet<>();
            for (String n : f[4].split(",")) if (!n.isBlank()) players.add(n.trim().toLowerCase(Locale.ROOT));
            Set<String> kits = null;
            if (f.length > 5 && !f[5].isBlank() && !f[5].trim().equals("*")) {
                kits = new HashSet<>();
                for (String k : f[5].split(",")) if (!k.isBlank()) kits.add(k.trim().toLowerCase(Locale.ROOT));
            }
            Set<String> roles = new HashSet<>();
            if (f.length > 6) for (String id : f[6].split(",")) if (!id.isBlank()) roles.add(id.trim());
            return new Rank(f[0].trim(), Integer.parseInt(f[1].trim()), Integer.parseInt(f[2].trim()), Integer.parseInt(f[3].trim()), players, kits, roles);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // Discord bot: reads orders from one channel and checks the roles of the person who orders.

    private ScheduledExecutorService poller;
    private DiscordPresence presence;
    private volatile String lastMessageId;
    private boolean warnedIntent;

    private void startDiscordBot() {
        stopDiscordBot();
        String token = discordToken.get().trim();
        if (token.isEmpty()) return;
        if (!discordGuild.get().trim().matches("\\d{5,25}") || !discordChannel.get().trim().matches("\\d{5,25}")) {
            warning("Discord bot: server-id and channel-id must be numbers (Discord > Settings > Advanced > Developer Mode, then right click > Copy ID).");
            return;
        }
        lastMessageId = null;
        warnedIntent = false;
        poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kit-bot-discord");
            t.setDaemon(true);
            return t;
        });
        poller.scheduleWithFixedDelay(this::pollDiscord, 2, discordPoll.get(), TimeUnit.SECONDS);
        presence = new DiscordPresence(token, HTTP, message -> mc.execute(() -> error(message)));
        presence.start();
        info("Discord bot is listening in channel %s.", discordChannel.get().trim());
    }

    private void stopDiscordBot() {
        if (presence != null) {
            presence.stop();
            presence = null;
        }
        if (poller != null) {
            poller.shutdownNow();
            poller = null;
        }
    }

    private JsonElement discordApi(String method, String path, String json) throws Exception {
        var builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create("https://discord.com/api/v10" + path))
            .header("Authorization", "Bot " + discordToken.get().trim())
            .header("User-Agent", "DiscordBot (https://github.com/bmate7214-a11y/no-time-for-sleep-kit-bot, 1.0)")
            .header("Content-Type", "application/json")
            .timeout(java.time.Duration.ofSeconds(10));
        var request = method.equals("POST")
            ? builder.POST(java.net.http.HttpRequest.BodyPublishers.ofString(json)).build()
            : builder.GET().build();
        var response = HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) throw new IOException("Discord HTTP " + response.statusCode());
        return JsonParser.parseString(response.body());
    }

    private void pollDiscord() {
        try {
            String channel = discordChannel.get().trim();
            String query = lastMessageId == null ? "?limit=1" : "?limit=20&after=" + lastMessageId;
            JsonArray array = discordApi("GET", "/channels/" + channel + "/messages" + query, null).getAsJsonArray();
            if (array.isEmpty()) {
                if (lastMessageId == null) lastMessageId = "0";
                return;
            }
            List<JsonObject> messages = new ArrayList<>();
            for (JsonElement e : array) messages.add(e.getAsJsonObject());
            messages.sort(Comparator.comparingLong(m -> Long.parseLong(m.get("id").getAsString())));
            boolean first = lastMessageId == null;
            lastMessageId = messages.get(messages.size() - 1).get("id").getAsString();
            if (first) return; // old messages are never treated as orders
            for (JsonObject m : messages) handleDiscordMessage(m);
        } catch (Exception e) {
            if (String.valueOf(e.getMessage()).contains("HTTP 401") || String.valueOf(e.getMessage()).contains("HTTP 403")) {
                mc.execute(() -> error("Discord rejected the bot (%s). Check bot-token, channel-id and the bot's permissions. Discord bot stopped.", e.getMessage()));
                stopDiscordBot();
            } else {
                KitBotAddon.LOG.warn("Discord poll failed: {}", e.getMessage());
            }
        }
    }

    private void handleDiscordMessage(JsonObject m) throws Exception {
        JsonObject author = m.getAsJsonObject("author");
        if (author.has("bot") && author.get("bot").getAsBoolean()) return;
        String content = m.get("content").getAsString().trim();
        if (content.isEmpty()) {
            if (!warnedIntent) {
                warnedIntent = true;
                mc.execute(() -> warning("Discord messages arrive empty. Turn on MESSAGE CONTENT INTENT for the bot in the Discord Developer Portal."));
            }
            return;
        }
        String[] args = content.split("\\s+");
        String authorId = author.get("id").getAsString();
        String command = args[0].toLowerCase(Locale.ROOT);
        if (command.equals("!link") || command.equals("!unlink")) {
            mc.execute(() -> discordLink(args, authorId));
            return;
        }
        if (!command.equals("!kit") && !command.equals("!kits")) return;

        Set<String> roles = new HashSet<>();
        if (command.equals("!kit")) {
            try {
                JsonObject member = discordApi("GET", "/guilds/" + discordGuild.get().trim() + "/members/" + author.get("id").getAsString(), null).getAsJsonObject();
                for (JsonElement e : member.getAsJsonArray("roles")) roles.add(e.getAsString());
            } catch (IOException e) {
                botSay("I could not read your Discord roles, so I cannot take the order.");
                return;
            }
        }
        mc.execute(() -> discordOrder(args, roles, authorId));
    }

    /** Runs on the game thread. Format: !kit <kit> [amount] ... [MinecraftName] (the name can be left out if you linked one account). */
    private void discordOrder(String[] args, Set<String> roles, String authorId) {
        if (mc.player == null || mc.world == null || !isActive()) return;
        if (args[0].equalsIgnoreCase("!kits")) {
            botSay("Kits: " + String.join(", ", kitNames.get()) + " | Use: !kit <kit> [amount] [MinecraftName]");
            return;
        }
        String usage = "Use: !kit <kit> [amount] [MinecraftName], for example: !kit " + (kitNames.get().isEmpty() ? "pvp" : kitNames.get().get(0)) + " 2 Steve";
        List<String> mine = new ArrayList<>();
        for (Link l : links.values()) if (l.discordId().equals(authorId)) mine.add(l.name());
        if (requireLink.get() && mine.isEmpty()) {
            botSay("Link your Minecraft account first: whisper the bot !link in game, then write !link CODE here.");
            return;
        }

        String last = args[args.length - 1];
        boolean lastIsKitWord = last.matches("\\d{1,2}") || kitNames.get().stream().anyMatch(last::equalsIgnoreCase);
        String player;
        int end = args.length;
        if (args.length >= 2 && !lastIsKitWord) {
            player = last;
            end = args.length - 1;
            if (!player.matches("\\w{3,16}")) {
                botSay(usage);
                return;
            }
            if (!mine.isEmpty() && mine.stream().noneMatch(player::equalsIgnoreCase)) {
                botSay("You can only order for your own linked account: " + String.join(", ", mine));
                return;
            }
        } else if (mine.size() == 1) {
            player = mine.get(0);
        } else {
            botSay(mine.isEmpty() ? usage : "You have several linked accounts, add the name at the end.");
            return;
        }
        if (end < 2) {
            botSay(usage);
            return;
        }
        String[] orderArgs = new String[end];
        for (int i = 0; i < end; i++) orderArgs[i] = args[i].toLowerCase(Locale.ROOT);
        handleOrder(player, orderArgs, bestRank(rankFromRoles(roles), rankOf(player)), this::botSay);
    }

    private Rank bestRank(Rank a, Rank b) {
        if (a == null) return b;
        if (b == null) return a;
        return b.priority() > a.priority() ? b : a;
    }

    private Set<String> rolesOf(String discordId) throws Exception {
        RoleEntry cached = roleCache.get(discordId);
        if (cached != null && cached.expires() > System.currentTimeMillis()) return cached.roles();
        JsonObject member = discordApi("GET", "/guilds/" + discordGuild.get().trim() + "/members/" + discordId, null).getAsJsonObject();
        Set<String> roles = new HashSet<>();
        for (JsonElement e : member.getAsJsonArray("roles")) roles.add(e.getAsString());
        roleCache.put(discordId, new RoleEntry(System.currentTimeMillis() + 60_000L, roles));
        return roles;
    }

    // Linking a Minecraft account to a Discord account with a one time code.

    private void gameLink(String player, String command) {
        String key = player.toLowerCase(Locale.ROOT);
        if (command.equals("!unlink")) {
            reply(player, links.remove(key) != null ? "Your Discord link was removed." : "You are not linked.");
            saveLinks();
            return;
        }
        if (poller == null) {
            reply(player, "Discord linking is not set up on this bot.");
            return;
        }
        if (links.containsKey(key)) {
            reply(player, "You are already linked. Whisper me !unlink first if you want to change it.");
            return;
        }
        long now = System.currentTimeMillis();
        pending.values().removeIf(p -> p.expires() < now || p.player().equalsIgnoreCase(player));
        if (pending.size() > 200) return;
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 6; i++) code.append(alphabet.charAt(random.nextInt(alphabet.length())));
        pending.put(code.toString(), new Pending(player, now + 600_000L));
        reply(player, "Your link code is " + code + ". Write !link " + code + " in the Discord order channel within 10 minutes. Do not share it.");
    }

    private void discordLink(String[] args, String authorId) {
        if (args[0].equalsIgnoreCase("!unlink")) {
            int before = links.size();
            links.values().removeIf(l -> l.discordId().equals(authorId));
            saveLinks();
            botSay(links.size() < before ? "Your Minecraft account(s) were unlinked." : "You have no linked Minecraft account.");
            return;
        }
        if (args.length < 2) {
            botSay("Use: !link CODE. You get the code by whispering the bot !link in game.");
            return;
        }
        Pending p = pending.remove(args[1].toUpperCase(Locale.ROOT));
        if (p == null || p.expires() < System.currentTimeMillis()) {
            botSay("That code is invalid or expired. Whisper the bot !link in game to get a new one.");
            return;
        }
        links.put(p.player().toLowerCase(Locale.ROOT), new Link(p.player(), authorId));
        saveLinks();
        botSay("Linked. The Minecraft account " + p.player() + " is now connected to your Discord account.");
        reply(p.player(), "Your Minecraft account is now linked to your Discord account.");
    }

    private java.nio.file.Path linksPath() {
        return mc.runDirectory.toPath().resolve("kitbot-links.json");
    }

    private void loadLinks() {
        links.clear();
        pending.clear();
        try {
            java.nio.file.Path path = linksPath();
            if (!java.nio.file.Files.exists(path)) return;
            JsonObject o = JsonParser.parseString(java.nio.file.Files.readString(path)).getAsJsonObject();
            for (var e : o.entrySet()) {
                JsonObject v = e.getValue().getAsJsonObject();
                links.put(e.getKey(), new Link(v.get("name").getAsString(), v.get("discord").getAsString()));
            }
        } catch (Exception e) {
            warning("Could not read kitbot-links.json: %s", e.getMessage());
        }
    }

    private void saveLinks() {
        try {
            JsonObject o = new JsonObject();
            for (var e : links.entrySet()) {
                JsonObject v = new JsonObject();
                v.addProperty("name", e.getValue().name());
                v.addProperty("discord", e.getValue().discordId());
                o.add(e.getKey(), v);
            }
            java.nio.file.Files.writeString(linksPath(), o.toString());
        } catch (Exception e) {
            error("Could not save kitbot-links.json: " + e.getMessage());
        }
    }

    private Rank rankFromRoles(Set<String> roles) {
        Rank best = null;
        for (String raw : ranks.get()) {
            Rank r = parseRank(raw);
            if (r == null || r.roles().stream().noneMatch(roles::contains)) continue;
            if (best == null || r.priority() > best.priority()) best = r;
        }
        return best;
    }

    private void botSay(String message) {
        var pool = poller;
        if (pool == null) return;
        try {
            JsonObject body = new JsonObject();
            body.addProperty("content", message.length() > 1800 ? message.substring(0, 1800) : message);
            JsonObject allowed = new JsonObject();
            allowed.add("parse", new JsonArray()); // never ping anyone
            body.add("allowed_mentions", allowed);
            String channel = discordChannel.get().trim();
            pool.execute(() -> {
                try {
                    discordApi("POST", "/channels/" + channel + "/messages", body.toString());
                } catch (Exception e) {
                    KitBotAddon.LOG.warn("Discord message failed: {}", e.getMessage());
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }

    private String inviteSuffix() {
        String link = discordInvite.get().trim();
        return link.isEmpty() ? "" : " Join our Discord: " + link;
    }

    /** " at x y z (dimension)" when send-coordinates is on, otherwise empty. */
    private String coordsText() {
        if (!discordCoords.get() || mc.player == null || mc.world == null) return "";
        var at = mc.player.getEntityPos();
        return String.format(Locale.ROOT, " at %.0f %.0f %.0f (%s)", at.x, at.y, at.z, mc.world.getRegistryKey().getValue());
    }

    private void status(String message) {
        if (discordStatus.get()) discord("[Kit Bot] " + message);
    }

    private void discord(String message) {
        String url = discordUrl.get().trim();
        if (url.isEmpty()) {
            botSay(message);
            return;
        }
        // Only real Discord webhooks are allowed, so the URL setting cannot be used to send data elsewhere.
        if (!url.startsWith("https://discord.com/api/webhooks/") && !url.startsWith("https://discordapp.com/api/webhooks/")) return;
        try {
            var body = new com.google.gson.JsonObject();
            body.addProperty("username", "Kit Bot");
            body.addProperty("content", message.length() > 1800 ? message.substring(0, 1800) : message);
            var allowed = new com.google.gson.JsonObject();
            allowed.add("parse", new com.google.gson.JsonArray()); // never ping anyone
            body.add("allowed_mentions", allowed);
            var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body.toString())).build();
            HTTP.sendAsync(request, java.net.http.HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            KitBotAddon.LOG.warn("Discord webhook failed: {}", e.getMessage());
        }
    }

    private final Deque<String> recentReplies = new ArrayDeque<>();

    /** Returns {player, message} or null. */
    private String[] parse(String line) {
        // Never react to the echo of our own replies.
        for (String r : recentReplies) if (line.contains(r)) return null;
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.startsWith("you whisper") || lower.startsWith("to ")) return null;

        try {
            Matcher m = Pattern.compile(messageRegex.get()).matcher(line);
            if (m.find() && m.groupCount() >= 2) return new String[]{m.group(1), m.group(2)};
        } catch (java.util.regex.PatternSyntaxException ignored) {}

        int kitAt = lower.indexOf("!kit");
        int discordAt = lower.indexOf("!discord");
        int at = kitAt < 0 ? discordAt : discordAt < 0 ? kitAt : Math.min(kitAt, discordAt);
        if (!fallbackDetection.get() || at < 0 || mc.getNetworkHandler() == null) return null;
        String before = line.substring(0, at);
        String best = null;
        int bestPos = Integer.MAX_VALUE;
        for (PlayerListEntry e : mc.getNetworkHandler().getPlayerList()) {
            String name = e.getProfile().name();
            Matcher w = Pattern.compile("(?<!\\w)" + Pattern.quote(name) + "(?!\\w)").matcher(before);
            if (w.find() && w.start() < bestPos) {
                best = name;
                bestPos = w.start();
            }
        }
        return best == null ? null : new String[]{best, line.substring(at)};
    }

    private void reply(String player, String message) {
        recentReplies.add(message);
        while (recentReplies.size() > 20) recentReplies.poll();
        ChatUtils.sendPlayerMsg(replyCommand.get().replace("{player}", player).replace("{message}", message));
    }

    // Main loop

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.world == null || mc.interactionManager == null) return;

        if (mc.player.isDead()) {
            if (state != State.WAIT_DEATH && state != State.RESPAWN) reset();
            if (state == State.WAIT_DEATH) setState(State.RESPAWN, commandDelay.get());
            else if (delay-- <= 0) {
                mc.player.requestRespawn();
                delay = commandDelay.get();
            }
            return;
        }

        if (minHealth.get() > 0 && mc.player.getHealth() <= minHealth.get()) {
            error("Low health, stopping.");
            discord("[Kit Bot] Stopped: low health.");
            disable();
            return;
        }

        ticks++;
        if (delay > 0) {
            delay--;
            return;
        }

        switch (state) {
            case IDLE -> startNext();
            case WALK -> walk();
            case OPEN -> openChest();
            case TRANSFER -> transfer();
            case TELEPORT -> checkTeleport();
            case WAIT_TARGET -> checkTarget();
            case DROP -> dropShulkers();
            case WAIT_DEATH -> {
                // Another auto-respawn may have handled the death already.
                if (!hasShulker()) setState(State.RESPAWN, commandDelay.get());
                else if (ticks > timeout.get()) {
                    error("Kill command did not work, stopping.");
                    disable();
                }
            }
            case RESPAWN -> {
                status("Going home.");
                ChatUtils.sendPlayerMsg(homeCommand.get());
                setState(State.HOME, commandDelay.get() * 3);
            }
            case HOME -> {
                status("Back home. Ready for the next order.");
                reset();
            }
        }
    }

    private void startNext() {
        order = queue.poll();
        if (order == null) {
            returnHome();
            return;
        }
        stopPath();
        walkAnnounced = false;
        status("Starting the order for " + order.player + ": " + order.kits() + " (rank: " + order.rank() + "). Collecting the shulkers.");
        needed = new LinkedHashMap<>(order.kits);
        taken = 0;
        // Anything left from a failed order goes back first, so it is never given to someone else.
        stashing = hasShulker();
        scanChests();
        setState(State.OPEN, 0);
    }

    private void returnHome() {
        if (!useBaritone.get() || !walkHome.get() || homePos == null || mc.world.getRegistryKey() != homeDimension) return;
        if (ticks % 100 != 0 || PathManagers.get().isPathing()) return;
        if (mc.player.getEntityPos().distanceTo(homePos) > 4) PathManagers.get().moveTo(BlockPos.ofFloored(homePos));
    }

    private void stopPath() {
        if (useBaritone.get() && PathManagers.get().isPathing()) PathManagers.get().stop();
    }

    private boolean hasShulker() {
        for (int i = 0; i < 36; i++) {
            if (Utils.isShulker(mc.player.getInventory().getStack(i).getItem())) return true;
        }
        return Utils.isShulker(mc.player.getOffHandStack().getItem());
    }

    private boolean isContainer(BlockPos pos) {
        var block = mc.world.getBlockState(pos);
        return block.isOf(Blocks.CHEST) || block.isOf(Blocks.TRAPPED_CHEST) || block.isOf(Blocks.BARREL);
    }

    /** Returns the kit named on a sign, or null. Reads both sides, all four lines. */
    private String kitOnSign(SignBlockEntity sign) {
        for (boolean front : new boolean[]{true, false}) {
            var text = front ? sign.getFrontText() : sign.getBackText();
            for (int i = 0; i < 4; i++) {
                String line = text.getMessage(i, false).getString().trim().toLowerCase(Locale.ROOT);
                if (line.isEmpty()) continue;
                for (String kit : kitNames.get()) {
                    if (line.equals(kit.toLowerCase(Locale.ROOT))) return kit;
                }
            }
        }
        return null;
    }

    private void scanChests() {
        chests.clear();
        signKit.clear();
        BlockPos center = mc.player.getBlockPos();
        boolean far = useBaritone.get();
        int r = far ? searchRadius.get() : 5;
        int ry = far ? Math.max(4, r / 2) : 4;

        if (useSigns.get()) {
            for (BlockPos pos : BlockPos.iterate(center.add(-r - 2, -ry - 2, -r - 2), center.add(r + 2, ry + 3, r + 2))) {
                BlockEntity be = mc.world.getBlockEntity(pos);
                if (!(be instanceof SignBlockEntity sign)) continue;
                String kit = kitOnSign(sign);
                if (kit == null) continue;
                for (Direction d : Direction.values()) {
                    BlockPos next = pos.offset(d);
                    if (isContainer(next)) signKit.put(next.toImmutable(), kit);
                }
            }
        }

        List<BlockPos> found = new ArrayList<>();
        for (BlockPos pos : BlockPos.iterate(center.add(-r, -ry, -r), center.add(r, ry + 1, r))) {
            if (!isContainer(pos)) continue;
            if (!far && mc.player.getEyePos().distanceTo(Vec3d.ofCenter(pos)) > 4.5) continue;
            if (!stashing && useSigns.get()) {
                String kit = signKit.get(pos);
                if (kit == null && signedOnly.get()) continue;
                // A container signed for a kit that is not part of this order is skipped.
                if (kit != null && needed.getOrDefault(kit, 0) <= 0) continue;
            }
            found.add(pos.toImmutable());
        }
        found.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(center)));
        chests.addAll(found);
    }

    // Walking to far containers with Baritone

    private BlockPos standNear(BlockPos chest) {
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        BlockPos here = mc.player.getBlockPos();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos p = chest.add(dx, dy, dz);
                    if (!mc.world.getBlockState(p).isAir() || !mc.world.getBlockState(p.up()).isAir() || mc.world.getBlockState(p.down()).isAir()) continue;
                    if (new Vec3d(p.getX() + 0.5, p.getY() + 1.62, p.getZ() + 0.5).distanceTo(Vec3d.ofCenter(chest)) > 4.0) continue;
                    double d = p.getSquaredDistance(here);
                    if (d < bestDistance) {
                        bestDistance = d;
                        best = p.toImmutable();
                    }
                }
            }
        }
        return best != null ? best : chest.up();
    }

    private void walk() {
        BlockPos pos = chests.peek();
        if (pos == null) {
            stopPath();
            finishCollecting();
            return;
        }
        if (mc.player.getEyePos().distanceTo(Vec3d.ofCenter(pos)) <= 4.0) {
            stopPath();
            setState(State.OPEN, clickDelay.get());
            return;
        }
        boolean giveUp = ticks > timeout.get() * 2;
        if (!giveUp && !PathManagers.get().isPathing() && ticks > 40) {
            if (++walkTries > 2) giveUp = true;
            else {
                PathManagers.get().moveTo(standPos);
                ticks = 0;
            }
        }
        if (giveUp) {
            stopPath();
            warning("Could not reach the container at %d %d %d, skipping it.", pos.getX(), pos.getY(), pos.getZ());
            chests.poll();
            setState(State.OPEN, 0);
        }
    }

    private void openChest() {
        BlockPos pos = chests.peek();
        if (pos == null) {
            finishCollecting();
            return;
        }
        if (useBaritone.get() && mc.player.getEyePos().distanceTo(Vec3d.ofCenter(pos)) > 4.5) {
            if (!walkAnnounced) {
                walkAnnounced = true;
                status("Walking to a kit container.");
            }
            walkTries = 0;
            standPos = standNear(pos);
            PathManagers.get().moveTo(standPos);
            setState(State.WALK, 20);
            return;
        }
        if (mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
        mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false));
        setState(State.TRANSFER, clickDelay.get() + 6);
    }

    private void transfer() {
        if (!(mc.player.currentScreenHandler instanceof GenericContainerScreenHandler menu)) {
            if (ticks > 60) nextChest();
            return;
        }
        int size = menu.getRows() * 9;
        int from = stashing ? size : 0;
        int to = stashing ? menu.slots.size() : size;

        for (int i = from; i < to && ticks < timeout.get(); i++) {
            ItemStack stack = menu.slots.get(i).getStack();
            if (stack.isEmpty() || !Utils.isShulker(stack.getItem())) continue;

            String kit = null;
            if (!stashing) {
                BlockPos current = chests.peek();
                String signed = useSigns.get() && current != null ? signKit.get(current) : null;
                if (signed != null) {
                    // Signed container: every shulker in it is that kit.
                    if (needed.getOrDefault(signed, 0) <= 0) continue;
                    kit = signed;
                } else {
                String name = stack.getName().getString().toLowerCase(Locale.ROOT);
                for (var entry : needed.entrySet()) {
                    if (entry.getValue() > 0 && name.contains(entry.getKey().toLowerCase(Locale.ROOT))) {
                        kit = entry.getKey();
                        break;
                    }
                }
                }
                if (kit == null) continue;
                needed.merge(kit, -1, Integer::sum);
                taken++;
            } else if (menu.slots.subList(0, size).stream().allMatch(s -> s.hasStack())) {
                break; // chest is full
            }

            mc.interactionManager.clickSlot(menu.syncId, i, 0, SlotActionType.QUICK_MOVE, mc.player);
            delay = clickDelay.get();
            return; // one click at a time
        }
        nextChest();
    }

    private void nextChest() {
        if (mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
        chests.poll();
        boolean done = stashing ? !hasShulker() : needed.values().stream().allMatch(n -> n <= 0);
        if (done) finishCollecting();
        else setState(State.OPEN, clickDelay.get());
    }

    private void finishCollecting() {
        if (stashing) {
            if (hasShulker()) {
                error("No room to put old shulkers back, stopping.");
                disable();
                return;
            }
            stashing = false;
            scanChests();
            setState(State.OPEN, clickDelay.get());
            return;
        }
        if (taken == 0 || !hasShulker()) {
            reply(order.player, "Sorry, that kit is out of stock.");
            discord("[Kit Bot] Out of stock for " + order.player + ": " + order.kits());
            reset();
            return;
        }
        int missing = needed.values().stream().mapToInt(n -> Math.max(n, 0)).sum();
        reply(order.player, (missing > 0 ? missing + " shulker(s) out of stock. " : "") + "Accept my teleport request.");
        startPos = mc.player.getEntityPos();
        startDimension = mc.world.getRegistryKey();
        ChatUtils.sendPlayerMsg(tpCommand.get().replace("{player}", order.player));
        status("Collected " + taken + " shulker(s). Sent a teleport request to " + order.player + " and waiting for them to accept.");
        setState(State.TELEPORT, commandDelay.get());
    }

    private void checkTeleport() {
        boolean moved = mc.world.getRegistryKey() != startDimension || mc.player.getEntityPos().distanceTo(startPos) > tpDistance.get();
        if (moved) {
            status("Teleported" + coordsText() + ". Waiting for " + order.player + " to come close.");
            setState(State.WAIT_TARGET, commandDelay.get());
        }
        else if (ticks > timeout.get()) {
            reply(order.player, "Teleport timed out, order cancelled.");
            discord("[Kit Bot] Teleport timed out for " + order.player + ", order cancelled.");
            reset();
        }
    }

    private void dropShulkers() {
        if (mc.player.currentScreenHandler != mc.player.playerScreenHandler) mc.player.closeHandledScreen();
        for (int i = 9; i <= 45; i++) {
            ItemStack stack = mc.player.playerScreenHandler.getSlot(i).getStack();
            if (!stack.isEmpty() && Utils.isShulker(stack.getItem())) {
                mc.interactionManager.clickSlot(0, i, 1, SlotActionType.THROW, mc.player);
                delay = clickDelay.get();
                return;
            }
        }
        // Everything dropped: go home.
        setState(State.RESPAWN, commandDelay.get());
    }

    private void saveCoordinates() {
        if (!saveCoords.get()) return;
        try {
            var pos = mc.player.getEntityPos();
            String server = mc.getCurrentServerEntry() != null ? mc.getCurrentServerEntry().address : "singleplayer";
            String line = String.format(Locale.ROOT, "%s | server=%s | player=%s | kits=%s | dimension=%s | x=%.1f y=%.1f z=%.1f%n",
                java.time.LocalDateTime.now().withNano(0), server, order.player, order.kits,
                mc.world.getRegistryKey().getValue(), pos.x, pos.y, pos.z);
            java.nio.file.Files.writeString(mc.runDirectory.toPath().resolve(coordsFile.get()), line,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            info("Saved delivery position: %.0f %.0f %.0f", pos.x, pos.y, pos.z);
        } catch (Exception e) {
            error("Could not save coordinates: " + e.getMessage());
        }
    }

    private void checkTarget() {
        for (PlayerEntity p : mc.world.getPlayers()) {
            if (p.getGameProfile().name().equalsIgnoreCase(order.player) && p.distanceTo(mc.player) <= dropRange.get()) {
                lastOrder.put(order.player.toLowerCase(Locale.ROOT), System.currentTimeMillis());
                saveCoordinates();
                var at = mc.player.getEntityPos();
                discord("[Kit Bot] Delivered to " + order.player + ": " + order.kits()
                    + (discordCoords.get() ? String.format(Locale.ROOT, " at %.0f %.0f %.0f (%s)", at.x, at.y, at.z, mc.world.getRegistryKey().getValue()) : ""));
                boolean nearHome = homePos != null && homeProtectRadius.get() > 0 && mc.world.getRegistryKey() == homeDimension
                    && mc.player.getEntityPos().distanceTo(homePos) <= homeProtectRadius.get();
                if (returnMode.get() == ReturnMode.KILL && !nearHome) {
                    status("Delivering to " + order.player + ": dropping the kits (the bot dies and respawns).");
                    ChatUtils.sendPlayerMsg(killCommand.get());
                    setState(State.WAIT_DEATH, 0);
                } else {
                    status("Delivering to " + order.player + ": throwing the shulkers on the ground.");
                    setState(State.DROP, 0);
                }
                return;
            }
        }
        if (ticks > timeout.get()) {
            // Not near the requester: go home without dropping anything.
            status(order.player + " did not come close in time" + coordsText() + ". Going home with the kits.");
            ChatUtils.sendPlayerMsg(homeCommand.get());
            setState(State.HOME, commandDelay.get() * 3);
        }
    }
}
