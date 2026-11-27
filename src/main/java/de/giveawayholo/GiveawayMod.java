package de.giveawayholo;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.mojang.brigadier.Command;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;

/**
 * Serverseitige Mod: Das Hologramm ist ein normales text_display,
 * deshalb sehen es alle Spieler. Der Bot schickt per HTTP den Stand.
 * Alle Felder werden nur im Server-Thread angefasst.
 */
public class GiveawayMod implements ModInitializer {
    private static final String TAG = "giveawayholo";
    private static final int MAX_NAMES = 20;
    private static final int SPIN_TICKS = 140;

    private final List<String> names = new ArrayList<>();
    private String winner = null;
    private boolean active = false;
    private long lastSpinId = 0;
    private int spinTick = -1;
    private int nextSwitch = 0;
    private int spinIndex = 0;

    private HttpServer http;
    private Properties config;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::startHttp);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (http != null) http.stop(0);
        });
        ServerTickEvents.END_SERVER_TICK.register(this::tick);

        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) ->
            dispatcher.register(Commands.literal("twitchgiveaway")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .executes(c -> place(c.getSource()))
                .then(Commands.literal("off").executes(c -> {
                    run(c.getSource().getServer(), "kill @e[type=minecraft:text_display,tag=" + TAG + "]");
                    return Command.SINGLE_SUCCESS;
                }))));
    }

    /** Stellt das Hologramm 4 Bloecke vor den Spieler. Das Chunk muss geladen sein. */
    private int place(CommandSourceStack source) {
        MinecraftServer server = source.getServer();
        double yaw = Math.toRadians(source.getRotation().y);
        double x = source.getPosition().x - Math.sin(yaw) * 4;
        double y = source.getPosition().y + 1;
        double z = source.getPosition().z + Math.cos(yaw) * 4;
        String dim = source.getLevel().dimension().identifier().toString();

        run(server, "kill @e[type=minecraft:text_display,tag=" + TAG + "]");
        run(server, String.format(Locale.ROOT,
            "execute in %s run summon minecraft:text_display %.2f %.2f %.2f "
                + "{Tags:[\"%s\"],billboard:\"vertical\",line_width:300}",
            dim, x, y, z, TAG));
        update(server);
        source.sendSuccess(() -> Component.literal("Giveaway-Hologramm aufgestellt."), false);
        return Command.SINGLE_SUCCESS;
    }

    private void tick(MinecraftServer server) {
        if (spinTick < 0) return;
        spinTick++;
        if (spinTick >= SPIN_TICKS) {
            spinTick = -1;
            update(server);
            run(server, "title @a title " + quote("🎉 " + winner + " 🎉"));
        } else if (spinTick >= nextSwitch) {
            // wird langsamer, je naeher das Ende kommt
            nextSwitch = spinTick + 2 + spinTick / 15;
            spinIndex++;
            update(server);
        }
    }

    private void update(MinecraftServer server) {
        StringBuilder t = new StringBuilder("★ TWITCH GIVEAWAY ★\n\n");
        if (spinTick >= 0 && !names.isEmpty()) {
            t.append("Das Glücksrad dreht sich...\n\n▶ ")
             .append(names.get(spinIndex % names.size())).append(" ◀");
        } else if (winner != null) {
            t.append("GEWINNER\n\n🎉 ").append(winner).append(" 🎉");
        } else if (!active) {
            t.append("Gerade läuft kein Giveaway");
        } else {
            t.append("Dabei: ").append(names.size()).append('\n');
            // nur die neuesten Namen zeigen, damit das Hologramm nicht zu hoch wird
            int from = Math.max(0, names.size() - MAX_NAMES);
            for (int i = from; i < names.size(); i++) t.append('\n').append(names.get(i));
            if (from > 0) t.append("\n... und ").append(from).append(" weitere");
        }
        // bei nicht geladenem Chunk findet der Selektor nichts; tick/naechstes Update holt es nach
        run(server, "execute as @e[type=minecraft:text_display,tag=" + TAG + "] run data merge entity @s {text:"
            + quote(t.toString()) + "}");
    }

    /** String als SNBT-Zeichenkette. */
    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static void run(MinecraftServer server, String command) {
        server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withSuppressedOutput(), command);
    }

    // ---------- Schnittstelle fuer den Bot ----------

    private void startHttp(MinecraftServer server) {
        try {
            Path file = FabricLoader.getInstance().getConfigDir().resolve("giveawayholo.properties");
            config = new Properties();
            if (Files.exists(file)) {
                try (var in = Files.newInputStream(file)) { config.load(in); }
            } else {
                config.setProperty("port", "8765");
                config.setProperty("token", UUID.randomUUID().toString().replace("-", ""));
                try (var out = Files.newOutputStream(file)) { config.store(out, "Giveaway Hologramm"); }
            }
            int port = Integer.parseInt(config.getProperty("port", "8765").trim());
            http = HttpServer.create(new InetSocketAddress(port), 0);
            http.createContext("/giveaway", ex -> handle(server, ex));
            http.start();
            System.out.println("[giveawayholo] lauscht auf Port " + port);
        } catch (IOException | NumberFormatException e) {
            System.err.println("[giveawayholo] HTTP-Start fehlgeschlagen: " + e);
        }
    }

    private void handle(MinecraftServer server, HttpExchange ex) throws IOException {
        try (ex) {
            String token = config.getProperty("token", "");
            String sent = ex.getRequestHeaders().getFirst("X-Token");
            if (token.isEmpty() || sent == null || !MessageDigest.isEqual(
                    token.getBytes(StandardCharsets.UTF_8), sent.getBytes(StandardCharsets.UTF_8))) {
                ex.sendResponseHeaders(401, -1);
                return;
            }
            if (!ex.getRequestMethod().equals("POST")) {
                ex.sendResponseHeaders(405, -1);
                return;
            }
            JsonObject json;
            List<String> list = new ArrayList<>();
            boolean isActive;
            String win = null;
            long id = 0;
            try {
                String body = new String(ex.getRequestBody().readNBytes(200_000), StandardCharsets.UTF_8);
                json = new Gson().fromJson(body, JsonObject.class);
                isActive = json.get("active").getAsBoolean();
                if (json.has("spinId")) id = json.get("spinId").getAsLong();
                if (json.has("participants")) {
                    for (var e : json.getAsJsonArray("participants")) list.add(clean(e.getAsString()));
                }
                if (json.has("winner") && !json.get("winner").isJsonNull()) {
                    win = clean(json.get("winner").getAsString());
                }
            } catch (RuntimeException e) {
                ex.sendResponseHeaders(400, -1);
                return;
            }
            String finalWin = win;
            long finalId = id;
            server.execute(() -> apply(server, isActive, list, finalWin, finalId));
            ex.sendResponseHeaders(204, -1);
        }
    }

    /** Twitch-Namen bestehen nur aus Buchstaben, Ziffern und Unterstrich. */
    private static String clean(String name) {
        String n = name.replaceAll("[^\\p{L}\\p{N}_]", "");
        return n.length() > 25 ? n.substring(0, 25) : n;
    }

    private void apply(MinecraftServer server, boolean isActive, List<String> list, String win, long id) {
        boolean newWinner = win != null && (id != lastSpinId || !win.equals(winner));
        if (win != null) lastSpinId = id;
        active = isActive;
        names.clear();
        names.addAll(list);
        winner = win;
        if (win == null) spinTick = -1;
        if (newWinner) {
            spinTick = 0;
            nextSwitch = 0;
            spinIndex = 0;
        }
        update(server);
    }
}
