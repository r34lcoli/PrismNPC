package pl.prismnpc;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.attribute.Attributes;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.TextureProperty;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.server.*;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PrismNPC extends JavaPlugin implements CommandExecutor, Listener {

    private NamespacedKey npcKey;
    private File file;
    private FileConfiguration data;
    private final Map<String, FakeNPC> npcs = new ConcurrentHashMap<>();
    private final Map<Integer, String> entityIdToNpcId = new ConcurrentHashMap<>();
    private final MiniMessage mm = MiniMessage.miniMessage();
    private final HttpClient http = HttpClient.newHttpClient();

    private record FakeNPC(String id, int entityId, int holoId, UUID uuid, Location loc, String name, String skinVal, String skinSig, double scale) {}

    @Override
    public void onEnable() {
        this.npcKey = new NamespacedKey(this, "prism_npc_id");
        getDataFolder().mkdirs();
        this.file = new File(getDataFolder(), "npcs.yml");
        if (!file.exists()) {
            try { file.createNewFile(); } catch (IOException ignored) {}
        }
        this.data = YamlConfiguration.loadConfiguration(file);

        registerPacketListener();

        // Odczekaj 40 ticków (2 sekundy), aż Multiverse załaduje światy, i dopiero wczytaj NPC:
        Bukkit.getScheduler().runTaskLater(this, this::loadNPCs, 40L);

        startEffects();
        getCommand("npc").setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            for (FakeNPC npc : npcs.values()) despawnFor(p, npc);
        }
        saveNPCs();
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        // Gdy Multiverse załaduje świat nawet po 2 sekundach, przeładuj NPC:
        Bukkit.getScheduler().runTaskLater(this, this::loadNPCs, 10L);
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player p = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (FakeNPC npc : npcs.values()) {
                if (npc.loc().getWorld() != null && npc.loc().getWorld().equals(p.getWorld())) {
                    spawnFor(p, npc);
                }
            }
        }, 5L);
    }

    private Component color(String text) {
        if (text == null) return Component.empty();
        Pattern hexPattern = Pattern.compile("&#([A-Fa-f0-9]{6})");
        Matcher matcher = hexPattern.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(sb, "<#" + matcher.group(1) + ">");
        }
        matcher.appendTail(sb);

        String parsed = sb.toString()
                .replace("&0", "<black>").replace("&1", "<dark_blue>").replace("&2", "<dark_green>")
                .replace("&3", "<dark_aqua>").replace("&4", "<dark_red>").replace("&5", "<dark_purple>")
                .replace("&6", "<gold>").replace("&7", "<gray>").replace("&8", "<dark_gray>")
                .replace("&9", "<blue>").replace("&a", "<green>").replace("&b", "<aqua>")
                .replace("&c", "<red>").replace("&d", "<light_purple>").replace("&e", "<yellow>")
                .replace("&f", "<white>").replace("&l", "<bold>").replace("&o", "<italic>")
                .replace("&n", "<underlined>").replace("&m", "<strikethrough>").replace("&r", "<reset>");
        return mm.deserialize(parsed);
    }

    private void saveNPCs() {
        try { data.save(file); } catch (IOException ignored) {}
    }

    private void loadNPCs() {
        // Najpierw usuń stare pakiety u graczy online, jeśli przeładowujemy:
        for (Player online : Bukkit.getOnlinePlayers()) {
            for (FakeNPC oldNpc : npcs.values()) despawnFor(online, oldNpc);
        }
        npcs.clear();
        entityIdToNpcId.clear();

        ConfigurationSection section = data.getConfigurationSection("npcs");
        if (section == null) return;

        for (String id : section.getKeys(false)) {
            String p = "npcs." + id;
            World w = Bukkit.getWorld(data.getString(p + ".world", "world"));
            if (w == null) continue;
            Location loc = new Location(w, data.getDouble(p + ".x"), data.getDouble(p + ".y"), data.getDouble(p + ".z"),
                    (float) data.getDouble(p + ".yaw"), (float) data.getDouble(p + ".pitch"));
            int entityId = (int) (Math.random() * 1000000) + 500000;
            int holoId = (int) (Math.random() * 1000000) + 1500000;
            FakeNPC npc = new FakeNPC(
                    id, entityId, holoId, UUID.randomUUID(), loc,
                    data.getString(p + ".name", id),
                    data.getString(p + ".skin.value", ""),
                    data.getString(p + ".skin.signature", ""),
                    data.getDouble(p + ".scale", 1.0)
            );
            npcs.put(id, npc);
            entityIdToNpcId.put(entityId, id);
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (online.getWorld().equals(w)) {
                    spawnFor(online, npc);
                }
            }
        }
    }


    private void spawnFor(Player p, FakeNPC npc) {
        if (!p.getWorld().equals(npc.loc.getWorld())) return;

        UserProfile profile = new UserProfile(npc.uuid, npc.id);
        if (!npc.skinVal.isEmpty()) {
            profile.setTextureProperties(List.of(new TextureProperty("textures", npc.skinVal, npc.skinSig)));
        }

        WrapperPlayServerPlayerInfoUpdate.PlayerInfo info = new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                profile, false, 0, GameMode.CREATIVE, Component.empty(), null
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(p,
                new WrapperPlayServerPlayerInfoUpdate(EnumSet.of(
                        WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER,
                        WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED
                ), info)
        );

        PacketEvents.getAPI().getPlayerManager().sendPacket(p,
                new WrapperPlayServerSpawnEntity(
                        npc.entityId, npc.uuid, EntityTypes.PLAYER,
                        SpigotConversionUtil.fromBukkitLocation(npc.loc),
                        npc.loc.getYaw(), 0, Vector3d.zero()
                )
        );

        WrapperPlayServerTeams.ScoreBoardTeamInfo teamInfo = new WrapperPlayServerTeams.ScoreBoardTeamInfo(
                Component.empty(), Component.empty(), Component.empty(),
                WrapperPlayServerTeams.NameTagVisibility.NEVER,
                WrapperPlayServerTeams.CollisionRule.NEVER,
                NamedTextColor.WHITE,
                WrapperPlayServerTeams.OptionData.NONE
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(p,
                new WrapperPlayServerTeams("npc_" + npc.entityId, WrapperPlayServerTeams.TeamMode.CREATE, teamInfo, List.of(npc.id))
        );

        List<EntityData<?>> metadata = new ArrayList<>();
        metadata.add(new EntityData<>(17, EntityDataTypes.BYTE, (byte) 0x7F));
        PacketEvents.getAPI().getPlayerManager().sendPacket(p, new WrapperPlayServerEntityMetadata(npc.entityId, metadata));

        PacketEvents.getAPI().getPlayerManager().sendPacket(p,
                new WrapperPlayServerEntityHeadLook(npc.entityId, npc.loc.getYaw())
        );

        WrapperPlayServerUpdateAttributes.Property scaleProp = new WrapperPlayServerUpdateAttributes.Property(
                Attributes.SCALE, npc.scale, Collections.emptyList()
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(p,
                new WrapperPlayServerUpdateAttributes(npc.entityId, List.of(scaleProp))
        );

        Location holoLoc = npc.loc.clone().add(0, 2.05 * npc.scale, 0);
        PacketEvents.getAPI().getPlayerManager().sendPacket(p,
                new WrapperPlayServerSpawnEntity(
                        npc.holoId, UUID.randomUUID(), EntityTypes.TEXT_DISPLAY,
                        SpigotConversionUtil.fromBukkitLocation(holoLoc),
                        0f, 0, Vector3d.zero()
                )
        );

        List<EntityData<?>> holoMeta = new ArrayList<>();
        holoMeta.add(new EntityData<>(15, EntityDataTypes.BYTE, (byte) 3));
        holoMeta.add(new EntityData<>(23, EntityDataTypes.ADV_COMPONENT, color(npc.name.replace("\\n", "\n"))));
        PacketEvents.getAPI().getPlayerManager().sendPacket(p, new WrapperPlayServerEntityMetadata(npc.holoId, holoMeta));

        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) {
                PacketEvents.getAPI().getPlayerManager().sendPacket(p,
                        new WrapperPlayServerPlayerInfoRemove(npc.uuid)
                );
            }
        }, 30L);
    }

    private void despawnFor(Player p, FakeNPC npc) {
        PacketEvents.getAPI().getPlayerManager().sendPacket(p, new WrapperPlayServerDestroyEntities(npc.entityId, npc.holoId));
        PacketEvents.getAPI().getPlayerManager().sendPacket(p, new WrapperPlayServerPlayerInfoRemove(npc.uuid));
    }

    private void refreshNPC(FakeNPC npc) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            despawnFor(p, npc);
            spawnFor(p, npc);
        }
    }
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (FakeNPC npc : npcs.values()) spawnFor(e.getPlayer(), npc);
        }, 10L);
    }
        @EventHandler
public void onWorldLoad(org.bukkit.event.world.WorldLoadEvent e) {
    loadNPCs();
}

    private void registerPacketListener() {
        PacketEvents.getAPI().getEventManager().registerListener(new PacketListenerAbstract() {
            @Override
            public void onPacketReceive(PacketReceiveEvent event) {
                if (event.getPacketType() == PacketType.Play.Client.INTERACT_ENTITY) {
                    WrapperPlayClientInteractEntity packet = new WrapperPlayClientInteractEntity(event);
                    if (packet.getAction() != WrapperPlayClientInteractEntity.InteractAction.INTERACT) return;
                    String npcId = entityIdToNpcId.get(packet.getEntityId());
                    if (npcId == null) return;

                    Player p = (Player) event.getPlayer();
                    Bukkit.getScheduler().runTask(PrismNPC.this, () -> openNpcGui(p, npcId));
                }
            }
        });
    }

    private void startEffects() {
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (FakeNPC npc : npcs.values()) {
                String eff = data.getString("npcs." + npc.id + ".effect", "NONE");
                if (eff.equalsIgnoreCase("NONE")) continue;
                try {
                    npc.loc.getWorld().spawnParticle(Particle.valueOf(eff), npc.loc.clone().add(0, 1, 0), 4, 0.3, 0.5, 0.3, 0.01);
                } catch (IllegalArgumentException ignored) {}
            }
        }, 20L, 10L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        String prefix = "<gradient:#00d2ff:#3a7bd5><b>PrismNPC</b></gradient> <dark_gray>»</dark_gray> <gray>";
        if (!(args.length > 1)) {
            p.sendMessage(color(prefix + "/npc <create|remove|skin|name|scale|effect|addcmd> <id> [opcje]"));
            return true;
        }
        String action = args[0].toLowerCase();
        String id = args[1];

        switch (action) {
            case "create" -> {
                if (npcs.containsKey(id)) {
                    FakeNPC old = npcs.remove(id);
                    entityIdToNpcId.remove(old.entityId);
                    for (Player pl : Bukkit.getOnlinePlayers()) despawnFor(pl, old);
                }
                String name = args.length > 2 ? String.join(" ", Arrays.copyOfRange(args, 2, args.length)) : "<gradient:#00f2fe:#4facfe>" + id + "</gradient>";
                Location l = p.getLocation();
                String path = "npcs." + id;
                data.set(path + ".world", l.getWorld().getName());
                data.set(path + ".x", l.getX());
                data.set(path + ".y", l.getY());
                data.set(path + ".z", l.getZ());
                data.set(path + ".yaw", l.getYaw());
                data.set(path + ".pitch", l.getPitch());
                data.set(path + ".name", name);
                data.set(path + ".scale", 1.0);
                data.set(path + ".effect", "ENCHANT");
                data.set(path + ".commands", List.of("say Gracz %player% kliknal " + id));
                saveNPCs();

                FakeNPC npc = new FakeNPC(id, (int) (Math.random() * 1000000) + 500000, (int) (Math.random() * 1000000) + 1500000, UUID.randomUUID(), l, name, "", "", 1.0);
                npcs.put(id, npc);
                entityIdToNpcId.put(npc.entityId, id);
                refreshNPC(npc);
                p.sendMessage(color(prefix + "Stworzono NPC <aqua>" + id));
            }
            case "skin" -> {
                if (!(args.length > 2) || !npcs.containsKey(id)) return true;
                String targetNick = args[2];
                p.sendMessage(color(prefix + "Pobieranie skina gracza <aqua>" + targetNick + "<gray>..."));
                fetchSkinAsync(targetNick, (val, sig) -> {
                    if (val == null) {
                        p.sendMessage(color(prefix + "<red>Nie znaleziono gracza premium o nicku " + targetNick));
                        return;
                    }
                    data.set("npcs." + id + ".skin.value", val);
                    data.set("npcs." + id + ".skin.signature", sig);
                    saveNPCs();
                    FakeNPC old = npcs.get(id);
                    FakeNPC updated = new FakeNPC(old.id, old.entityId, old.holoId, old.uuid, old.loc, old.name, val, sig, old.scale);
                    npcs.put(id, updated);
                    refreshNPC(updated);
                    p.sendMessage(color(prefix + "Ustawiono skin <green>" + targetNick + "<gray> dla NPC <aqua>" + id));
                });
            }
            case "name" -> {
                if (!(args.length > 2) || !npcs.containsKey(id)) return true;
                String newName = String.join(" ", Arrays.copyOfRange(args, 2, args.length));
                data.set("npcs." + id + ".name", newName);
                saveNPCs();
                FakeNPC old = npcs.get(id);
                FakeNPC updated = new FakeNPC(old.id, old.entityId, old.holoId, old.uuid, old.loc, newName, old.skinVal, old.skinSig, old.scale);
                npcs.put(id, updated);
                refreshNPC(updated);
                p.sendMessage(color(prefix + "Zmieniono nazwe na: " + newName));
            }
            case "scale" -> {
                if (!(args.length > 2) || !npcs.containsKey(id)) return true;
                try {
                    double s = Double.parseDouble(args[2]);
                    data.set("npcs." + id + ".scale", s);
                    saveNPCs();
                    FakeNPC old = npcs.get(id);
                    FakeNPC updated = new FakeNPC(old.id, old.entityId, old.holoId, old.uuid, old.loc, old.name, old.skinVal, old.skinSig, s);
                    npcs.put(id, updated);
                    refreshNPC(updated);
                    p.sendMessage(color(prefix + "Ustawiono rozmiar <yellow>" + s + "<gray> dla NPC <aqua>" + id));
                } catch (NumberFormatException ex) {
                    p.sendMessage(color(prefix + "<red>Podaj poprawna liczbe (np. 0.5 lub 2.0)"));
                }
            }
            case "remove" -> {
                FakeNPC old = npcs.remove(id);
                if (old != null) {
                    entityIdToNpcId.remove(old.entityId);
                    for (Player pl : Bukkit.getOnlinePlayers()) despawnFor(pl, old);
                }
                data.set("npcs." + id, null);
                saveNPCs();
                p.sendMessage(color(prefix + "Usunieto <red>" + id));
            }
            case "effect" -> {
                if (!(args.length > 2) || !data.contains("npcs." + id)) return true;
                data.set("npcs." + id + ".effect", args[2].toUpperCase());
                saveNPCs();
                p.sendMessage(color(prefix + "Efekt: <aqua>" + args[2].toUpperCase()));
            }
            case "addcmd" -> {
                if (!(args.length > 2) || !data.contains("npcs." + id)) return true;
                List<String> cmds = data.getStringList("npcs." + id + ".commands");
                cmds.add(String.join(" ", Arrays.copyOfRange(args, 2, args.length)));
                data.set("npcs." + id + ".commands", cmds);
                saveNPCs();
                p.sendMessage(color(prefix + "Dodano komende."));
            }
        }
        return true;
    }

    private void fetchSkinAsync(String username, java.util.function.BiConsumer<String, String> callback) {
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                String u1 = String.join("", "https", "://api.", "minecraftservices", ".com/minecraft/profile/lookup/name/") + username;
                HttpResponse<String> uuidRes = http.send(
                        HttpRequest.newBuilder(URI.create(u1)).build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                if (uuidRes.statusCode() != 200) {
                    Bukkit.getScheduler().runTask(this, () -> callback.accept(null, null));
                    return;
                }
                String uuid = uuidRes.body().split("\"id\"\\s*:\\s*\"")[1].split("\"")[0];

                String u2 = String.join("", "https", "://sessionserver.", "mojang", ".com/session/minecraft/profile/") + uuid + "?unsigned=false";
                HttpResponse<String> profRes = http.send(
                        HttpRequest.newBuilder(URI.create(u2)).build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                String body = profRes.body();
                String val = body.split("\"value\"\\s*:\\s*\"")[1].split("\"")[0];
                String sig = body.split("\"signature\"\\s*:\\s*\"")[1].split("\"")[0];

                Bukkit.getScheduler().runTask(this, () -> callback.accept(val, sig));
            } catch (Exception e) {
                Bukkit.getScheduler().runTask(this, () -> callback.accept(null, null));
            }
        });
    }


    private void openNpcGui(Player p, String id) {
        p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
        Inventory inv = Bukkit.createInventory(null, 27, color("<gradient:#00d2ff:#3a7bd5><b>Menu</b></gradient> <dark_gray>[" + id + "]"));
        ItemStack glass = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta gm = glass.getItemMeta();
        gm.displayName(Component.empty());
        glass.setItemMeta(gm);
        for (int i = 0; i < 27; i++) inv.setItem(i, glass);

        ItemStack btn = new ItemStack(Material.NETHER_STAR);
        ItemMeta bm = btn.getItemMeta();
        bm.displayName(color("<gradient:#f6d365:#fda085><b>Aktywuj</b></gradient>"));
        bm.getPersistentDataContainer().set(npcKey, PersistentDataType.STRING, id);
        btn.setItemMeta(bm);
        inv.setItem(13, btn);
        p.openInventory(inv);
    }

    @EventHandler
    public void onInvClick(InventoryClickEvent e) {
        ItemStack item = e.getCurrentItem();
        if (item == null || !item.hasItemMeta()) return;
        String id = item.getItemMeta().getPersistentDataContainer().get(npcKey, PersistentDataType.STRING);
        if (id != null) {
            e.setCancelled(true);
            if (e.getWhoClicked() instanceof Player p) {
                p.closeInventory();
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1f);
                for (String cmd : data.getStringList("npcs." + id + ".commands")) {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("%player%", p.getName()));
                }
            }
        } else if (e.getView().getOriginalTitle().contains("[")) {
            e.setCancelled(true);
        }
    }
}
