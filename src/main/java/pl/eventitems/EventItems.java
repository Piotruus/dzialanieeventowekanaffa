package pl.eventitems;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.EvokerFangs;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.EulerAngle;
import org.bukkit.util.Vector;

import java.util.*;

public final class EventItems extends JavaPlugin implements Listener, TabExecutor {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private NamespacedKey idKey, fangCastKey, fangDamageKey, fangNoSpawnKey;

    private final Map<String, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, BukkitTask> spins = new HashMap<>();
    private final Map<UUID, BukkitTask> poisons = new HashMap<>();
    private final Set<UUID> vanished = new HashSet<>();
    private final Map<UUID, BukkitTask> vanishTasks = new HashMap<>();
    private final Set<ArmorStand> clones = new HashSet<>();
    private final Map<String, Set<UUID>> castHits = new HashMap<>();

    /** Chroni przed pętlą, gdy sami zadajemy obrażenia. */
    private boolean internalDamage = false;

    private record Held(String id, ConfigurationSection cfg) {
    }

    /** Aktywny border: wszyscy członkowie dzielą jeden border. */
    private static final class Session {
        final Set<UUID> members;
        final boolean hideOthers;
        BukkitTask task;
        boolean ended;

        Session(Set<UUID> members, boolean hideOthers) {
            this.members = members;
            this.hideOthers = hideOthers;
        }
    }

    // =================================================================== lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        idKey = new NamespacedKey(this, "event_item");
        fangCastKey = new NamespacedKey(this, "fang_cast");
        fangDamageKey = new NamespacedKey(this, "fang_damage");
        fangNoSpawnKey = new NamespacedKey(this, "fang_nospawn");
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("eventitem")).setExecutor(this);
        Objects.requireNonNull(getCommand("eventitem")).setTabCompleter(this);
    }

    @Override
    public void onDisable() {
        new HashSet<>(sessions.values()).forEach(this::endSession);
        spins.values().forEach(BukkitTask::cancel);
        spins.clear();
        poisons.values().forEach(BukkitTask::cancel);
        poisons.clear();
        vanishTasks.values().forEach(BukkitTask::cancel);
        vanishTasks.clear();
        for (UUID id : new HashSet<>(vanished)) {
            vanished.remove(id);
            Player p = Bukkit.getPlayer(id);
            if (p != null) refreshAll(p);
        }
        new HashSet<>(clones).forEach(ArmorStand::remove);
        clones.clear();
    }

    // =================================================================== komendy

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("gui")) {
            if (sender instanceof Player p) {
                openGui(p);
            } else {
                sender.sendMessage("GUI jest dostępne tylko dla graczy. Użyj: /" + label + " give <przedmiot> <gracz>");
            }
            return true;
        }
        if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            sender.sendMessage(msg("messages.reload"));
            return true;
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("give")) {
            String id = args[1].toLowerCase();
            ConfigurationSection s = getConfig().getConfigurationSection("items." + id);
            if (s == null) {
                sender.sendMessage(msg("messages.noItem"));
                return true;
            }
            Player target = args.length >= 3 ? Bukkit.getPlayerExact(args[2])
                    : (sender instanceof Player p ? p : null);
            if (target == null) {
                sender.sendMessage(ChatColor.RED + "Podaj gracza online.");
                return true;
            }
            target.getInventory().addItem(buildItem(id, s))
                    .values().forEach(i -> target.getWorld().dropItem(target.getLocation(), i));
            sender.sendMessage(String.format(msg("messages.given"), id, target.getName()));
            return true;
        }
        sender.sendMessage(ChatColor.YELLOW + "/" + label + " [gui] | give <przedmiot> [gracz] | reload");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.addAll(List.of("gui", "give", "reload"));
        } else if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            ConfigurationSection items = getConfig().getConfigurationSection("items");
            if (items != null) out.addAll(items.getKeys(false));
        } else if (args.length == 3 && args[0].equalsIgnoreCase("give")) {
            Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
        }
        String last = args[args.length - 1].toLowerCase();
        out.removeIf(s -> !s.toLowerCase().startsWith(last));
        return out;
    }

    // =================================================================== budowanie przedmiotu

    private ItemStack buildItem(String id, ConfigurationSection s) {
        Material mat = Material.valueOf(s.getString("material", "STONE").toUpperCase());
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();

        meta.displayName(component(s.getString("name", id)));
        List<Component> lore = new ArrayList<>();
        for (String line : s.getStringList("lore")) lore.add(component(line));
        meta.lore(lore);

        if (s.contains("customModelData")) meta.setCustomModelData(s.getInt("customModelData"));
        if (s.getBoolean("glow", false)) meta.setEnchantmentGlintOverride(true);
        meta.setUnbreakable(s.getBoolean("unbreakable", false));

        for (String e : s.getStringList("enchantments")) {
            String[] p = e.split(":");
            Enchantment ench = parseEnchant(p[0]);
            if (ench != null) meta.addEnchant(ench, p.length > 1 ? Integer.parseInt(p[1]) : 1, true);
            else getLogger().warning("Nieznane zaklęcie: " + p[0]);
        }
        for (String f : s.getStringList("flags")) {
            String name = f.toUpperCase();
            if (name.equals("HIDE_POTION_EFFECTS")) name = "HIDE_ADDITIONAL_TOOLTIP"; // nowsze wersje
            try {
                meta.addItemFlags(ItemFlag.valueOf(name));
            } catch (IllegalArgumentException ex) {
                getLogger().warning("Nieznana flaga: " + f);
            }
        }
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, id);
        item.setItemMeta(meta);
        return item;
    }

    private Enchantment parseEnchant(String name) {
        String n = name.toLowerCase();
        n = switch (n) {
            case "durability" -> "unbreaking";
            case "dig_speed" -> "efficiency";
            case "damage_all" -> "sharpness";
            case "arrow_damage" -> "power";
            case "arrow_knockback" -> "punch";
            case "loot_bonus_mobs" -> "looting";
            default -> n;
        };
        return Registry.ENCHANTMENT.get(NamespacedKey.minecraft(n));
    }

    private PotionEffectType parseEffect(String name) {
        String n = name.toLowerCase();
        n = switch (n) {
            case "fast_digging" -> "haste";
            case "slow" -> "slowness";
            case "slow_digging" -> "mining_fatigue";
            case "increase_damage" -> "strength";
            case "jump" -> "jump_boost";
            case "confusion" -> "nausea";
            case "damage_resistance" -> "resistance";
            default -> n;
        };
        return Registry.EFFECT.get(NamespacedKey.minecraft(n));
    }

    private Component component(String legacy) {
        return LEGACY.deserialize(legacy).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    private String msg(String path) {
        return ChatColor.translateAlternateColorCodes('&', getConfig().getString(path, ""));
    }

    private Held heldItem(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir() || !hand.hasItemMeta()) return null;
        String id = hand.getItemMeta().getPersistentDataContainer().get(idKey, PersistentDataType.STRING);
        if (id == null) return null;
        ConfigurationSection s = getConfig().getConfigurationSection("items." + id);
        return s == null ? null : new Held(id, s);
    }

    // =================================================================== cooldowny

    private boolean onCooldown(Player p, String id, String action, ConfigurationSection s) {
        Long until = cooldowns.get(p.getUniqueId() + ":" + id + ":" + action);
        long now = System.currentTimeMillis();
        if (until == null || now >= until) return false;
        String text = s.getString("cooldownMessage", getConfig().getString("messages.cooldown", ""))
                .replace("{TIME}", String.format(Locale.US, "%.1f", (until - now) / 1000.0))
                .replace("{PLAYER}", p.getName());
        p.sendActionBar(LEGACY.deserialize(text));
        return true;
    }

    private void startCooldown(Player p, String id, String action, int ticks, Material visual) {
        if (ticks <= 0) return;
        cooldowns.put(p.getUniqueId() + ":" + id + ":" + action, System.currentTimeMillis() + ticks * 50L);
        if (visual != null) p.setCooldown(visual, ticks);
    }

    // =================================================================== uderzenia (Kosa / Łopata / Ołówek / LPM różdżki)

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (internalDamage) return;
        if (e.getDamager() instanceof EvokerFangs fangs) {
            handleFang(e, fangs);
            return;
        }
        if (!(e.getDamager() instanceof Player attacker)) return;
        if (!(e.getEntity() instanceof LivingEntity victim)) return;

        Held h = heldItem(attacker);
        if (h == null) return;
        ConfigurationSection s = h.cfg();
        String type = s.getString("type", "").toUpperCase();

        switch (type) {
            case "WAND" -> {
                e.setCancelled(true);
                useWand(attacker, h, true, victim);
            }
            case "BORDER_HIT" -> {
                if (!(victim instanceof Player vp)) return;
                if (onCooldown(attacker, h.id(), "hit", s)) return;
                ConfigurationSection b = s.getConfigurationSection("border");
                if (b == null) return;
                int duration = b.getInt("duration", 12);
                if (!startBorder(attacker, List.of(attacker, vp), b, duration)) return;
                applyEffects(attacker, s.getStringList("effects.attacker"), duration);
                applyEffects(vp, s.getStringList("effects.victim"), duration);
                startCooldown(attacker, h.id(), "hit", s.getInt("cooldown", 0), s.contains("cooldown")
                        ? attacker.getInventory().getItemInMainHand().getType() : null);
                boolean msgOn = s.getBoolean("messages.enabled", true);
                sendMessages(attacker, s.getConfigurationSection("messages.attacker"), msgOn);
                sendMessages(vp, s.getConfigurationSection("messages.victim"), msgOn);
                playSection(attacker.getLocation(), s.getConfigurationSection("sounds.activation"),
                        s.getBoolean("sounds.enabled", false));
            }
            case "SPIN_HIT" -> {
                if (onCooldown(attacker, h.id(), "hit", s)) return;
                startSpin(victim, s);
                startCooldown(attacker, h.id(), "hit", s.getInt("cooldown", 0),
                        attacker.getInventory().getItemInMainHand().getType());
                sendMessages(attacker, s.getConfigurationSection("messages.attacker"), true);
                if (victim instanceof Player vp) sendMessages(vp, s.getConfigurationSection("messages.victim"), true);
                playSection(attacker.getLocation(), s.getConfigurationSection("sounds.activation"),
                        s.getBoolean("sounds.enabled", false));
            }
            case "POISON_HIT" -> {
                if (onCooldown(attacker, h.id(), "hit", s)) return;
                if (!canDamage(victim)) return;
                e.setDamage(0.0); // zamiast tego true damage z configu (knockback zostaje)
                trueDamage(victim, s.getDouble("damage", 0.0), attacker);
                startPoison(victim, attacker, s);
                applyMapEffects(victim, s.getMapList("effects"));
                startCooldown(attacker, h.id(), "hit", s.getInt("cooldown", 0),
                        attacker.getInventory().getItemInMainHand().getType());
                sendMessages(attacker, s.getConfigurationSection("messages.hitter"), true);
                if (victim instanceof Player vp) sendMessages(vp, s.getConfigurationSection("messages.target"), true);
                ConfigurationSection hit = s.getConfigurationSection("messages.hit");
                if (hit != null) playSection(victim.getLocation(), hit, hit.getBoolean("enabled", false));
            }
            default -> {
            }
        }
    }

    private boolean canDamage(LivingEntity victim) {
        if (victim.isInvulnerable()) return false;
        if (victim instanceof Player p) {
            return p.getGameMode() != GameMode.CREATIVE && p.getGameMode() != GameMode.SPECTATOR;
        }
        return true;
    }

    /** Obrażenia ignorujące zbroję. Wykonywane tick później, żeby nie mieszać się w trwającym evencie. */
    private void trueDamage(LivingEntity victim, double amount, Player source) {
        if (amount <= 0) return;
        Bukkit.getScheduler().runTask(this, () -> {
            if (!victim.isValid() || victim.isDead()) return;
            double health = victim.getHealth();
            if (health - amount <= 0) {
                internalDamage = true;
                try {
                    if (source != null) victim.damage(1_000_000.0, source);
                    else victim.damage(1_000_000.0);
                } finally {
                    internalDamage = false;
                }
            } else {
                victim.setHealth(health - amount);
                victim.playHurtAnimation(0f);
            }
        });
    }

    // =================================================================== efekty

    private void applyEffects(Player player, List<String> list, int defaultSeconds) {
        for (String e : list) {
            String[] p = e.split(":");
            PotionEffectType type = parseEffect(p[0]);
            if (type == null) {
                getLogger().warning("Nieznany efekt: " + p[0]);
                continue;
            }
            int amp = p.length > 1 ? Integer.parseInt(p[1]) : 0;
            int sec = p.length > 2 ? Integer.parseInt(p[2]) : defaultSeconds;
            player.addPotionEffect(new PotionEffect(type, sec * 20, amp, false, true, true));
        }
    }

    private void applyMapEffects(LivingEntity target, List<Map<?, ?>> list) {
        for (Map<?, ?> m : list) {
            PotionEffectType type = parseEffect(String.valueOf(m.get("type")));
            if (type == null) {
                getLogger().warning("Nieznany efekt: " + m.get("type"));
                continue;
            }
            int sec = m.get("duration") instanceof Number n ? n.intValue() : 5;
            int amp = m.get("amplifier") instanceof Number n ? n.intValue() : 0;
            boolean particles = !(m.get("particles") instanceof Boolean b) || b;
            boolean ambient = m.get("ambient") instanceof Boolean b && b;
            target.addPotionEffect(new PotionEffect(type, sec * 20, amp, ambient, particles, true));
        }
    }


    // =================================================================== OŁÓWEK: trucizna

    /** Co sekundę zabiera damagePerSecond HP (true damage) przez duration sekund. */
    private void startPoison(LivingEntity victim, Player source, ConfigurationSection s) {
        ConfigurationSection c = s.getConfigurationSection("poison");
        if (c == null) return;
        int seconds = c.getInt("duration", 10);
        double dmg = c.getDouble("damagePerSecond", 1.0);
        boolean canKill = c.getBoolean("canKill", true);

        BukkitTask old = poisons.remove(victim.getUniqueId());
        if (old != null) old.cancel();

        BukkitTask task = new BukkitRunnable() {
            int left = seconds;

            @Override
            public void run() {
                if (!victim.isValid() || victim.isDead() || left-- <= 0) {
                    poisons.remove(victim.getUniqueId());
                    cancel();
                    return;
                }
                double amount = canKill ? dmg : Math.min(dmg, victim.getHealth() - 1.0);
                if (amount > 0 && canDamage(victim)) trueDamage(victim, amount, source);
            }
        }.runTaskTimer(this, 20L, 20L);
        poisons.put(victim.getUniqueId(), task);
    }

    // =================================================================== BORDER (tylko Kosa)

    private boolean startBorder(Player center, Collection<Player> players, ConfigurationSection b, int duration) {
        for (Player p : players) if (sessions.containsKey(p.getUniqueId())) return false;

        WorldBorder border = Bukkit.createWorldBorder();
        border.setCenter(center.getLocation());
        border.setSize(b.getDouble("size", 30));
        border.setWarningDistance(0);
        border.setWarningTime(0);

        Set<UUID> ids = new HashSet<>();
        for (Player p : players) ids.add(p.getUniqueId());
        Session session = new Session(ids, b.getBoolean("hideOtherPlayers", false));

        for (Player p : players) {
            sessions.put(p.getUniqueId(), session);
            p.setWorldBorder(border);
        }
        if (session.hideOthers) for (Player p : players) refreshAll(p);

        session.task = Bukkit.getScheduler().runTaskLater(this, () -> endSession(session), duration * 20L);
        return true;
    }

    private void endSession(Session session) {
        if (session.ended) return;
        session.ended = true;
        if (session.task != null) session.task.cancel();
        for (UUID id : session.members) sessions.remove(id);
        for (UUID id : session.members) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            p.setWorldBorder(null); // wraca border świata
            refreshAll(p);
        }
    }

    // =================================================================== widoczność graczy

    private boolean shouldHide(Player viewer, Player target) {
        if (viewer.equals(target)) return false;
        if (vanished.contains(target.getUniqueId())) return true;
        Session s = sessions.get(viewer.getUniqueId());
        return s != null && s.hideOthers && !s.members.contains(target.getUniqueId());
    }

    private void refresh(Player viewer, Player target) {
        if (shouldHide(viewer, target)) viewer.hidePlayer(this, target);
        else viewer.showPlayer(this, target);
    }

    private void refreshAll(Player p) {
        for (Player o : Bukkit.getOnlinePlayers()) {
            if (o.equals(p)) continue;
            refresh(p, o);
            refresh(o, p);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        refreshAll(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        Session s = sessions.get(p.getUniqueId());
        if (s != null) endSession(s);
        BukkitTask t = spins.remove(p.getUniqueId());
        if (t != null) t.cancel();
        BukkitTask v = vanishTasks.remove(p.getUniqueId());
        if (v != null) v.cancel();
        vanished.remove(p.getUniqueId());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player p = e.getEntity();
        Session s = sessions.get(p.getUniqueId());
        if (s != null) endSession(s);
        BukkitTask v = vanishTasks.remove(p.getUniqueId());
        if (v != null) v.cancel();
        if (vanished.remove(p.getUniqueId())) refreshAll(p);
    }

    // =================================================================== ŁOPATA: spin

    private void startSpin(LivingEntity victim, ConfigurationSection s) {
        int duration = s.getInt("spin.duration", 4);
        double spinsPerSecond = s.getDouble("spin.spinsPerSecond", 1);
        float step = (float) (360.0 * spinsPerSecond / 20.0);
        int totalTicks = duration * 20;

        BukkitTask old = spins.remove(victim.getUniqueId());
        if (old != null) old.cancel();

        BukkitTask task = new BukkitRunnable() {
            int ticks = 0;

            @Override
            public void run() {
                if (!victim.isValid() || ticks++ >= totalTicks) {
                    spins.remove(victim.getUniqueId());
                    cancel();
                    return;
                }
                Location l = victim.getLocation();
                victim.setRotation(l.getYaw() + step, l.getPitch());
            }
        }.runTaskTimer(this, 0L, 1L);
        spins.put(victim.getUniqueId(), task);
    }

    // =================================================================== RÓŻDŻKA ILUZJONISTY

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        Action a = e.getAction();
        if (a == Action.PHYSICAL) return;
        Held h = heldItem(e.getPlayer());
        if (h == null || !h.cfg().getString("type", "").equalsIgnoreCase("WAND")) return;
        e.setCancelled(true); // bez kopania / orania ziemi motyką
        boolean left = a == Action.LEFT_CLICK_AIR || a == Action.LEFT_CLICK_BLOCK;
        LivingEntity target = null;
        // LPM w gracza = uderzenie (niezależnie od kolejności eventów)
        if (left && e.getPlayer().getTargetEntity(4) instanceof LivingEntity le) target = le;
        useWand(e.getPlayer(), h, left, target);
    }

    private void useWand(Player p, Held h, boolean left, LivingEntity target) {
        ConfigurationSection s = h.cfg();
        if (s.getBoolean("regions.disabledInSpawn", false) && inSpawn(p.getLocation())) return;

        String action = left ? "lpm" : "ppm";
        if (onCooldown(p, h.id(), action, s)) return;
        startCooldown(p, h.id(), action, s.getInt(left ? "leftClickCooldown" : "rightClickCooldown", 0), null);

        if (left) {
            String cast = castFangs(p, s);
            // uderzenie różdżką w gracza: hitDamage (domyślnie 12 HP = 6 serc)
            if (target != null && canDamage(target)) {
                if (cast != null) castHits.get(cast).add(target.getUniqueId()); // Szczęki nie biją drugi raz
                boolean protectedSpawn = s.getBoolean("regions.evokerFangsNoDamageInSpawn", false)
                        && inSpawn(target.getLocation());
                if (!protectedSpawn) trueDamage(target, s.getDouble("hitDamage", 12.0), p);
            }
            sendMessages(p, s.getConfigurationSection("messages.evokerFangs"), true);
            playSection(p.getLocation(), s.getConfigurationSection("sounds.lpm"), s.getBoolean("sounds.lpm.enabled", false));
        } else {
            vanish(p, s);
            spawnClone(p, s);
            sendMessages(p, s.getConfigurationSection("messages.invisibility"), true);
            playSection(p.getLocation(), s.getConfigurationSection("sounds.ppm"), s.getBoolean("sounds.ppm.enabled", false));
        }
    }

    // ---- LPM: Szczęki Evokera

    private String castFangs(Player p, ConfigurationSection s) {
        ConfigurationSection f = s.getConfigurationSection("evokerFangs");
        if (f == null) return null;
        int waves = f.getInt("waves", 3);
        int per = f.getInt("fangsPerWave", 3);
        int delay = f.getInt("delayBetweenWaves", 5);
        double dist = f.getDouble("distanceBetweenWaves", 2.0);
        double dmg = f.getDouble("damage", 12.0);
        boolean noSpawn = s.getBoolean("regions.evokerFangsNoDamageInSpawn", false);

        Location origin = p.getLocation();
        Vector flat = origin.getDirection().setY(0);
        if (flat.lengthSquared() < 1e-4) flat = new Vector(0, 0, 1);
        final Vector dir = flat.normalize();
        final Vector side = new Vector(-dir.getZ(), 0, dir.getX());

        String cast = UUID.randomUUID().toString();
        castHits.put(cast, new HashSet<>());
        Bukkit.getScheduler().runTaskLater(this, () -> castHits.remove(cast), (long) waves * delay + 100L);

        for (int w = 0; w < waves; w++) {
            final int wave = w;
            Bukkit.getScheduler().runTaskLater(this, () -> {
                for (int i = 0; i < per; i++) {
                    double off = i - (per - 1) / 2.0;
                    Location base = origin.clone()
                            .add(dir.clone().multiply(dist * (wave + 1)))
                            .add(side.clone().multiply(off));
                    Location loc = ground(base);
                    loc.setYaw(origin.getYaw());
                    loc.setPitch(0);
                    origin.getWorld().spawn(loc, EvokerFangs.class, fang -> {
                        fang.setOwner(p);
                        PersistentDataContainer pdc = fang.getPersistentDataContainer();
                        pdc.set(fangCastKey, PersistentDataType.STRING, cast);
                        pdc.set(fangDamageKey, PersistentDataType.DOUBLE, dmg);
                        pdc.set(fangNoSpawnKey, PersistentDataType.BYTE, (byte) (noSpawn ? 1 : 0));
                    });
                }
            }, (long) w * delay);
        }
        return cast;
    }

    /** Vanilla zadaje 6 dmg - anulujemy to i dajemy własne true damage (raz na gracza na rzut). */
    private void handleFang(EntityDamageByEntityEvent e, EvokerFangs fangs) {
        PersistentDataContainer pdc = fangs.getPersistentDataContainer();
        String cast = pdc.get(fangCastKey, PersistentDataType.STRING);
        if (cast == null) return;
        e.setCancelled(true);

        if (!(e.getEntity() instanceof LivingEntity victim)) return;
        Set<UUID> hits = castHits.get(cast);
        if (hits == null || !canDamage(victim)) return;
        Byte noSpawn = pdc.get(fangNoSpawnKey, PersistentDataType.BYTE);
        if (noSpawn != null && noSpawn == 1 && inSpawn(victim.getLocation())) return;
        if (!hits.add(victim.getUniqueId())) return;

        Double dmg = pdc.get(fangDamageKey, PersistentDataType.DOUBLE);
        Player source = fangs.getOwner() instanceof Player pl ? pl : null;
        trueDamage(victim, dmg == null ? 12.0 : dmg, source);
    }

    // ---- PPM: niewidzialność + klon

    private void vanish(Player p, ConfigurationSection s) {
        int dur = s.getInt("invisibility.duration", 4);
        UUID id = p.getUniqueId();
        BukkitTask old = vanishTasks.remove(id);
        if (old != null) old.cancel();

        vanished.add(id);
        refreshAll(p);
        p.addPotionEffect(new PotionEffect(PotionEffectType.INVISIBILITY, dur * 20, 0, false, false, false));

        vanishTasks.put(id, Bukkit.getScheduler().runTaskLater(this, () -> {
            vanishTasks.remove(id);
            if (!vanished.remove(id)) return;
            if (p.isOnline()) {
                refreshAll(p);
                sendMessages(p, s.getConfigurationSection("messages.visibility_restored"), true);
            }
        }, dur * 20L));
    }

    private void spawnClone(Player p, ConfigurationSection s) {
        ConfigurationSection c = s.getConfigurationSection("clone");
        if (c == null) return;
        int ticks = c.getInt("runDuration", 4) * 20;
        double speed = c.getDouble("speed", 0.3);
        boolean stationary = c.getBoolean("stationary", false);

        Location start = p.getLocation().clone();
        start.setPitch(0);
        Vector flat = start.getDirection().setY(0);
        if (flat.lengthSquared() < 1e-4) flat = new Vector(0, 0, 1);
        final Vector dir = flat.normalize();

        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta sm = (SkullMeta) head.getItemMeta();
        sm.setOwningPlayer(p);
        head.setItemMeta(sm);

        ArmorStand stand = p.getWorld().spawn(start, ArmorStand.class, a -> {
            a.setArms(true);
            a.setBasePlate(false);
            a.setGravity(false);
            a.setInvulnerable(true);
            a.setPersistent(false);
            a.customName(Component.text(p.getName()));
            a.setCustomNameVisible(true);
            EntityEquipment eq = a.getEquipment();
            eq.setHelmet(head);
            eq.setChestplate(p.getInventory().getChestplate());
            eq.setLeggings(p.getInventory().getLeggings());
            eq.setBoots(p.getInventory().getBoots());
            eq.setItemInMainHand(p.getInventory().getItemInMainHand().clone());
            eq.setItemInOffHand(p.getInventory().getItemInOffHand().clone());
        });
        clones.add(stand);

        new BukkitRunnable() {
            int t = 0;

            @Override
            public void run() {
                if (!stand.isValid() || t++ >= ticks) {
                    removeClone(stand);
                    cancel();
                    return;
                }
                if (!stationary) {
                    Location cur = stand.getLocation();
                    Location next = ground(cur.clone().add(dir.clone().multiply(speed)));
                    if (!next.getBlock().isPassable() || !next.clone().add(0, 1, 0).getBlock().isPassable()) {
                        removeClone(stand);
                        cancel();
                        return;
                    }
                    next.setYaw(cur.getYaw());
                    next.setPitch(0);
                    stand.teleport(next);

                    double swing = Math.sin(t * 0.6) * 0.8;
                    stand.setRightLegPose(new EulerAngle(swing, 0, 0));
                    stand.setLeftLegPose(new EulerAngle(-swing, 0, 0));
                    stand.setRightArmPose(new EulerAngle(-swing, 0, 0));
                    stand.setLeftArmPose(new EulerAngle(swing, 0, 0));
                }
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    private void removeClone(ArmorStand stand) {
        clones.remove(stand);
        if (stand.isValid()) {
            stand.getWorld().spawnParticle(Particle.CLOUD, stand.getLocation().add(0, 1, 0), 20, 0.3, 0.5, 0.3, 0.02);
            stand.remove();
        }
    }

    /** Dopasowuje wysokość do terenu (wchodzi na 2 bloki w górę, schodzi do 3 w dół). */
    private Location ground(Location l) {
        Location r = l.clone();
        for (int i = 0; i < 2 && !r.getBlock().isPassable(); i++) r.add(0, 1, 0);
        for (int i = 0; i < 3 && r.clone().add(0, -1, 0).getBlock().isPassable(); i++) r.add(0, -1, 0);
        return r;
    }

    private boolean inSpawn(Location l) {
        Location sp = l.getWorld().getSpawnLocation();
        int r = getConfig().getInt("spawnRadius", -1);
        if (r < 0) r = Bukkit.getSpawnRadius();
        return Math.abs(l.getX() - sp.getX()) <= r && Math.abs(l.getZ() - sp.getZ()) <= r;
    }


    // =================================================================== GUI

    private static final class EventGui implements InventoryHolder {
        final Map<Integer, String> slots = new HashMap<>();
        int closeSlot = -1;
        int reloadSlot = -1;
        Inventory inventory;

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private void openGui(Player p) {
        ConfigurationSection items = getConfig().getConfigurationSection("items");
        List<String> ids = items == null ? new ArrayList<>() : new ArrayList<>(items.getKeys(false));
        if (ids.size() > 28) ids = ids.subList(0, 28);
        int n = ids.size();

        // 3 rzędy dla <=7 przedmiotów (jeden środkowy rząd), inaczej siatka 7 kolumn
        int rows = n <= 7 ? 3 : Math.min(6, (int) Math.ceil(n / 7.0) + 2);
        int size = rows * 9;

        EventGui holder = new EventGui();
        Inventory inv = Bukkit.createInventory(holder, size, LEGACY.deserialize(getConfig().getString("gui.title", "&8Przedmioty eventowe")));
        holder.inventory = inv;

        // tło
        Material fillerMat = Material.matchMaterial(getConfig().getString("gui.filler", "GRAY_STAINED_GLASS_PANE"));
        ItemStack filler = new ItemStack(fillerMat == null ? Material.GRAY_STAINED_GLASS_PANE : fillerMat);
        ItemMeta fm = filler.getItemMeta();
        fm.displayName(Component.text(" "));
        filler.setItemMeta(fm);
        for (int i = 0; i < size; i++) inv.setItem(i, filler);

        // przedmioty
        String clickLore = getConfig().getString("gui.clickLore", "&eKliknij, aby odebrać przedmiot");
        for (int i = 0; i < n; i++) {
            String id = ids.get(i);
            ConfigurationSection s = items.getConfigurationSection(id);
            if (s == null) continue;
            int slot;
            if (n <= 7) {
                slot = 9 + (9 - n) / 2 + i;
            } else {
                slot = 9 + (i / 7) * 9 + 1 + (i % 7);
            }
            ItemStack display = buildItem(id, s);
            ItemMeta meta = display.getItemMeta();
            List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
            lore.add(Component.empty());
            lore.add(component(clickLore));
            meta.lore(lore);
            meta.getPersistentDataContainer().remove(idKey); // podgląd nie jest prawdziwym przedmiotem
            display.setItemMeta(meta);
            inv.setItem(slot, display);
            holder.slots.put(slot, id);
        }

        // przyciski
        holder.closeSlot = size - 5;
        inv.setItem(holder.closeSlot, namedItem(Material.BARRIER, "&cZamknij"));
        holder.reloadSlot = size - 1;
        inv.setItem(holder.reloadSlot, namedItem(Material.BOOK, "&aPrzeładuj config"));

        p.openInventory(inv);
    }

    private ItemStack namedItem(Material m, String name) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(component(name));
        it.setItemMeta(meta);
        return it;
    }

    @EventHandler
    public void onGuiClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof EventGui gui)) return;
        e.setCancelled(true); // nic nie wolno wynosić ani wkładać
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        if (!p.hasPermission("eventitems.admin")) {
            p.closeInventory();
            return;
        }

        int slot = e.getSlot();
        if (slot == gui.closeSlot) {
            p.closeInventory();
            return;
        }
        if (slot == gui.reloadSlot) {
            reloadConfig();
            p.sendMessage(msg("messages.guiReload"));
            Bukkit.getScheduler().runTask(this, () -> openGui(p));
            return;
        }
        String id = gui.slots.get(slot);
        if (id == null) return;
        ConfigurationSection s = getConfig().getConfigurationSection("items." + id);
        if (s == null) return;

        p.getInventory().addItem(buildItem(id, s))
                .values().forEach(i -> p.getWorld().dropItem(p.getLocation(), i));
        p.sendMessage(String.format(msg("messages.taken"), id));
        p.playSound(p.getLocation(), Sound.ENTITY_ITEM_PICKUP, 0.6f, 1.2f);
    }

    @EventHandler
    public void onGuiDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof EventGui) e.setCancelled(true);
    }

    // =================================================================== wiadomości / dźwięki

    private void sendMessages(Player p, ConfigurationSection m, boolean enabled) {
        if (m == null || !enabled) return;
        String title = m.getString("title", "");
        String sub = m.getString("subtitle", "");
        String chat = m.getString("chatMessage", "");
        if (!title.isEmpty() || !sub.isEmpty()) {
            p.showTitle(Title.title(LEGACY.deserialize(title), LEGACY.deserialize(sub)));
        }
        if (!chat.isEmpty()) p.sendMessage(LEGACY.deserialize(chat));
    }

    private void playSection(Location loc, ConfigurationSection sec, boolean enabled) {
        if (sec == null || !enabled) return;
        Sound sound = resolveSound(sec.getString("sound", ""));
        if (sound == null) return;
        loc.getWorld().playSound(loc, sound, (float) sec.getDouble("volume", 1.0), (float) sec.getDouble("pitch", 1.0));
    }

    /** Przyjmuje ENTITY_SPLASH_POTION_BREAK oraz entity.splash_potion.break. */
    private Sound resolveSound(String name) {
        if (name == null || name.isBlank()) return null;
        try {
            if (name.contains(".") || name.contains(":")) {
                NamespacedKey key = NamespacedKey.fromString(name.toLowerCase());
                return key == null ? null : Registry.SOUNDS.get(key);
            }
            return (Sound) Sound.class.getField(name.toUpperCase()).get(null);
        } catch (ReflectiveOperationException | ClassCastException ex) {
            getLogger().warning("Nieznany dźwięk: " + name);
            return null;
        }
    }
}
