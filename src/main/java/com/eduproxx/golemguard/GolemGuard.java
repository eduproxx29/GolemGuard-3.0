package com.eduproxx.golemguard;

import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.Container;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.PotionMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class GolemGuard extends JavaPlugin implements Listener {

    private static final String MAIN_MENU_TITLE = ChatColor.DARK_GRAY + "Panel de Control - Gólem";
    private static final String UPGRADE_MENU_TITLE = ChatColor.DARK_AQUA + "Mejoras y Combate";
    private static final String BERSERK_MENU_TITLE = ChatColor.DARK_RED + "Modo Berserker (Depósito)";
    private static final String BLACKLIST_MENU_TITLE = ChatColor.DARK_RED + "Blacklist (Cabezas)";
    private static final String WHITELIST_MENU_TITLE = ChatColor.DARK_GREEN + "Aliados / Whitelist";

    private static final long BERSERK_DURATION_SECONDS = 120L;
    private static final long BERSERK_RESPAWN_SECONDS = 3600L; // 1 hora sin mejoras
    private static final long NORMAL_RESPAWN_SECONDS = 30L;    // 30s con mejoras
    private static final long TELEPORT_INTERVAL_SECONDS = 10L;

    private static final int REQ_DIAMONDS = 32;
    private static final int REQ_EYES = 10;
    private static final int REQ_SKULLS = 1;
    private static final int REQ_REDSTONE = 32;

    private static final Set<Material> UNBREAKABLE_BLOCKS = Set.of(
            Material.BEDROCK, Material.OBSIDIAN, Material.CRYING_OBSIDIAN,
            Material.END_PORTAL_FRAME, Material.END_PORTAL, Material.NETHER_PORTAL,
            Material.BARRIER, Material.COMMAND_BLOCK, Material.REINFORCED_DEEPSLATE,
            Material.CHEST, Material.TRAPPED_CHEST, Material.BARREL, Material.ENDER_CHEST
    );

    private static final BlockFace[] ADJACENT_FACES = {
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN
    };

    private NamespacedKey golemIdKey, holoTagKey, baseItemKey, baseDataIdKey, headUuidKey, projGolemKey;

    private final Map<String, GolemData> golems = new HashMap<>();
    private final Map<Location, String> blockToGolemId = new HashMap<>();
    private final Map<UUID, String> entityToGolemId = new HashMap<>();
    private final Map<String, UUID> golemHolograms = new HashMap<>();
    private final Set<String> activeBerserk = new HashSet<>();
    private final Map<UUID, String> menuGolemId = new HashMap<>();
    private final Map<Location, UUID> lastPumpkinPlacer = new HashMap<>();
    private final Map<String, Long> alertCooldown = new HashMap<>();

    private File dataFile;

    // Datos persistentes completos de cada gólem
    private static class GolemData {
        String id;
        UUID ownerId;
        String ownerName;
        EntityType type; // IRON_GOLEM o SNOW_GOLEM
        String worldName;
        int bx, by, bz;

        // Modos: Iron -> PATROL/GUARD | Snow -> TURRET/FREE
        String mode;
        // Prioridad: ALL, MOBS, PLAYERS, ANTIAIR (snow)
        String priority = "ALL";
        int level = 1; // 1 a 5
        int range = 12; // 6 a 24
        boolean retreatLowHp = true;
        boolean rainImmune = false;
        boolean fireSnowball = false;
        boolean slowSnowball = false;
        boolean regenUpgrade = false;

        // Munición de flechas (admite flechas normales, con poción y encantamientos)
        int arrowCount = 0;
        ItemStack arrowTemplate = null;
        boolean alternateToggle = false; // Para Snow Golem: alternar bola / flecha

        // Depósito Berserker (Iron)
        int depDiamond = 0, depEye = 0, depSkull = 0, depRedstone = 0;

        // Listas y stats
        Set<UUID> blacklist = new LinkedHashSet<>();
        Set<UUID> whitelist = new LinkedHashSet<>();
        int mobKills = 0;
        int playerKills = 0;

        UUID activeEntityId = null;

        Location getBlockLocation() {
            World w = Bukkit.getWorld(worldName);
            return w != null ? new Location(w, bx, by, bz) : null;
        }
    }

    @Override
    public void onEnable() {
        golemIdKey = new NamespacedKey(this, "gg_golem_id");
        holoTagKey = new NamespacedKey(this, "gg_hologram");
        baseItemKey = new NamespacedKey(this, "gg_base_item");
        baseDataIdKey = new NamespacedKey(this, "gg_base_data_id");
        headUuidKey = new NamespacedKey(this, "gg_head_uuid");
        projGolemKey = new NamespacedKey(this, "gg_proj_golem");

        dataFile = new File(getDataFolder(), "golems.yml");
        if (!getDataFolder().exists()) getDataFolder().mkdirs();

        loadAllData();
        getServer().getPluginManager().registerEvents(this, this);
        restoreLiveEntitiesAndHolograms();
        startMainLoop();

        getLogger().info("GolemGuard 3.0 activado. Gólems cargados: " + golems.size());
    }

    @Override
    public void onDisable() {
        saveAllData();
        for (World world : Bukkit.getWorlds()) {
            for (TextDisplay td : world.getEntitiesByClass(TextDisplay.class)) {
                if (td.getPersistentDataContainer().has(holoTagKey, PersistentDataType.BYTE)) {
                    td.remove();
                }
            }
        }
        golemHolograms.clear();
    }

    // =========================================================================
    // 1. PERSISTENCIA EN DISCO (golems.yml)
    // =========================================================================

    private void saveAllData() {
        YamlConfiguration cfg = new YamlConfiguration();
        for (GolemData d : golems.values()) {
            String p = "golems." + d.id + ".";
            cfg.set(p + "ownerId", d.ownerId.toString());
            cfg.set(p + "ownerName", d.ownerName);
            cfg.set(p + "type", d.type.name());
            cfg.set(p + "world", d.worldName);
            cfg.set(p + "bx", d.bx);
            cfg.set(p + "by", d.by);
            cfg.set(p + "bz", d.bz);
            cfg.set(p + "mode", d.mode);
            cfg.set(p + "priority", d.priority);
            cfg.set(p + "level", d.level);
            cfg.set(p + "range", d.range);
            cfg.set(p + "retreatLowHp", d.retreatLowHp);
            cfg.set(p + "rainImmune", d.rainImmune);
            cfg.set(p + "fireSnowball", d.fireSnowball);
            cfg.set(p + "slowSnowball", d.slowSnowball);
            cfg.set(p + "regenUpgrade", d.regenUpgrade);
            cfg.set(p + "arrowCount", d.arrowCount);
            if (d.arrowTemplate != null) cfg.set(p + "arrowTemplate", d.arrowTemplate);
            cfg.set(p + "depDiamond", d.depDiamond);
            cfg.set(p + "depEye", d.depEye);
            cfg.set(p + "depSkull", d.depSkull);
            cfg.set(p + "depRedstone", d.depRedstone);
            cfg.set(p + "blacklist", d.blacklist.stream().map(UUID::toString).toList());
            cfg.set(p + "whitelist", d.whitelist.stream().map(UUID::toString).toList());
            cfg.set(p + "mobKills", d.mobKills);
            cfg.set(p + "playerKills", d.playerKills);
        }
        try {
            cfg.save(dataFile);
        } catch (IOException e) {
            getLogger().warning("No se pudo guardar golems.yml: " + e.getMessage());
        }
    }

    private void loadAllData() {
        golems.clear();
        blockToGolemId.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = cfg.getConfigurationSection("golems");
        if (sec == null) return;

        for (String id : sec.getKeys(false)) {
            ConfigurationSection s = sec.getConfigurationSection(id);
            if (s == null) continue;
            GolemData d = new GolemData();
            d.id = id;
            d.ownerId = UUID.fromString(s.getString("ownerId"));
            d.ownerName = s.getString("ownerName", "Jugador");
            d.type = EntityType.valueOf(s.getString("type", "IRON_GOLEM"));
            d.worldName = s.getString("world", "world");
            d.bx = s.getInt("bx");
            d.by = s.getInt("by");
            d.bz = s.getInt("bz");
            d.mode = s.getString("mode", d.type == EntityType.IRON_GOLEM ? "PATROL" : "TURRET");
            d.priority = s.getString("priority", "ALL");
            d.level = s.getInt("level", 1);
            d.range = s.getInt("range", 12);
            d.retreatLowHp = s.getBoolean("retreatLowHp", true);
            d.rainImmune = s.getBoolean("rainImmune", false);
            d.fireSnowball = s.getBoolean("fireSnowball", false);
            d.slowSnowball = s.getBoolean("slowSnowball", false);
            d.regenUpgrade = s.getBoolean("regenUpgrade", false);
            d.arrowCount = s.getInt("arrowCount", 0);
            d.arrowTemplate = s.getItemStack("arrowTemplate");
            d.depDiamond = s.getInt("depDiamond", 0);
            d.depEye = s.getInt("depEye", 0);
            d.depSkull = s.getInt("depSkull", 0);
            d.depRedstone = s.getInt("depRedstone", 0);
            for (String u : s.getStringList("blacklist")) d.blacklist.add(UUID.fromString(u));
            for (String u : s.getStringList("whitelist")) d.whitelist.add(UUID.fromString(u));
            d.mobKills = s.getInt("mobKills", 0);
            d.playerKills = s.getInt("playerKills", 0);

            golems.put(id, d);
            Location bl = d.getBlockLocation();
            if (bl != null) blockToGolemId.put(bl, id);
        }
    }

    private void restoreLiveEntitiesAndHolograms() {
        entityToGolemId.clear();
        for (World w : Bukkit.getWorlds()) {
            for (Entity e : w.getEntities()) {
                if (!(e instanceof IronGolem || e instanceof Snowman)) continue;
                String id = e.getPersistentDataContainer().get(golemIdKey, PersistentDataType.STRING);
                if (id != null && golems.containsKey(id)) {
                    GolemData d = golems.get(id);
                    d.activeEntityId = e.getUniqueId();
                    entityToGolemId.put(e.getUniqueId(), id);
                    if (e instanceof LivingEntity le) {
                        applyStatsToEntity(le, d);
                        updateHologram(le, d);
                    }
                }
            }
        }
    }

    // =========================================================================
    // 2. CONSTRUCCIÓN AUTOMÁTICA Y BLOQUE BASE PORTÁTIL
    // =========================================================================

    @EventHandler
    public void onPumpkinPlace(BlockPlaceEvent event) {
        Material m = event.getBlockPlaced().getType();
        if (m == Material.CARVED_PUMPKIN || m == Material.JACK_O_LANTERN) {
            Location loc = event.getBlockPlaced().getLocation();
            lastPumpkinPlacer.put(loc, event.getPlayer().getUniqueId());
            Bukkit.getScheduler().runTaskLater(this, () -> lastPumpkinPlacer.remove(loc), 10L);
        }

        // Colocar un bloque base portátil guardado
        ItemStack hand = event.getItemInHand();
        if (hand.hasItemMeta() && hand.getItemMeta().getPersistentDataContainer().has(baseItemKey, PersistentDataType.BYTE)) {
            String id = hand.getItemMeta().getPersistentDataContainer().get(baseDataIdKey, PersistentDataType.STRING);
            GolemData d = id != null ? golems.get(id) : null;
            if (d == null) return;

            Location newBase = event.getBlockPlaced().getLocation();
            if (d.getBlockLocation() != null) blockToGolemId.remove(d.getBlockLocation());
            d.worldName = newBase.getWorld().getName();
            d.bx = newBase.getBlockX();
            d.by = newBase.getBlockY();
            d.bz = newBase.getBlockZ();
            blockToGolemId.put(newBase, d.id);

            Location spawnLoc = newBase.clone().add(0.5, 1.0, 0.5);
            Entity existing = d.activeEntityId != null ? Bukkit.getEntity(d.activeEntityId) : null;
            if (existing instanceof LivingEntity le && !le.isDead()) {
                le.teleport(spawnLoc);
                applyStatsToEntity(le, d);
                updateHologram(le, d);
            } else {
                spawnGolemFromData(d, spawnLoc);
            }
            saveAllData();
            event.getPlayer().sendMessage(ChatColor.GREEN + "[GolemGuard] ¡Bloque base colocado y gólem reubicado con todas sus mejoras!");
        }
    }

    @EventHandler
    public void onGolemBuild(CreatureSpawnEvent event) {
        if (event.getSpawnReason() != CreatureSpawnEvent.SpawnReason.BUILD_IRONGOLEM
                && event.getSpawnReason() != CreatureSpawnEvent.SpawnReason.BUILD_SNOWMAN) return;
        if (!(event.getEntity() instanceof LivingEntity golem)) return;

        UUID ownerId = null;
        Location foundKey = null;
        Location spawnLoc = golem.getLocation();

        for (Map.Entry<Location, UUID> entry : lastPumpkinPlacer.entrySet()) {
            if (entry.getKey().getWorld().equals(spawnLoc.getWorld())
                    && entry.getKey().distanceSquared(spawnLoc) <= 9.0) {
                ownerId = entry.getValue();
                foundKey = entry.getKey();
                break;
            }
        }
        if (foundKey != null) lastPumpkinPlacer.remove(foundKey);
        if (ownerId == null) return;

        Player owner = Bukkit.getPlayer(ownerId);
        Block baseBlock = spawnLoc.clone().add(0, -1, 0).getBlock();
        Material baseMat = golem instanceof IronGolem ? Material.LODESTONE : Material.BLUE_ICE;
        baseBlock.setType(baseMat);

        GolemData d = new GolemData();
        d.id = UUID.randomUUID().toString().substring(0, 8);
        d.ownerId = ownerId;
        d.ownerName = owner != null ? owner.getName() : "Jugador";
        d.type = golem.getType();
        d.worldName = baseBlock.getWorld().getName();
        d.bx = baseBlock.getX();
        d.by = baseBlock.getY();
        d.bz = baseBlock.getZ();
        d.mode = (golem instanceof IronGolem) ? "PATROL" : "TURRET";
        d.activeEntityId = golem.getUniqueId();

        golems.put(d.id, d);
        blockToGolemId.put(baseBlock.getLocation(), d.id);
        entityToGolemId.put(golem.getUniqueId(), d.id);

        golem.getPersistentDataContainer().set(golemIdKey, PersistentDataType.STRING, d.id);
        golem.setRemoveWhenFarAway(false);
        applyStatsToEntity(golem, d);
        updateHologram(golem, d);
        saveAllData();

        if (owner != null) {
            owner.sendMessage(ChatColor.GREEN + "[GolemGuard] ¡Gólem creado y vinculado! Su bloque base está bajo sus pies (anti-robo activo).");
            owner.playSound(spawnLoc, Sound.BLOCK_ANVIL_USE, 0.7f, 1.3f);
        }
    }

    // Protección anti-robo del bloque base
    @EventHandler
    public void onBaseBlockBreak(BlockBreakEvent event) {
        Location loc = event.getBlock().getLocation();
        String id = blockToGolemId.get(loc);
        if (id == null) return;
        GolemData d = golems.get(id);
        if (d == null) return;

        Player player = event.getPlayer();
        if (!isOwnerOrOp(player, d)) {
            event.setCancelled(true);
            player.spigot().sendMessage(ChatMessageType.ACTION_BAR,
                    new TextComponent(ChatColor.RED + "No puedes robar el bloque base de otro jugador."));
            return;
        }

        event.setDropItems(false);
        blockToGolemId.remove(loc);
        if (d.activeEntityId != null) {
            Entity e = Bukkit.getEntity(d.activeEntityId);
            if (e != null) e.remove();
            entityToGolemId.remove(d.activeEntityId);
            d.activeEntityId = null;
        }
        removeHologram(d.id);

        ItemStack portable = createPortableBaseItem(d);
        player.getWorld().dropItemNaturally(loc, portable);
        player.sendMessage(ChatColor.YELLOW + "[GolemGuard] Has recogido el bloque base portátil con todas las mejoras guardadas.");
        saveAllData();
    }

    private ItemStack createPortableBaseItem(GolemData d) {
        Material mat = d.type == EntityType.IRON_GOLEM ? Material.LODESTONE : Material.BLUE_ICE;
        String title = d.type == EntityType.IRON_GOLEM ? "Bloque Gólem Hierro" : "Bloque Gólem Nieve";
        ItemStack item = createItem(mat,
                ChatColor.GOLD + "" + ChatColor.BOLD + title + " (Nv." + d.level + ")",
                ChatColor.GRAY + "Dueño: " + d.ownerName,
                ChatColor.GRAY + "Flechas: " + d.arrowCount + " | Bajas: " + (d.mobKills + d.playerKills),
                ChatColor.YELLOW + "Colócalo para desplegar al gólem.");
        ItemMeta meta = item.getItemMeta();
        meta.getPersistentDataContainer().set(baseItemKey, PersistentDataType.BYTE, (byte) 1);
        meta.getPersistentDataContainer().set(baseDataIdKey, PersistentDataType.STRING, d.id);
        item.setItemMeta(meta);
        return item;
    }

    // =========================================================================
    // 3. INTERACCIÓN (PANEL, RECARGA DE FLECHAS, AUTO-REPARACIÓN)
    // =========================================================================

    @EventHandler
    public void onInteractGolem(PlayerInteractEntityEvent event) {
        if (!(event.getRightClicked() instanceof LivingEntity golem)) return;
        String id = entityToGolemId.get(golem.getUniqueId());
        if (id == null) return;
        GolemData d = golems.get(id);
        if (d == null) return;

        Player player = event.getPlayer();
        if (!isOwnerOrOp(player, d)) {
            event.setCancelled(true);
            player.spigot().sendMessage(ChatMessageType.ACTION_BAR,
                    new TextComponent(ChatColor.RED + "Este gólem pertenece a " + d.ownerName));
            return;
        }

        event.setCancelled(true);
        ItemStack hand = player.getInventory().getItemInMainHand();

        // Shift + clic derecho -> abrir Panel de Control
        if (player.isSneaking()) {
            openMainMenu(player, d);
            return;
        }

        // Clic derecho con Flechas (normales, con poción o encantadas) -> cargar munición
        if (hand.getType() == Material.ARROW || hand.getType() == Material.TIPPED_ARROW || hand.getType() == Material.SPECTRAL_ARROW) {
            int add = hand.getAmount();
            d.arrowCount += add;
            d.arrowTemplate = hand.clone();
            d.arrowTemplate.setAmount(1);
            if (player.getGameMode() != GameMode.CREATIVE) player.getInventory().setItemInMainHand(null);
            player.playSound(golem.getLocation(), Sound.ITEM_CROSSBOW_LOADING_END, 1.0f, 1.2f);
            player.spigot().sendMessage(ChatMessageType.ACTION_BAR,
                    new TextComponent(ChatColor.GREEN + "+" + add + " flechas cargadas (Total: " + d.arrowCount + ")"));
            saveAllData();
            return;
        }

        // Clic derecho con Lingote de Hierro / Bola de Nieve -> curación rápida
        Material healMat = d.type == EntityType.IRON_GOLEM ? Material.IRON_INGOT : Material.SNOWBALL;
        if (hand.getType() == healMat) {
            AttributeInstance maxHp = golem.getAttribute(Attribute.MAX_HEALTH);
            if (maxHp != null && golem.getHealth() < maxHp.getBaseValue()) {
                golem.setHealth(Math.min(maxHp.getBaseValue(), golem.getHealth() + 25.0));
                if (player.getGameMode() != GameMode.CREATIVE) {
                    if (hand.getAmount() > 1) hand.setAmount(hand.getAmount() - 1);
                    else player.getInventory().setItemInMainHand(null);
                }
                player.playSound(golem.getLocation(), Sound.ENTITY_IRON_GOLEM_REPAIR, 1.0f, 1.2f);
                golem.getWorld().spawnParticle(Particle.HEART, golem.getLocation().add(0, 1.5, 0), 5, 0.3, 0.3, 0.3, 0.05);
            }
            return;
        }

        // Clic derecho normal -> abrir panel
        openMainMenu(player, d);
    }

    @EventHandler
    public void onInteractBaseBlock(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Block b = event.getClickedBlock();
        if (b == null) return;
        String id = blockToGolemId.get(b.getLocation());
        if (id == null) return;
        GolemData d = golems.get(id);
        if (d == null) return;

        event.setCancelled(true);
        Player player = event.getPlayer();
        if (!isOwnerOrOp(player, d)) {
            player.spigot().sendMessage(ChatMessageType.ACTION_BAR,
                    new TextComponent(ChatColor.RED + "Bloque base de " + d.ownerName));
            return;
        }
        openMainMenu(player, d);
    }

    // =========================================================================
    // 4. MENÚ PRINCIPAL (TODO A 1 CLIC)
    // =========================================================================

    private void openMainMenu(Player player, GolemData d) {
        Inventory inv = Bukkit.createInventory(null, 36, MAIN_MENU_TITLE);

        // Slot 10: Modo (1 clic)
        String modeLabel = switch (d.mode) {
            case "PATROL" -> ChatColor.AQUA + "Modo: PATRULLA (Guardián)";
            case "GUARD" -> ChatColor.GREEN + "Modo: GUARDIA (Sigue dueño)";
            case "TURRET" -> ChatColor.AQUA + "Modo: TORRETA (Rápido/Fijo)";
            default -> ChatColor.YELLOW + "Modo: LIBRE (Lento/Móvil)";
        };
        inv.setItem(10, createItem(Material.COMPASS, modeLabel, ChatColor.GRAY + "Clic para alternar modo."));

        // Slot 12: Prioridad (1 clic)
        String prioLabel = switch (d.priority) {
            case "MOBS" -> ChatColor.GREEN + "Prioridad: SOLO MOBS";
            case "PLAYERS" -> ChatColor.RED + "Prioridad: SOLO JUGADORES";
            case "ANTIAIR" -> ChatColor.AQUA + "Prioridad: ANTIAÉREO";
            default -> ChatColor.GOLD + "Prioridad: TODO";
        };
        inv.setItem(12, createItem(Material.TARGET, prioLabel, ChatColor.GRAY + "Clic para cambiar prioridad."));

        // Slot 14: Mejoras y Combate
        inv.setItem(14, createItem(Material.ANVIL, ChatColor.AQUA + "" + ChatColor.BOLD + "Mejoras y Combate",
                ChatColor.GRAY + "Nivel actual: " + d.level + " / 5",
                ChatColor.GRAY + "Flechas cargadas: " + d.arrowCount));

        // Slot 16: Retirada por vida baja (1 clic)
        inv.setItem(16, createItem(d.retreatLowHp ? Material.EMERALD : Material.REDSTONE,
                ChatColor.YELLOW + "Retirada (<25% HP): " + (d.retreatLowHp ? ChatColor.GREEN + "SÍ" : ChatColor.RED + "NO"),
                ChatColor.GRAY + "Clic para activar/desactivar."));

        // Slot 19: Blacklist
        inv.setItem(19, createItem(Material.WITHER_SKELETON_SKULL, ChatColor.RED + "Blacklist (Cabezas)",
                ChatColor.GRAY + "Enemigos: " + d.blacklist.size()));

        // Slot 21: Whitelist / Aliados
        inv.setItem(21, createItem(Material.PLAYER_HEAD, ChatColor.GREEN + "Aliados / Whitelist",
                ChatColor.GRAY + "Aliados: " + d.whitelist.size()));

        // Slot 23: Silbato / Llamada de emergencia
        inv.setItem(23, createItem(Material.GOAT_HORN, ChatColor.GOLD + "Llamar Gólem (Silbato)",
                ChatColor.GRAY + "Teletransporta tu gólem junto a ti."));

        // Slot 25: Modo Berserker (solo Iron) o Stats
        if (d.type == EntityType.IRON_GOLEM) {
            inv.setItem(25, createItem(Material.NETHER_STAR, ChatColor.DARK_RED + "" + ChatColor.BOLD + "Modo Berserker",
                    ChatColor.GRAY + "Depósito y activación."));
        } else {
            inv.setItem(25, createItem(Material.PAPER, ChatColor.WHITE + "Estadísticas",
                    ChatColor.GRAY + "Mobs eliminados: " + d.mobKills,
                    ChatColor.GRAY + "Jugadores eliminados: " + d.playerKills));
        }

        // Slot 31: Stats
        inv.setItem(31, createItem(Material.BOOK, ChatColor.LIGHT_PURPLE + "Bajas Totales: " + (d.mobKills + d.playerKills),
                ChatColor.GRAY + "Mobs: " + d.mobKills + " | Jugadores: " + d.playerKills,
                ChatColor.GRAY + "Rango: " + d.range + " bloques"));

        menuGolemId.put(player.getUniqueId(), d.id);
        player.openInventory(inv);
    }

    @EventHandler
    public void onMainMenuClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!event.getView().getTitle().equals(MAIN_MENU_TITLE)) return;
        event.setCancelled(true);

        GolemData d = getMenuGolem(player);
        if (d == null) return;

        switch (event.getRawSlot()) {
            case 10 -> {
                if (d.type == EntityType.IRON_GOLEM) d.mode = d.mode.equals("PATROL") ? "GUARD" : "PATROL";
                else d.mode = d.mode.equals("TURRET") ? "FREE" : "TURRET";
                Entity e = d.activeEntityId != null ? Bukkit.getEntity(d.activeEntityId) : null;
                if (e instanceof LivingEntity le) applyStatsToEntity(le, d);
                saveAllData();
                updateHologramById(d);
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.3f);
                openMainMenu(player, d);
            }
            case 12 -> {
                if (d.type == EntityType.IRON_GOLEM) {
                    d.priority = switch (d.priority) {
                        case "ALL" -> "MOBS";
                        case "MOBS" -> "PLAYERS";
                        default -> "ALL";
                    };
                } else {
                    d.priority = switch (d.priority) {
                        case "ALL" -> "MOBS";
                        case "MOBS" -> "PLAYERS";
                        case "PLAYERS" -> "ANTIAIR";
                        default -> "ALL";
                    };
                }
                saveAllData();
                player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.2f);
                openMainMenu(player, d);
            }
            case 14 -> openUpgradeMenu(player, d);
            case 16 -> {
                d.retreatLowHp = !d.retreatLowHp;
                saveAllData();
                openMainMenu(player, d);
            }
            case 19 -> openPlayerListMenu(player, d, false);
            case 21 -> openPlayerListMenu(player, d, true);
            case 23 -> {
                Entity e = d.activeEntityId != null ? Bukkit.getEntity(d.activeEntityId) : null;
                if (e instanceof LivingEntity le && !le.isDead()) {
                    le.teleport(player.getLocation().add(1, 0.1, 1));
                    player.playSound(player.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.2f);
                    player.sendMessage(ChatColor.GREEN + "[GolemGuard] ¡Gólem llamado a tu posición!");
                }
                player.closeInventory();
            }
            case 25 -> {
                if (d.type == EntityType.IRON_GOLEM) openBerserkMenu(player, d);
            }
        }
    }

    // =========================================================================
    // 5. SUBMENÚ: MEJORAS (NIVEL 1-5, RANGO, REGEN Y MEJORAS DE NIEVE)
    // =========================================================================

    private void openUpgradeMenu(Player player, GolemData d) {
        Inventory inv = Bukkit.createInventory(null, 27, UPGRADE_MENU_TITLE);

        inv.setItem(10, createItem(Material.ANVIL,
                ChatColor.GOLD + "Nivel del Gólem: " + d.level + " / 5",
                ChatColor.GRAY + "Coste subir: 4 Lingotes de Hierro",
                d.type == EntityType.IRON_GOLEM ? ChatColor.YELLOW + "Nv.4: Flechas | Nv.5: Potencial full + Aura" : ChatColor.YELLOW + "Más vida y daño regulado"));

        inv.setItem(11, createItem(Material.SPYGLASS,
                ChatColor.AQUA + "Rango: " + d.range + " bloques",
                ChatColor.GRAY + "Clic izq.: +2 | Clic der.: -2 (6 a 24)"));

        inv.setItem(12, createItem(d.regenUpgrade ? Material.GOLDEN_APPLE : Material.APPLE,
                ChatColor.GREEN + "Regeneración Pasiva: " + (d.regenUpgrade ? "ACTIVA" : "NO"),
                ChatColor.GRAY + "Coste: 2 Oro (cura fuera de combate)"));

        if (d.type == EntityType.SNOW_GOLEM) {
            inv.setItem(14, createItem(d.rainImmune ? Material.HEART_OF_THE_SEA : Material.WATER_BUCKET,
                    ChatColor.AQUA + "Inmune a lluvia/calor: " + (d.rainImmune ? "SÍ" : "NO"),
                    ChatColor.GRAY + "Coste: 1 Diamante"));
            inv.setItem(15, createItem(d.fireSnowball ? Material.BLAZE_POWDER : Material.FLINT_AND_STEEL,
                    ChatColor.RED + "Bolas Ígneas: " + (d.fireSnowball ? "SÍ" : "NO"),
                    ChatColor.GRAY + "Coste: 4 Polvo de Blaze"));
            inv.setItem(16, createItem(d.slowSnowball ? Material.BLUE_ICE : Material.ICE,
                    ChatColor.BLUE + "Bolas Ralentizadoras: " + (d.slowSnowball ? "SÍ" : "NO"),
                    ChatColor.GRAY + "Coste: 4 Hielo"));
        }

        inv.setItem(22, createItem(Material.ARROW, ChatColor.YELLOW + "Volver al panel"));
        menuGolemId.put(player.getUniqueId(), d.id);
        player.openInventory(inv);
    }

    @EventHandler
    public void onUpgradeClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!event.getView().getTitle().equals(UPGRADE_MENU_TITLE)) return;
        event.setCancelled(true);

        GolemData d = getMenuGolem(player);
        if (d == null) return;

        switch (event.getRawSlot()) {
            case 10 -> {
                if (d.level >= 5) return;
                if (player.getGameMode() != GameMode.CREATIVE && !consumeItem(player, Material.IRON_INGOT, 4)) {
                    player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
                    return;
                }
                d.level++;
                Entity e = d.activeEntityId != null ? Bukkit.getEntity(d.activeEntityId) : null;
                if (e instanceof LivingEntity le) {
                    applyStatsToEntity(le, d);
                    updateHologram(le, d);
                }
                player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.4f);
            }
            case 11 -> {
                d.range = event.isRightClick() ? Math.max(6, d.range - 2) : Math.min(24, d.range + 2);
                updateHologramById(d);
            }
            case 12 -> {
                if (!d.regenUpgrade && (player.getGameMode() == GameMode.CREATIVE || consumeItem(player, Material.GOLD_INGOT, 2))) {
                    d.regenUpgrade = true;
                    player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.2f);
                }
            }
            case 14 -> {
                if (d.type == EntityType.SNOW_GOLEM && !d.rainImmune
                        && (player.getGameMode() == GameMode.CREATIVE || consumeItem(player, Material.DIAMOND, 1))) {
                    d.rainImmune = true;
                    player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.5f);
                }
            }
            case 15 -> {
                if (d.type == EntityType.SNOW_GOLEM && !d.fireSnowball
                        && (player.getGameMode() == GameMode.CREATIVE || consumeItem(player, Material.BLAZE_POWDER, 4))) {
                    d.fireSnowball = true;
                    player.playSound(player.getLocation(), Sound.ITEM_FIRECHARGE_USE, 0.8f, 1.2f);
                }
            }
            case 16 -> {
                if (d.type == EntityType.SNOW_GOLEM && !d.slowSnowball
                        && (player.getGameMode() == GameMode.CREATIVE || consumeItem(player, Material.ICE, 4))) {
                    d.slowSnowball = true;
                    player.playSound(player.getLocation(), Sound.BLOCK_GLASS_BREAK, 0.8f, 1.5f);
                }
            }
            case 22 -> {
                openMainMenu(player, d);
                return;
            }
            default -> { return; }
        }
        saveAllData();
        openUpgradeMenu(player, d);
    }

    // =========================================================================
    // 6. SUBMENÚ: MODO BERSERKER (DEPÓSITO + BOTÓN VERDE)
    // =========================================================================

    private void openBerserkMenu(Player player, GolemData d) {
        Inventory inv = Bukkit.createInventory(null, 27, BERSERK_MENU_TITLE);
        inv.setItem(10, createItem(Material.DIAMOND, ChatColor.AQUA + "Diamantes: " + d.depDiamond + " / " + REQ_DIAMONDS));
        inv.setItem(11, createItem(Material.ENDER_EYE, ChatColor.DARK_GREEN + "Ojos de Ender: " + d.depEye + " / " + REQ_EYES));
        inv.setItem(12, createItem(Material.WITHER_SKELETON_SKULL, ChatColor.DARK_GRAY + "Cabeza Wither: " + d.depSkull + " / " + REQ_SKULLS));
        inv.setItem(13, createItem(Material.REDSTONE, ChatColor.RED + "Redstone: " + d.depRedstone + " / " + REQ_REDSTONE));

        boolean ready = d.depDiamond >= REQ_DIAMONDS && d.depEye >= REQ_EYES && d.depSkull >= REQ_SKULLS && d.depRedstone >= REQ_REDSTONE;
        if (activeBerserk.contains(d.id)) {
            inv.setItem(16, createItem(Material.RED_CONCRETE, ChatColor.DARK_RED + "" + ChatColor.BOLD + "BERSERKER ACTIVO"));
        } else {
            inv.setItem(16, createItem(ready ? Material.EMERALD_BLOCK : Material.GRAY_CONCRETE,
                    ready ? ChatColor.GREEN + "" + ChatColor.BOLD + "ACTIVAR BERSERKER" : ChatColor.GRAY + "Faltan materiales"));
        }
        inv.setItem(22, createItem(Material.ARROW, ChatColor.YELLOW + "Volver al panel"));
        menuGolemId.put(player.getUniqueId(), d.id);
        player.openInventory(inv);
    }

    @EventHandler
    public void onBerserkClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!event.getView().getTitle().equals(BERSERK_MENU_TITLE)) return;
        event.setCancelled(true);

        GolemData d = getMenuGolem(player);
        if (d == null) return;

        switch (event.getRawSlot()) {
            case 10 -> d.depDiamond = deposit(player, Material.DIAMOND, d.depDiamond, REQ_DIAMONDS);
            case 11 -> d.depEye = deposit(player, Material.ENDER_EYE, d.depEye, REQ_EYES);
            case 12 -> d.depSkull = deposit(player, Material.WITHER_SKELETON_SKULL, d.depSkull, REQ_SKULLS);
            case 13 -> d.depRedstone = deposit(player, Material.REDSTONE, d.depRedstone, REQ_REDSTONE);
            case 16 -> {
                if (activeBerserk.contains(d.id)) return;
                if (d.depDiamond >= REQ_DIAMONDS && d.depEye >= REQ_EYES && d.depSkull >= REQ_SKULLS && d.depRedstone >= REQ_REDSTONE) {
                    d.depDiamond = d.depEye = d.depSkull = d.depRedstone = 0;
                    saveAllData();
                    player.closeInventory();
                    startBerserker(d, player);
                    return;
                }
            }
            case 22 -> { openMainMenu(player, d); return; }
            default -> { return; }
        }
        saveAllData();
        openBerserkMenu(player, d);
    }

    private void startBerserker(GolemData d, Player activator) {
        Entity e = d.activeEntityId != null ? Bukkit.getEntity(d.activeEntityId) : null;
        if (!(e instanceof LivingEntity golem) || golem.isDead()) return;

        activeBerserk.add(d.id);
        AttributeInstance maxHp = golem.getAttribute(Attribute.MAX_HEALTH);
        if (maxHp != null) { maxHp.setBaseValue(250.0); golem.setHealth(250.0); }
        int ticks = (int) (BERSERK_DURATION_SECONDS * 20);
        golem.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, ticks, 2));
        golem.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, ticks, 1));
        golem.getWorld().strikeLightningEffect(golem.getLocation());
        activator.sendMessage(ChatColor.DARK_RED + "[GolemGuard] ¡MODO BERSERKER ACTIVADO (2 min)!");

        new BukkitRunnable() {
            long elapsed = 0;
            @Override
            public void run() {
                if (golem.isDead() || !golem.isValid()) {
                    activeBerserk.remove(d.id);
                    resetGolemAndScheduleRespawn(d, BERSERK_RESPAWN_SECONDS);
                    cancel();
                    return;
                }
                elapsed++;
                Vector dir = golem.getLocation().getDirection().setY(0).normalize();
                for (int y = 0; y <= 2; y++) {
                    Block front = golem.getLocation().clone().add(dir.clone().multiply(1.3)).add(0, y, 0).getBlock();
                    if (!front.getType().isAir() && !UNBREAKABLE_BLOCKS.contains(front.getType()) && front.getType().getHardness() >= 0) {
                        front.breakNaturally();
                    }
                }
                if (elapsed % TELEPORT_INTERVAL_SECONDS == 0 && golem instanceof Mob m && m.getTarget() != null) {
                    golem.teleport(m.getTarget().getLocation().clone().add(0.5, 0.2, 0.5));
                    golem.getWorld().playSound(golem.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 0.8f);
                }
                if (elapsed >= BERSERK_DURATION_SECONDS) {
                    activeBerserk.remove(d.id);
                    golem.getWorld().strikeLightningEffect(golem.getLocation());
                    golem.getWorld().createExplosion(golem.getLocation(), 4.0f, false, false);
                    golem.setHealth(0.0);
                    Bukkit.broadcastMessage(ChatColor.DARK_RED + "[GolemGuard] El gólem Berserker explotó. Reaparecerá en 1 hora sin mejoras.");
                    resetGolemAndScheduleRespawn(d, BERSERK_RESPAWN_SECONDS);
                    cancel();
                }
            }
        }.runTaskTimer(this, 20L, 20L);
    }

    // =========================================================================
    // 7. SUBMENÚ: BLACKLIST / WHITELIST CON CABEZAS
    // =========================================================================

    private void openPlayerListMenu(Player player, GolemData d, boolean isWhitelist) {
        String title = isWhitelist ? WHITELIST_MENU_TITLE : BLACKLIST_MENU_TITLE;
        Inventory inv = Bukkit.createInventory(null, 54, title);
        Set<UUID> list = isWhitelist ? d.whitelist : d.blacklist;

        Set<UUID> toShow = new LinkedHashSet<>(list);
        for (Player on : Bukkit.getOnlinePlayers()) {
            if (!on.getUniqueId().equals(d.ownerId)) toShow.add(on.getUniqueId());
        }

        int slot = 0;
        for (UUID uid : toShow) {
            if (slot >= 45) break;
            OfflinePlayer op = Bukkit.getOfflinePlayer(uid);
            boolean marked = list.contains(uid);
            ItemStack head = new ItemStack(Material.PLAYER_HEAD);
            SkullMeta meta = (SkullMeta) head.getItemMeta();
            meta.setOwningPlayer(op);
            String prefix = isWhitelist
                    ? (marked ? ChatColor.GREEN + "[ALIADO] " : ChatColor.GRAY + "[NO] ")
                    : (marked ? ChatColor.RED + "[BLACKLIST] " : ChatColor.GREEN + "[PERMITIDO] ");
            meta.setDisplayName(prefix + (op.getName() != null ? op.getName() : "Jugador"));
            meta.getPersistentDataContainer().set(headUuidKey, PersistentDataType.STRING, uid.toString());
            head.setItemMeta(meta);
            inv.setItem(slot++, head);
        }
        inv.setItem(49, createItem(Material.ARROW, ChatColor.YELLOW + "Volver al panel"));
        menuGolemId.put(player.getUniqueId(), d.id);
        player.openInventory(inv);
    }

    @EventHandler
    public void onPlayerListClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        String title = event.getView().getTitle();
        boolean isWhite = title.equals(WHITELIST_MENU_TITLE);
        boolean isBlack = title.equals(BLACKLIST_MENU_TITLE);
        if (!isWhite && !isBlack) return;
        event.setCancelled(true);

        GolemData d = getMenuGolem(player);
        if (d == null) return;
        if (event.getRawSlot() == 49) { openMainMenu(player, d); return; }

        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType() != Material.PLAYER_HEAD || !clicked.hasItemMeta()) return;
        String uStr = clicked.getItemMeta().getPersistentDataContainer().get(headUuidKey, PersistentDataType.STRING);
        if (uStr == null) return;

        UUID uid = UUID.fromString(uStr);
        Set<UUID> list = isWhite ? d.whitelist : d.blacklist;
        if (list.contains(uid)) list.remove(uid);
        else list.add(uid);

        saveAllData();
        openPlayerListMenu(player, d, isWhite);
    }

    // =========================================================================
    // 8. BUCLE PRINCIPAL (COMPORTAMIENTO, DISPARO, FLECHAS, AURA, COFRES)
    // =========================================================================

    private void startMainLoop() {
        new BukkitRunnable() {
            int tick = 0;
            @Override
            public void run() {
                tick++;
                for (GolemData d : golems.values()) {
                    if (d.activeEntityId == null) continue;
                    Entity e = Bukkit.getEntity(d.activeEntityId);
                    if (!(e instanceof Mob golem) || golem.isDead()) continue;

                    World w = golem.getWorld();
                    Location baseLoc = d.getBlockLocation();

                    // Mantener holograma
                    UUID holoId = golemHolograms.get(d.id);
                    if (holoId != null) {
                        Entity h = Bukkit.getEntity(holoId);
                        if (h != null) h.teleport(golem.getLocation().add(0, d.type == EntityType.IRON_GOLEM ? 3.1 : 2.3, 0));
                    }

                    // Recarga automática desde cofre/barril adyacente al bloque base
                    if (tick % 4 == 0 && d.arrowCount == 0 && baseLoc != null) {
                        refillArrowsFromAdjacentContainer(d, baseLoc);
                    }

                    // Regeneración pasiva fuera de combate
                    if (d.regenUpgrade && tick % 3 == 0 && golem.getTarget() == null) {
                        AttributeInstance maxHp = golem.getAttribute(Attribute.MAX_HEALTH);
                        if (maxHp != null && golem.getHealth() < maxHp.getBaseValue()) {
                            golem.setHealth(Math.min(maxHp.getBaseValue(), golem.getHealth() + 2.0));
                        }
                    }

                    // Aura de Resistencia I (Iron Nv.5 en Modo Patrulla)
                    if (d.type == EntityType.IRON_GOLEM && d.level >= 5 && d.mode.equals("PATROL") && baseLoc != null && tick % 3 == 0) {
                        for (Player p : w.getPlayers()) {
                            if ((p.getUniqueId().equals(d.ownerId) || d.whitelist.contains(p.getUniqueId()))
                                    && p.getLocation().distanceSquared(baseLoc) <= d.range * d.range) {
                                p.addPotionEffect(new PotionEffect(PotionEffectType.RESISTANCE, 80, 0, true, false));
                            }
                        }
                    }

                    // Retirada por vida baja (<25%)
                    AttributeInstance maxHp = golem.getAttribute(Attribute.MAX_HEALTH);
                    if (d.retreatLowHp && maxHp != null && golem.getHealth() <= maxHp.getBaseValue() * 0.25 && !activeBerserk.contains(d.id)) {
                        if (baseLoc != null) {
                            golem.setTarget(null);
                            golem.getPathfinder().moveTo(baseLoc.clone().add(0.5, 1, 0.5), 1.3);
                            continue;
                        }
                    }

                    // Movimiento según modo
                    if (d.type == EntityType.IRON_GOLEM && d.mode.equals("GUARD")) {
                        Player owner = Bukkit.getPlayer(d.ownerId);
                        if (owner != null && owner.getWorld().equals(w)) {
                            double dSq = golem.getLocation().distanceSquared(owner.getLocation());
                            if (dSq > 225) golem.teleport(owner.getLocation().add(1, 0.1, 1));
                            else if (dSq > 25 && golem.getTarget() == null) golem.getPathfinder().moveTo(owner.getLocation(), 1.15);
                        }
                    } else if (d.type == EntityType.IRON_GOLEM && d.mode.equals("PATROL") && baseLoc != null) {
                        if (golem.getTarget() == null && golem.getLocation().distanceSquared(baseLoc) > 16) {
                            golem.getPathfinder().moveTo(baseLoc.clone().add(0.5, 1, 0.5), 1.0);
                        }
                    } else if (d.type == EntityType.SNOW_GOLEM && d.mode.equals("TURRET") && baseLoc != null) {
                        Location center = baseLoc.clone().add(0.5, 1.0, 0.5);
                        if (golem.getLocation().distanceSquared(center) > 0.25) golem.teleport(center);
                        golem.getPathfinder().stopPathfinding();
                        AttributeInstance spd = golem.getAttribute(Attribute.MOVEMENT_SPEED);
                        if (spd != null && spd.getBaseValue() != 0.0) spd.setBaseValue(0.0);
                    }

                    // Buscar objetivo según prioridad y rango
                    LivingEntity target = findTarget(golem, d);
                    if (target != null) {
                        golem.setTarget(target);

                        // Disparo de flechas para Gólem de Hierro (desde Nivel 4+)
                        if (d.type == EntityType.IRON_GOLEM && d.level >= 4 && d.arrowCount > 0 && tick % 2 == 0) {
                            fireStoredArrow(golem, target, d);
                        }

                        // Disparo de Gólem de Nieve (Torreta = rápido | Libre = lento) + alternancia Bolas/Flechas
                        if (d.type == EntityType.SNOW_GOLEM) {
                            int interval = d.mode.equals("TURRET") ? 1 : 2;
                            if (tick % interval == 0) {
                                if (d.arrowCount > 0 && d.alternateToggle) {
                                    fireStoredArrow(golem, target, d);
                                } else {
                                    fireCustomSnowball(golem, target, d);
                                }
                                d.alternateToggle = !d.alternateToggle;
                            }
                        }
                    }
                }
            }
        }.runTaskTimer(this, 15L, 15L);
    }

    private LivingEntity findTarget(Mob golem, GolemData d) {
        double rangeSq = d.range * d.range;
        LivingEntity best = null;
        double bestDist = rangeSq;
        World w = golem.getWorld();

        // Jugadores en Blacklist (si la prioridad lo permite)
        if (d.priority.equals("ALL") || d.priority.equals("PLAYERS")) {
            for (Player p : w.getPlayers()) {
                if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) continue;
                if (p.getUniqueId().equals(d.ownerId) || d.whitelist.contains(p.getUniqueId())) continue;
                if (!d.blacklist.contains(p.getUniqueId())) continue;

                double dist = p.getLocation().distanceSquared(golem.getLocation());
                if (dist < bestDist) {
                    bestDist = dist;
                    best = p;
                    sendBlacklistAlert(d, p);
                }
            }
        }

        // Mobs
        if (best == null && (d.priority.equals("ALL") || d.priority.equals("MOBS") || d.priority.equals("ANTIAIR"))) {
            for (Entity near : golem.getNearbyEntities(d.range, 8, d.range)) {
                if (!(near instanceof Monster m) || m.isDead()) continue;
                if (d.priority.equals("ANTIAIR")) {
                    if (!(m instanceof Phantom || m instanceof Ghast || m instanceof Blaze || m instanceof Skeleton || m instanceof Witch)) continue;
                }
                double dist = m.getLocation().distanceSquared(golem.getLocation());
                if (dist < bestDist) {
                    bestDist = dist;
                    best = m;
                }
            }
        }
        return best;
    }

    private void sendBlacklistAlert(GolemData d, Player intruder) {
        long now = System.currentTimeMillis();
        if (now - alertCooldown.getOrDefault(d.id, 0L) < 15000L) return;
        alertCooldown.put(d.id, now);
        Player owner = Bukkit.getPlayer(d.ownerId);
        if (owner != null) {
            owner.sendMessage(ChatColor.RED + "[GolemGuard] ¡Alerta! Tu gólem detectó a " + intruder.getName() + " en tu base.");
        }
    }

    private void fireStoredArrow(LivingEntity golem, LivingEntity target, GolemData d) {
        if (d.arrowCount <= 0) return;
        d.arrowCount--;

        Location from = golem.getEyeLocation();
        Vector dir = target.getEyeLocation().toVector().subtract(from.toVector()).normalize().multiply(2.4);
        Arrow arrow = golem.launchProjectile(Arrow.class, dir);
        arrow.getPersistentDataContainer().set(projGolemKey, PersistentDataType.STRING, d.id);

        // Conservar efectos de poción y encantamientos de la flecha
        if (d.arrowTemplate != null) {
            if (d.arrowTemplate.getItemMeta() instanceof PotionMeta pm) {
                if (pm.hasBasePotionType()) arrow.setBasePotionType(pm.getBasePotionType());
                for (PotionEffect eff : pm.getCustomEffects()) arrow.addCustomEffect(eff, true);
            }
            if (d.arrowTemplate.getEnchantmentLevel(Enchantment.FLAME) > 0) {
                arrow.setFireTicks(120);
            }
        }
        golem.getWorld().playSound(from, Sound.ENTITY_ARROW_SHOOT, 1.0f, 1.1f);
    }

    private void fireCustomSnowball(LivingEntity golem, LivingEntity target, GolemData d) {
        Location from = golem.getEyeLocation();
        Vector dir = target.getEyeLocation().toVector().subtract(from.toVector()).normalize().multiply(2.0);
        Snowball sb = golem.launchProjectile(Snowball.class, dir);
        sb.getPersistentDataContainer().set(projGolemKey, PersistentDataType.STRING, d.id);
        if (d.fireSnowball) sb.setFireTicks(100);
        golem.getWorld().playSound(from, Sound.ENTITY_SNOW_GOLEM_SHOOT, 0.8f, 1.3f);
    }

    private void refillArrowsFromAdjacentContainer(GolemData d, Location baseLoc) {
        for (BlockFace face : ADJACENT_FACES) {
            Block adj = baseLoc.getBlock().getRelative(face);
            if (!(adj.getState() instanceof Container c)) continue;
            Inventory inv = c.getInventory();
            for (int i = 0; i < inv.getSize(); i++) {
                ItemStack it = inv.getItem(i);
                if (it == null) continue;
                if (it.getType() == Material.ARROW || it.getType() == Material.TIPPED_ARROW || it.getType() == Material.SPECTRAL_ARROW) {
                    d.arrowCount += it.getAmount();
                    d.arrowTemplate = it.clone();
                    d.arrowTemplate.setAmount(1);
                    inv.setItem(i, null);
                    return;
                }
            }
        }
    }

    // =========================================================================
    // 9. DAÑO REGULADO, INMUNIDAD A LLUVIA, BAJAS Y RESPAWN (30s)
    // =========================================================================

    @EventHandler
    public void onDamageByGolem(EntityDamageByEntityEvent event) {
        String id = null;
        if (event.getDamager() instanceof Projectile proj) {
            id = proj.getPersistentDataContainer().get(projGolemKey, PersistentDataType.STRING);
        } else {
            id = entityToGolemId.get(event.getDamager().getUniqueId());
        }
        if (id == null) return;
        GolemData d = golems.get(id);
        if (d == null) return;

        // Fuego amigo desactivado para dueño y aliados
        if (event.getEntity() instanceof Player victim) {
            if (victim.getUniqueId().equals(d.ownerId) || d.whitelist.contains(victim.getUniqueId())) {
                event.setCancelled(true);
                return;
            }
            // Daño regulado en PvP (no oneshotea en niveles 1-4)
            if (d.level < 5 && !activeBerserk.contains(d.id)) {
                double maxDmg = (d.type == EntityType.IRON_GOLEM) ? (3.0 + d.level * 2.5) : (1.0 + d.level * 0.8);
                event.setDamage(Math.min(event.getDamage(), maxDmg));
            }
        }

        // Mejoras de Snow Golem en bolas de nieve
        if (d.type == EntityType.SNOW_GOLEM && event.getDamager() instanceof Snowball && event.getEntity() instanceof LivingEntity le) {
            if (d.fireSnowball) le.setFireTicks(60);
            if (d.slowSnowball) le.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 60, 1));
            if (event.getDamage() < 1.0) event.setDamage(1.0 + (d.level * 0.5));
        }

        // Contar bajas
        if (event.getEntity() instanceof LivingEntity le && le.getHealth() - event.getFinalDamage() <= 0) {
            if (le instanceof Player) d.playerKills++;
            else d.mobKills++;
            saveAllData();
        }
    }

    @EventHandler
    public void onRainDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.DROWNING && event.getCause() != EntityDamageEvent.DamageCause.FREEZE) return;
        String id = entityToGolemId.get(event.getEntity().getUniqueId());
        if (id == null) return;
        GolemData d = golems.get(id);
        if (d != null && d.type == EntityType.SNOW_GOLEM && d.rainImmune) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onGolemDeath(EntityDeathEvent event) {
        UUID uid = event.getEntity().getUniqueId();
        String id = entityToGolemId.remove(uid);
        if (id == null) return;
        GolemData d = golems.get(id);
        if (d == null) return;

        d.activeEntityId = null;
        removeHologram(id);

        if (activeBerserk.contains(id)) return; // Berserker gestiona su propio respawn de 1 hora

        // Respawn automático en 30 segundos CONSERVANDO mejoras
        Player owner = Bukkit.getPlayer(d.ownerId);
        if (owner != null) {
            owner.sendMessage(ChatColor.YELLOW + "[GolemGuard] Tu gólem ha caído. Reaparecerá en 30s con todas sus mejoras.");
        }
        new BukkitRunnable() {
            @Override
            public void run() {
                Location bl = d.getBlockLocation();
                if (bl != null && golems.containsKey(d.id)) {
                    spawnGolemFromData(d, bl.clone().add(0.5, 1.0, 0.5));
                }
            }
        }.runTaskLater(this, NORMAL_RESPAWN_SECONDS * 20L);
    }

    private void resetGolemAndScheduleRespawn(GolemData d, long seconds) {
        d.level = 1;
        d.rainImmune = d.fireSnowball = d.slowSnowball = d.regenUpgrade = false;
        d.arrowCount = 0;
        d.arrowTemplate = null;
        saveAllData();
        new BukkitRunnable() {
            @Override
            public void run() {
                Location bl = d.getBlockLocation();
                if (bl != null && golems.containsKey(d.id)) {
                    spawnGolemFromData(d, bl.clone().add(0.5, 1.0, 0.5));
                }
            }
        }.runTaskLater(this, seconds * 20L);
    }

    private void spawnGolemFromData(GolemData d, Location loc) {
        Entity spawned = loc.getWorld().spawnEntity(loc, d.type);
        if (spawned instanceof LivingEntity le) {
            d.activeEntityId = le.getUniqueId();
            entityToGolemId.put(le.getUniqueId(), d.id);
            le.getPersistentDataContainer().set(golemIdKey, PersistentDataType.STRING, d.id);
            le.setRemoveWhenFarAway(false);
            applyStatsToEntity(le, d);
            updateHologram(le, d);
        }
    }

    // =========================================================================
    // UTILIDADES
    // =========================================================================

    private void applyStatsToEntity(LivingEntity le, GolemData d) {
        AttributeInstance hp = le.getAttribute(Attribute.MAX_HEALTH);
        if (hp != null) {
            double val = (d.type == EntityType.IRON_GOLEM ? 100.0 : 20.0) + (d.level - 1) * 25.0;
            hp.setBaseValue(val);
            le.setHealth(Math.min(val, le.getHealth() > 0 ? le.getHealth() : val));
        }
        if (d.type == EntityType.SNOW_GOLEM) {
            AttributeInstance spd = le.getAttribute(Attribute.MOVEMENT_SPEED);
            if (spd != null) {
                spd.setBaseValue(d.mode.equals("TURRET") ? 0.0 : 0.2);
            }
        }
    }

    private void updateHologramById(GolemData d) {
        Entity e = d.activeEntityId != null ? Bukkit.getEntity(d.activeEntityId) : null;
        if (e instanceof LivingEntity le) updateHologram(le, d);
    }

    private void updateHologram(LivingEntity golem, GolemData d) {
        removeHologram(d.id);
        TextDisplay td = (TextDisplay) golem.getWorld().spawnEntity(
                golem.getLocation().add(0, d.type == EntityType.IRON_GOLEM ? 3.1 : 2.3, 0), EntityType.TEXT_DISPLAY);
        td.setText(ChatColor.GOLD + d.ownerName + " | Nv." + d.level
                + "\n" + ChatColor.AQUA + d.mode + ChatColor.GRAY + " | Bajas: " + (d.mobKills + d.playerKills));
        td.setBillboard(Display.Billboard.CENTER);
        td.getPersistentDataContainer().set(holoTagKey, PersistentDataType.BYTE, (byte) 1);
        golemHolograms.put(d.id, td.getUniqueId());
    }

    private void removeHologram(String id) {
        UUID h = golemHolograms.remove(id);
        if (h != null) {
            Entity e = Bukkit.getEntity(h);
            if (e != null) e.remove();
        }
    }

    private boolean isOwnerOrOp(Player p, GolemData d) {
        return p.getUniqueId().equals(d.ownerId) || p.isOp();
    }

    private GolemData getMenuGolem(Player p) {
        String id = menuGolemId.get(p.getUniqueId());
        return id != null ? golems.get(id) : null;
    }

    private int deposit(Player p, Material mat, int cur, int max) {
        int need = max - cur;
        if (need <= 0) return cur;
        int taken = 0;
        ItemStack[] contents = p.getInventory().getContents();
        for (int i = 0; i < contents.length && taken < need; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType() != mat) continue;
            int take = Math.min(need - taken, it.getAmount());
            if (it.getAmount() - take <= 0) p.getInventory().setItem(i, null);
            else it.setAmount(it.getAmount() - take);
            taken += take;
        }
        if (taken > 0) p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 1.0f, 1.2f);
        return cur + taken;
    }

    private boolean consumeItem(Player p, Material mat, int amount) {
        int total = 0;
        for (ItemStack it : p.getInventory().getContents()) {
            if (it != null && it.getType() == mat) total += it.getAmount();
        }
        if (total < amount) return false;
        int rem = amount;
        ItemStack[] contents = p.getInventory().getContents();
        for (int i = 0; i < contents.length && rem > 0; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType() != mat) continue;
            int take = Math.min(rem, it.getAmount());
            if (it.getAmount() - take <= 0) p.getInventory().setItem(i, null);
            else it.setAmount(it.getAmount() - take);
            rem -= take;
        }
        return true;
    }

    private ItemStack createItem(Material mat, String name, String... lore) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(name);
        if (lore.length > 0) meta.setLore(Arrays.asList(lore));
        item.setItemMeta(meta);
        return item;
    }
}
