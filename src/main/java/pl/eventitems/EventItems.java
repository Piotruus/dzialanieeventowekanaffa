package pl.eventitems;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

public final class EventItems extends JavaPlugin implements Listener, TabExecutor {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private NamespacedKey idKey;
    private final Map<String, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, BukkitTask> spins = new HashMap<>();

    /** Aktywny "border" między atakującym a ofiarą. */
    private static final class Session {
        final UUID attacker, victim;
        final boolean hideOthers;
        BukkitTask task;

        Session(UUID attacker, UUID victim, boolean hideOthers) {
            this.attacker = attacker;
            this.victim = victim;
            this.hideOthers = hideOthers;
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        idKey = new NamespacedKey(this, "event_item");
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("eventitem")).setExecutor(this);
        Objects.requireNonNull(getCommand("eventitem")).setTabCompleter(this);
    }

    @Override
    public void onDisable() {
        new ArrayList<>(new HashSet<>(sessions.values())).forEach(this::endSession);
        spins.values().forEach(BukkitTask::cancel);
        spins.clear();
    }

    // ------------------------------------------------------------------ komenda

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length >= 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            sender.sendMessage(msg("messages.reload"));
            return true;
        }
        if (args.length >= 2 && args[0].equalsIgnoreCase("give")) {
            ConfigurationSection s = getConfig().getConfigurationSection("items." + args[1].toLowerCase());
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
            target.getInventory().addItem(buildItem(args[1].toLowerCase(), s))
                    .values().forEach(i -> target.getWorld().dropItem(target.getLocation(), i));
            sender.sendMessage(String.format(msg("messages.given"), args[1], target.getName()));
            return true;
        }
        sender.sendMessage(ChatColor.YELLOW + "/" + label + " give <przedmiot> [gracz] | reload");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.addAll(List.of("give", "reload"));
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

    // ------------------------------------------------------------------ budowanie itemu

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
            try {
                meta.addItemFlags(ItemFlag.valueOf(f.toUpperCase()));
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

    // ------------------------------------------------------------------ logika uderzenia

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player attacker)) return;
        if (!(e.getEntity() instanceof LivingEntity victim)) return;

        ItemStack hand = attacker.getInventory().getItemInMainHand();
        if (hand.getType().isAir() || !hand.hasItemMeta()) return;
        String id = hand.getItemMeta().getPersistentDataContainer().get(idKey, PersistentDataType.STRING);
        if (id == null) return;

        ConfigurationSection s = getConfig().getConfigurationSection("items." + id);
        if (s == null) return;

        boolean isBorder = s.isConfigurationSection("border");
        boolean isSpin = s.isConfigurationSection("spin");

        // border działa tylko na graczy
        if (isBorder && !(victim instanceof Player)) return;
        if (!isBorder && !isSpin) return;

        // cooldown
        String key = attacker.getUniqueId() + ":" + id;
        long now = System.currentTimeMillis();
        long until = cooldowns.getOrDefault(key, 0L);
        if (now < until) {
            double left = (until - now) / 1000.0;
            attacker.sendActionBar(LEGACY.deserialize(String.format(msg("messages.cooldown"), String.format("%.1f", left))));
            return;
        }

        boolean ok = isBorder ? startBorder(attacker, (Player) victim, s) : startSpin(victim, s);
        if (!ok) return;

        int cd = s.getInt("cooldown", 0);
        if (cd > 0) {
            cooldowns.put(key, now + cd * 50L);
            attacker.setCooldown(hand.getType(), cd);
        }

        if (victim instanceof Player vp) {
            sendMessages(vp, s.getConfigurationSection("messages.victim"), s.getBoolean("messages.enabled", true));
        }
        sendMessages(attacker, s.getConfigurationSection("messages.attacker"), s.getBoolean("messages.enabled", true));
        playSound(attacker, victim, s);
    }

    // ------------------------------------------------------------------ KOSA: border

    private boolean startBorder(Player attacker, Player victim, ConfigurationSection s) {
        if (sessions.containsKey(attacker.getUniqueId()) || sessions.containsKey(victim.getUniqueId())) return false;

        int duration = s.getInt("border.duration", 12);
        double size = s.getDouble("border.size", 30);
        boolean hide = s.getBoolean("border.hideOtherPlayers", true);

        WorldBorder border = Bukkit.createWorldBorder();
        border.setCenter(attacker.getLocation());
        border.setSize(size);
        border.setWarningDistance(0);
        border.setWarningTime(0);
        attacker.setWorldBorder(border);
        victim.setWorldBorder(border);

        Session session = new Session(attacker.getUniqueId(), victim.getUniqueId(), hide);
        sessions.put(attacker.getUniqueId(), session);
        sessions.put(victim.getUniqueId(), session);

        if (hide) {
            for (Player p : Bukkit.getOnlinePlayers()) hideFor(session, p);
        }

        applyEffects(attacker, s.getStringList("effects.attacker"), duration);
        applyEffects(victim, s.getStringList("effects.victim"), duration);

        session.task = Bukkit.getScheduler().runTaskLater(this, () -> endSession(session), duration * 20L);
        return true;
    }

    /** Ukrywa gracza p przed uczestnikami sesji (pomija samych uczestników). */
    private void hideFor(Session session, Player p) {
        if (p.getUniqueId().equals(session.attacker) || p.getUniqueId().equals(session.victim)) return;
        Player a = Bukkit.getPlayer(session.attacker);
        Player v = Bukkit.getPlayer(session.victim);
        if (a != null) a.hidePlayer(this, p);
        if (v != null) v.hidePlayer(this, p);
    }

    private void endSession(Session session) {
        if (session.task != null) session.task.cancel();
        sessions.remove(session.attacker);
        sessions.remove(session.victim);

        Player a = Bukkit.getPlayer(session.attacker);
        Player v = Bukkit.getPlayer(session.victim);
        for (Player part : new Player[]{a, v}) {
            if (part == null) continue;
            part.setWorldBorder(null); // wraca border świata
            if (session.hideOthers) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (p != a && p != v) part.showPlayer(this, p);
                }
            }
        }
    }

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

    private Session sessionOf(Player p) {
        return sessions.get(p.getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Session s = sessionOf(e.getPlayer());
        if (s != null) endSession(s);
        BukkitTask t = spins.remove(e.getPlayer().getUniqueId());
        if (t != null) t.cancel();
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Session s = sessionOf(e.getEntity());
        if (s != null) endSession(s);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        // nowy gracz ma być niewidoczny dla osób w trakcie "borderu"
        for (Session s : new HashSet<>(sessions.values())) {
            if (s.hideOthers) hideFor(s, e.getPlayer());
        }
    }

    // ------------------------------------------------------------------ ŁOPATA: spin

    private boolean startSpin(LivingEntity victim, ConfigurationSection s) {
        int duration = s.getInt("spin.duration", 4);
        double spinsPerSecond = s.getDouble("spin.spinsPerSecond", 1);
        float step = (float) (360.0 * spinsPerSecond / 20.0); // obrót na tick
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
        return true;
    }

    // ------------------------------------------------------------------ wiadomości / dźwięki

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

    private void playSound(Player attacker, LivingEntity victim, ConfigurationSection s) {
        if (!s.getBoolean("sounds.enabled", false)) return;
        String name = s.getString("sounds.activation.sound", "");
        if (name.isEmpty()) return;
        NamespacedKey key = NamespacedKey.fromString(name.toLowerCase());
        Sound sound = key == null ? null : Registry.SOUNDS.get(key);
        if (sound == null) return;
        float vol = (float) s.getDouble("sounds.activation.volume", 1.0);
        float pitch = (float) s.getDouble("sounds.activation.pitch", 1.0);
        attacker.playSound(attacker.getLocation(), sound, vol, pitch);
        if (victim instanceof Player vp) vp.playSound(vp.getLocation(), sound, vol, pitch);
    }
}
