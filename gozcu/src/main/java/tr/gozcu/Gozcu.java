package tr.gozcu;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Gözcü: yakındaki oyuncuları (görünmez olanlar dahil) kaydeder.
 * Sadece istemcide çalışır; sunucuya paket ya da sohbet mesajı göndermez.
 * Komutlar da sadece sende çalışır (/gozcu).
 */
public class Gozcu implements ClientModInitializer {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss");
    private static final long LEAVE_MS = 10_000;

    private static final class Visit {
        final String name;
        final long start;
        long last;
        boolean invisible;
        float minDist;

        Visit(String name, long now, boolean invisible, float dist) {
            this.name = name;
            this.start = now;
            this.last = now;
            this.invisible = invisible;
            this.minDist = dist;
        }
    }

    private static final class Stat {
        int count;
        String last = "";
        boolean invisible;
    }

    private static final Map<UUID, Visit> present = new HashMap<>();
    private static final Map<String, Stat> stats = new LinkedHashMap<>();
    private static final List<String> history = new ArrayList<>();
    private static final Set<String> friends = new TreeSet<>();

    private static boolean enabled = true;
    private static int range = 128;
    private static int tick = 0;
    private static KeyBinding toggleKey;

    @Override
    public void onInitializeClient() {
        loadConfig();
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.gozcu.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_F9, "category.gozcu"));
        ClientTickEvents.END_CLIENT_TICK.register(Gozcu::onTick);
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("gozcu")
                        .executes(c -> {
                            help(c.getSource());
                            return 1;
                        })
                        .then(ClientCommandManager.literal("liste")
                                .executes(c -> {
                                    list(c.getSource(), 15);
                                    return 1;
                                })
                                .then(ClientCommandManager.argument("adet", IntegerArgumentType.integer(1, 200))
                                        .executes(c -> {
                                            list(c.getSource(), IntegerArgumentType.getInteger(c, "adet"));
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("isimler")
                                .executes(c -> {
                                    names(c.getSource());
                                    return 1;
                                }))
                        .then(ClientCommandManager.literal("temizle")
                                .executes(c -> {
                                    history.clear();
                                    stats.clear();
                                    msg(c.getSource(), "Liste temizlendi (log dosyası silinmedi).");
                                    return 1;
                                }))
                        .then(ClientCommandManager.literal("menzil")
                                .then(ClientCommandManager.argument("blok", IntegerArgumentType.integer(8, 512))
                                        .executes(c -> {
                                            range = IntegerArgumentType.getInteger(c, "blok");
                                            saveConfig();
                                            msg(c.getSource(), "Menzil: " + range + " blok");
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("dost")
                                .then(ClientCommandManager.argument("isim", StringArgumentType.word())
                                        .executes(c -> {
                                            String n = StringArgumentType.getString(c, "isim").toLowerCase(Locale.ROOT);
                                            if (friends.remove(n)) {
                                                msg(c.getSource(), n + " dost listesinden çıkarıldı.");
                                            } else {
                                                friends.add(n);
                                                msg(c.getSource(), n + " dost listesine eklendi (artık kaydedilmez).");
                                            }
                                            saveConfig();
                                            return 1;
                                        })))
                        .then(ClientCommandManager.literal("dostlar")
                                .executes(c -> {
                                    msg(c.getSource(), friends.isEmpty() ? "Dost listesi boş." : "Dostlar: " + String.join(", ", friends));
                                    return 1;
                                }))
                        .then(ClientCommandManager.literal("ac")
                                .executes(c -> {
                                    enabled = true;
                                    saveConfig();
                                    msg(c.getSource(), "Gözcü AÇIK");
                                    return 1;
                                }))
                        .then(ClientCommandManager.literal("kapa")
                                .executes(c -> {
                                    enabled = false;
                                    saveConfig();
                                    msg(c.getSource(), "Gözcü KAPALI");
                                    return 1;
                                }))));
    }

    // ---------- tarama ----------

    private static void onTick(MinecraftClient mc) {
        if (mc.world == null || mc.player == null) {
            present.clear();
            return;
        }
        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            saveConfig();
            mc.inGameHud.getChatHud().addMessage(Text.literal("[Gözcü] " + (enabled ? "AÇIK" : "KAPALI"))
                    .formatted(enabled ? Formatting.GREEN : Formatting.RED));
        }
        if (!enabled) return;
        tick++;
        if (tick % 10 != 0) return;

        long now = System.currentTimeMillis();
        Set<UUID> seen = new HashSet<>();

        for (PlayerEntity p : mc.world.getPlayers()) {
            if (p == mc.player) continue;
            String name = p.getName().getString();
            if (friends.contains(name.toLowerCase(Locale.ROOT))) continue;
            float d = p.distanceTo(mc.player);
            if (d > range) continue;

            UUID id = p.getUuid();
            seen.add(id);
            Visit v = present.get(id);
            if (v == null) {
                v = new Visit(name, now, p.isInvisible(), d);
                present.put(id, v);
                String where = (int) p.getX() + " " + (int) p.getY() + " " + (int) p.getZ()
                        + " (" + mc.world.getRegistryKey().getValue().getPath() + ")";
                String line = "GİRDİ  " + name + (v.invisible ? " [GÖRÜNMEZ]" : "")
                        + " · " + Math.round(d) + " blok · " + where;
                logEvent(mc, line, v.invisible ? Formatting.LIGHT_PURPLE : Formatting.RED);
                Stat st = stats.computeIfAbsent(name, k -> new Stat());
                st.count++;
                st.last = LocalDateTime.now().format(FMT);
                st.invisible |= v.invisible;
            } else {
                v.last = now;
                if (d < v.minDist) v.minDist = d;
                if (p.isInvisible() && !v.invisible) {
                    v.invisible = true;
                    Stat st = stats.get(name);
                    if (st != null) st.invisible = true;
                    logEvent(mc, "GÖRÜNMEZ OLDU  " + name + " · " + Math.round(d) + " blok", Formatting.LIGHT_PURPLE);
                }
            }
        }

        Iterator<Map.Entry<UUID, Visit>> it = present.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, Visit> e = it.next();
            Visit v = e.getValue();
            if (!seen.contains(e.getKey()) && now - v.last > LEAVE_MS) {
                it.remove();
                long sec = (v.last - v.start) / 1000;
                logEvent(mc, "AYRILDI  " + v.name + " · " + sec + " sn kaldı · en yakın " + Math.round(v.minDist) + " blok",
                        Formatting.GRAY);
            }
        }
    }

    /** Satırı hafızaya, log dosyasına ve (sadece sana görünen) sohbete yazar. */
    private static void logEvent(MinecraftClient mc, String text, Formatting color) {
        String line = "[" + LocalDateTime.now().format(FMT) + "] " + text;
        history.add(line);
        while (history.size() > 1000) history.remove(0);
        try {
            Path log = FabricLoader.getInstance().getConfigDir().resolve("gozcu-log.txt");
            Files.writeString(log, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
        mc.inGameHud.getChatHud().addMessage(Text.literal("[Gözcü] " + text).formatted(color));
    }

    // ---------- komutlar ----------

    private static void msg(FabricClientCommandSource s, String text) {
        s.sendFeedback(Text.literal(text));
    }

    private static void help(FabricClientCommandSource s) {
        msg(s, "Gözcü " + (enabled ? "AÇIK" : "KAPALI") + " · menzil " + range + " blok · şu an yakında: " + present.size());
        msg(s, "/gozcu liste [adet]  - son olaylar");
        msg(s, "/gozcu isimler  - kimler kaç kez geldi");
        msg(s, "/gozcu menzil <blok>  - tarama mesafesi");
        msg(s, "/gozcu dost <isim>  - dostu kayıttan çıkar/ekle");
        msg(s, "/gozcu temizle, ac, kapa, dostlar");
        msg(s, "Log dosyası: config/gozcu-log.txt");
    }

    private static void list(FabricClientCommandSource s, int n) {
        if (history.isEmpty()) {
            msg(s, "Henüz kayıt yok.");
            return;
        }
        int from = Math.max(0, history.size() - n);
        for (int i = from; i < history.size(); i++) msg(s, history.get(i));
    }

    private static void names(FabricClientCommandSource s) {
        if (stats.isEmpty()) {
            msg(s, "Henüz kayıt yok.");
            return;
        }
        List<Map.Entry<String, Stat>> all = new ArrayList<>(stats.entrySet());
        all.sort((a, b) -> Integer.compare(b.getValue().count, a.getValue().count));
        for (Map.Entry<String, Stat> e : all) {
            Stat st = e.getValue();
            msg(s, e.getKey() + (st.invisible ? " [görünmez]" : "") + " · " + st.count + " kez · son: " + st.last);
        }
    }

    // ---------- ayar ----------

    private static Path cfgPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("gozcu.txt");
    }

    private static void loadConfig() {
        try {
            Path p = cfgPath();
            if (!Files.exists(p)) return;
            for (String l : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                int i = l.indexOf('=');
                if (i < 0) continue;
                String k = l.substring(0, i).trim();
                String v = l.substring(i + 1).trim();
                if (k.equals("range")) {
                    try {
                        range = Math.max(8, Math.min(512, Integer.parseInt(v)));
                    } catch (NumberFormatException ignored) {
                    }
                } else if (k.equals("enabled")) {
                    enabled = !v.equals("false");
                } else if (k.equals("friends")) {
                    for (String f : v.split(",")) {
                        if (!f.isBlank()) friends.add(f.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void saveConfig() {
        try {
            String txt = "range=" + range + "\nenabled=" + enabled + "\nfriends=" + String.join(",", friends) + "\n";
            Files.writeString(cfgPath(), txt, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }
}
