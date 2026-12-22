package io.github.rokeydoess.justjobs;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public final class JustJobsPlugin extends JavaPlugin {
    private static final String COMPATIBLE_DISPLAY_KEY = "small-reward-quantity";
    private static final String COMPATIBLE_ECONOMY_KEY = "currency-symbol";
    private YamlConfiguration settings;
    private BigDecimal payoutMultiplier = BigDecimal.ONE;
    private BigDecimal levelBonusPerLevel = new BigDecimal("0.5");
    private TimeDisplay timeDisplay = new TimeDisplay(12);
    private JobRegistry registry;
    private DataStore store;
    private ExecutorService worker;
    private final Map<UUID, PlayerProfile> players = new HashMap<>();
    private final Map<String, Long> pvpPairs = new HashMap<>();
    private final Map<UUID, Display> bars = new HashMap<>();
    private final BossBarCooldowns barCooldowns = new BossBarCooldowns();
    private final LevelUpMessages levelMessages = new LevelUpMessages();
    private final Set<UUID> paying = new HashSet<>();
    private final Set<UUID> dirty = new HashSet<>();
    private final Map<String, Long> dirtyPairs = new HashMap<>();
    private final Set<UUID> payoutQueue = new java.util.LinkedHashSet<>();
    private final Set<UUID> unpaid = new HashSet<>();
    private final List<BukkitTask> scheduled = new ArrayList<>();
    private volatile boolean storageFailed;
    private JobsMenu menus;
    private RecordsMenu records;
    private VaultPayments economy;
    private Boolean economyAvailable;
    private NaturalBlocks natural;
    private ActivityListener activities;
    private WorkstationListener workstations;
    private ProcessingListener processing;
    private long lastPrune;
    private boolean closing;
    private boolean paymentBatchInFlight;
    private long paydayBoundary;
    private Diagnostics diagnostics;
    private final Map<UUID, BigDecimal> reservedAmounts = new HashMap<>();
    private final Set<UUID> reservedBonuses = new HashSet<>();
    private record Display(BossBar bar, String job, long shown, long expires) { }

    @Override public void onEnable() {
        try {
            saveDefaultConfig();
            if (!new File(getDataFolder(), "jobs.yml").exists()) saveResource("jobs.yml", false);
            loadSettings();
            store = new DataStore(getDataFolder().toPath().resolve("jobs.db"));
            players.putAll(store.load());
            pvpPairs.putAll(store.loadPairs());
            int recovered = store.recoverInterrupted(players);
            players.values().stream().filter(p -> p.pending.signum() > 0).forEach(p -> unpaid.add(p.id));
            if (recovered > 0) getLogger().info("Automatically restored " + recovered + " interrupted payout(s) for retry.");
            worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("JustJobs-storage").factory());
            natural = new NaturalBlocks(this);
            menus = new JobsMenu(this);
            records = new RecordsMenu(this, menus);
            activities = new ActivityListener(this, natural);
            diagnostics = new Diagnostics(getLogger());
            getServer().getPluginManager().registerEvents(natural, this);
            getServer().getPluginManager().registerEvents(activities, this);
            getServer().getPluginManager().registerEvents(new BossRewards(this), this);
            getServer().getPluginManager().registerEvents(new CraftingListener(this), this);
            workstations = new WorkstationListener(this);
            getServer().getPluginManager().registerEvents(workstations, this);
            processing = new ProcessingListener(this);
            getServer().getPluginManager().registerEvents(processing, this);
            getServer().getPluginManager().registerEvents(new AdditionalActivities(this, natural), this);
            getServer().getPluginManager().registerEvents(menus, this);
            getServer().getPluginManager().registerEvents(records, this);
            refreshEconomy();
            scheduleTasks();
            queueUnpaid();
            getLogger().info("Enabled " + registry.jobs().size() + " automatic jobs.");
        } catch (Exception | LinkageError e) {
            getLogger().log(Level.SEVERE, "Could not start JustJobs: " + e.getMessage(), e);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    public void loadSettings() throws Exception {
        ConfigFiles.recover(getDataFolder().toPath());
        var next = new YamlConfiguration();
        next.options().parseComments(true);
        next.load(new File(getDataFolder(), "config.yml"));
        for (String section : List.of("economy", "feedback", "display", "storage", "progression", "rules", "development"))
            if (next.contains(section) && !next.isConfigurationSection(section)) throw new IllegalArgumentException(section + " must be a section");
        boolean retunedCurve = ConfigUpgrade.settings(next);
        YamlConfiguration defaults;
        try (var reader = new java.io.InputStreamReader(getResource("config.yml"), java.nio.charset.StandardCharsets.UTF_8)) {
            defaults = YamlConfiguration.loadConfiguration(reader);
        }
        for (String key : defaults.getKeys(true)) if (!defaults.isConfigurationSection(key) && !next.contains(key)) next.set(key, defaults.get(key));
        for (String key : defaults.getKeys(true)) if (next.getComments(key).isEmpty()) next.setComments(key, defaults.getComments(key));
        ConfigValues.keys(next, Set.of("config-version", "economy", "feedback", "display", "storage", "progression", "rules", "development"));
        for (String section : List.of("economy", "feedback", "display", "storage", "progression", "rules", "development")) {
            if (!next.isConfigurationSection(section)) throw new IllegalArgumentException(section + " must be a section");
            Set<String> allowed = defaults.getConfigurationSection(section).getKeys(false);
            if (section.equals("display")) {
                allowed = new HashSet<>(allowed);
                allowed.add(COMPATIBLE_DISPLAY_KEY);
            }
            if (section.equals("economy")) {
                allowed = new HashSet<>(allowed);
                allowed.add(COMPATIBLE_ECONOMY_KEY);
            }
            ConfigValues.keys(next.getConfigurationSection(section), allowed);
        }
        for (String key : List.of("storage.autosave-seconds", "economy.payout-interval-seconds", "feedback.boss-bar-seconds", "rules.travel-sample-ticks", "rules.pvp-pair-cooldown-seconds"))
            ConfigValues.integer(next, key, defaults.getLong(key), 1, 86400);
        for (String key : List.of("economy.whole-number-payouts", "economy.payout-chat", "economy.payday-enabled", "feedback.payday-chat", "feedback.payday-chat-default", "feedback.bonus-chat", "feedback.level-up-chat", "feedback.level-up-chat-default", "feedback.boss-bar", "rules.reward-spawner-mobs", "development.verbose-logging"))
            ConfigValues.bool(next, key, defaults.getBoolean(key));
        ConfigValues.integer(next, "economy.payday-interval-minutes", 60, 1, 1440);
        ConfigValues.integer(next, "development.summary-interval-seconds", 300, 10, 3600);
        ConfigValues.money(next, "economy.hourly-income-limit-per-job", new BigDecimal("50"));
        var nextPayoutMultiplier = ConfigValues.money(next, "economy.payout-multiplier", BigDecimal.ONE);
        ConfigValues.integer(next, "economy.level-bonus-interval", 50, 0, Integer.MAX_VALUE);
        var nextLevelBonusPerLevel = ConfigValues.money(next, "economy.level-bonus-per-level", new BigDecimal("0.5"));
        ConfigValues.integer(next, "feedback.leaderboard-preview-size", 5, 1, 10);
        ConfigValues.integer(next, "feedback.milestone-level-interval", 50, 0, Integer.MAX_VALUE);
        ConfigValues.integer(next, "feedback.level-up-chat-interval-seconds", 10, 0, 86400);
        String precision = ConfigValues.text(next, "display.currency-precision", "whole", 16);
        if (!precision.equals("whole") && !precision.equals("exact"))
            throw new IllegalArgumentException("display.currency-precision must be whole or exact");
        var nextTimeDisplay = new TimeDisplay((int) ConfigValues.integer(next, "display.time-format", 12, 12, 24));
        ConfigValues.text(next, "display.job-progress-format", defaults.getString("display.job-progress-format"), 120);
        ConfigValues.integer(next, "display.job-progress-bar-length", 10, 1, 20);
        for (String key : List.of("display.job-progress-bar-filled", "display.job-progress-bar-empty")) {
            if (ConfigValues.text(next, key, defaults.getString(key), 1).isEmpty())
                throw new IllegalArgumentException(key + " must contain one character");
        }
        ConfigValues.strings(next, "rules.excluded-worlds");
        double elytraMultiplier = ConfigValues.number(next, "rules.elytra-distance-multiplier", 0.15);
        if (elytraMultiplier < 0 || elytraMultiplier > 1)
            throw new IllegalArgumentException("rules.elytra-distance-multiplier must be between 0 and 1");
        for (String key : List.of("rules.travel-minimum-displacement", "rules.maximum-walk-blocks-per-sample", "rules.maximum-sail-blocks-per-sample")) {
            double value = ConfigValues.number(next, key, defaults.getDouble(key));
            if (!Double.isFinite(value) || value <= 0 || value > 1000) throw new IllegalArgumentException(key + " must be positive and at most 1000");
        }
        var curve = new Progression(ConfigValues.number(next, "progression.first-level-xp", 10), ConfigValues.number(next, "progression.early-level-xp", 40),
                ConfigValues.number(next, "progression.plateau-xp", 200), (int) ConfigValues.integer(next, "progression.early-level", 10, 2, 9999),
                (int) ConfigValues.integer(next, "progression.plateau-level", 50, 3, 10000), 1);
        var loadedJobs = JobRegistry.prepare(new File(getDataFolder(), "jobs.yml"), curve, retunedCurve ? new Progression(25, 150, 2500, 10, 50, 1) : null);
        String jobsText = loadedJobs.upgraded() ? loadedJobs.configuration().saveToString()
                : java.nio.file.Files.readString(getDataFolder().toPath().resolve("jobs.yml"));
        if (processing != null) processing.flush();
        ConfigFiles.save(getDataFolder().toPath(), next.saveToString(), jobsText);
        settings = next;
        payoutMultiplier = nextPayoutMultiplier;
        levelBonusPerLevel = nextLevelBonusPerLevel;
        registry = loadedJobs.registry();
        timeDisplay = nextTimeDisplay;
        levelMessages.clear();
        if (next.contains("display." + COMPATIBLE_DISPLAY_KEY))
            getLogger().warning("display.small-reward-quantity is preserved in config.yml and has no effect in this build.");
    }

    private void refreshEconomy() {
        if (economy == null && getServer().getPluginManager().isPluginEnabled("Vault")) economy = new VaultPayments(this);
        boolean available = economy != null && economy.available();
        if (!Boolean.valueOf(available).equals(economyAvailable)) {
            economyAvailable = available;
            if (available) getLogger().info("Vault economy available; payouts are enabled.");
            else getLogger().warning("No active Vault economy provider. Job earnings will be saved until one becomes available.");
        }
    }
    private void scheduleTasks() {
        scheduled.forEach(BukkitTask::cancel);
        scheduled.clear();
        long now = System.currentTimeMillis();
        paydayBoundary = Paycheck.next(now, paydayInterval());
        for (UUID id : unpaid) {
            players.get(id).paycheck.reschedule(now, paydayInterval(), paydayEnabled()); dirty.add(id);
        }
        diagnostics.configure(settings.getBoolean("development.verbose-logging", false), settings.getLong("development.summary-interval-seconds", 300) * 1000, now);
        scheduled.add(Bukkit.getScheduler().runTaskTimer(this, this::save,
                settings.getLong("storage.autosave-seconds") * 20, settings.getLong("storage.autosave-seconds") * 20));
        scheduled.add(Bukkit.getScheduler().runTaskTimer(this, () -> { refreshEconomy(); queueUnpaid(); },
                settings.getLong("economy.payout-interval-seconds") * 20, settings.getLong("economy.payout-interval-seconds") * 20));
        scheduled.add(Bukkit.getScheduler().runTaskTimer(this, this::flushPayouts, 1, 1));
        scheduled.add(Bukkit.getScheduler().runTaskTimer(this, this::expireBars, 10, 10));
        scheduled.add(Bukkit.getScheduler().runTaskTimer(this, natural::flush, 100, 100));
        activities.resetTravel();
    }

    public YamlConfiguration settings() { return settings; }
    public int timeFormat(PlayerProfile profile) { return profile.timeFormat == null ? settings.getInt("display.time-format", 12) : profile.timeFormat; }
    public String formatTime(PlayerProfile profile, long timestamp) {
        var display = profile.timeFormat == null ? timeDisplay : new TimeDisplay(profile.timeFormat);
        return display.format(timestamp, java.time.ZoneId.systemDefault());
    }
    public JobRegistry registry() { return registry; }
    public RecordsMenu records() { return records; }
    public long economySince() { return store.economySince(); }
    public void history(UUID player, java.util.function.Consumer<List<DataStore.Receipt>> callback) {
        worker.execute(() -> {
            try {
                var receipts = store.history(player);
                main(() -> callback.accept(receipts));
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "Could not load payment history", e);
                main(() -> callback.accept(null));
            }
        });
    }
    public Map<UUID, PlayerProfile> players() { return players; }
    public PlayerProfile profile(Player player) {
        var profile = players.get(player.getUniqueId());
        if (profile == null) {
            profile = new PlayerProfile(player.getUniqueId(), player.getName());
            profile.notifications = settings.getBoolean("feedback.level-up-chat-default", true);
            profile.paydayChat = settings.getBoolean("feedback.payday-chat-default", true);
            players.put(profile.id, profile); dirty.add(profile.id);
        } else if (!profile.name.equals(player.getName())) { profile.name = player.getName(); dirty.add(profile.id); }
        return profile;
    }
    public BigDecimal hourlyLimit(JobRegistry.Job job) {
        return scaleMoney(job.hourlyLimit() == null ? new BigDecimal(settings.getString("economy.hourly-income-limit-per-job", "50")) : job.hourlyLimit());
    }
    public BigDecimal scaleMoney(BigDecimal amount) {
        return payoutMultiplier.compareTo(BigDecimal.ONE) == 0 ? amount : amount.multiply(payoutMultiplier);
    }
    public BigDecimal capEarnings(PlayerProfile profile, String job, long now) {
        return paydayEnabled() ? profile.paycheck.earned(job, now) : profile.earnings.total(job, now);
    }
    public boolean eligible(Player player) {
        return !storageFailed && player.hasPermission("justjobs.earn") && !player.isDead()
                && (player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE)
                && !settings.getStringList("rules.excluded-worlds").contains(player.getWorld().getName());
    }

    public void award(Player player, JobRegistry.Activity activity, Material material, EntityType entity, double units) {
        award(player, activity, material, entity, units, true);
    }

    public void award(Player player, JobRegistry.Activity activity, Material material, EntityType entity, double units, boolean naturalBlock) {
        award(player, activity, material, entity, units, naturalBlock, null);
    }
    public void award(Player player, JobRegistry.Activity activity, Material material, EntityType entity, double units, String detail) {
        award(player, activity, material, entity, units, true, detail);
    }
    private void award(Player player, JobRegistry.Activity activity, Material material, EntityType entity, double units, boolean naturalBlock, String detail) {
        if (!eligible(player) || !Double.isFinite(units) || units <= 0) return;
        award(profile(player), player, activity, material, entity, units, naturalBlock, detail);
    }
    // Movement has already checked eligibility in the same event; don't query permissions twice.
    void awardEligible(Player player, JobRegistry.Activity activity, double units) {
        if (!storageFailed && Double.isFinite(units) && units > 0)
            award(profile(player), player, activity, null, null, units, true, null);
    }
    public void awardProcessed(UUID owner, org.bukkit.World world, JobRegistry.Activity activity, Material material, double units) {
        if (storageFailed || !Double.isFinite(units) || units <= 0 || settings.getStringList("rules.excluded-worlds").contains(world.getName())) return;
        var profile = players.get(owner);
        var player = Bukkit.getPlayer(owner);
        if (profile != null && (player == null || eligible(player))) award(profile, player, activity, material, null, units, true, null);
    }
    public void awardBoss(UUID contributor, org.bukkit.World world, EntityType type) {
        if (storageFailed || settings.getStringList("rules.excluded-worlds").contains(world.getName())) return;
        var profile = players.get(contributor);
        if (profile != null) award(profile, Bukkit.getPlayer(contributor), JobRegistry.Activity.BOSS_KILL, null, type, 1, true, null);
    }
    private void award(PlayerProfile profile, Player player, JobRegistry.Activity activity, Material material, EntityType entity, double units, boolean naturalBlock, String detail) {
        long now = System.currentTimeMillis();
        for (var rewards : registry.rewards(activity)) {
            var job = rewards.job();
            if (activity == JobRegistry.Activity.BLOCK_BREAK && job.naturalOnly() && !naturalBlock) continue;
            double rewardUnits = units;
            if (activity == JobRegistry.Activity.TRAVEL || activity == JobRegistry.Activity.SAIL) {
                rewardUnits = profile.travel.add(job.id(), units, job.distancePerReward());
                dirty.add(profile.id);
                if (rewardUnits == 0) continue;
            }
            double xp = 0;
            BigDecimal money = BigDecimal.ZERO, bonus = BigDecimal.ZERO;
            Map<String, BigDecimal> bonusSources = null;
            for (var rule : rewards.rules()) if (rule.matches(activity, material, entity, detail)) {
                xp += rule.xp() * rewardUnits;
                BigDecimal amount = scaleMoney(rule.money().multiply(BigDecimal.valueOf(rewardUnits)));
                if (rule.bonus()) {
                    if (bonusSources == null) bonusSources = new HashMap<>();
                    bonus = bonus.add(amount);
                    String source = rule.description().isBlank() ? entity == null ? activity.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ')
                            : entity.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') : rule.description();
                    bonusSources.merge(job.name() + ": " + source, amount, BigDecimal::add);
                } else money = money.add(amount);
            }
            if (xp == 0 && money.signum() == 0 && bonus.signum() == 0) continue;
            double before = profile.xp(job.id());
            double after = before + xp;
            if (!Double.isFinite(after)) continue;
            var progress = job.progression().progress(after);
            int previousLevel = job.progression().progress(before).level();
            var levelReward = profile.levelBonuses.claim(job.id(), previousLevel, progress.level(),
                    settings.getInt("economy.level-bonus-interval", 50), levelBonusPerLevel);
            if (levelReward != null) {
                BigDecimal amount = scaleMoney(levelReward.amount());
                if (bonusSources == null) bonusSources = new HashMap<>();
                String source = job.name() + (levelReward.first() == levelReward.last() ? ": level " + levelReward.last()
                        : ": levels " + levelReward.first() + " through " + levelReward.last());
                bonusSources.merge(source, amount, BigDecimal::add);
                bonus = bonus.add(amount);
            }
            profile.xp.put(job.id(), after);
            boolean payday = paydayEnabled();
            BigDecimal limit = hourlyLimit(job);
            BigDecimal previousEarnings = capEarnings(profile, job.id(), now);
            BigDecimal allowed = payday ? money : profile.earnings.credit(job.id(), money, limit, now);
            BigDecimal credited = profile.paycheck.earn(job.id(), allowed, limit, now, paydayInterval(), payday);
            boolean reachedCap = money.signum() > 0 && limit.signum() > 0 && previousEarnings.compareTo(limit) < 0
                    && previousEarnings.add(credited).compareTo(limit) >= 0;
            // Keep rolling history so switching to immediate payouts doesn't grant a fresh hourly allowance.
            if (payday) profile.earnings.credit(job.id(), credited, BigDecimal.ZERO, now);
            if (bonusSources != null) for (var source : bonusSources.entrySet()) credited = credited.add(profile.paycheck.earnBonus(job.id(), source.getKey(), source.getValue(), now, paydayInterval(), payday,
                    settings.getBoolean("economy.whole-number-payouts", true)));
            profile.pending = profile.pending.add(credited);
            var stats = profile.economy(job.id());
            stats.earnings(credited, money.add(bonus).subtract(credited), reachedCap);
            if (diagnostics != null) diagnostics.award(profile, job.id(), xp, money.add(bonus), credited);
            dirty.add(profile.id);
            if (credited.signum() > 0) {
                unpaid.add(profile.id);
                if (!payday || bonus.signum() > 0) payoutQueue.add(profile.id);
            }
            if (player != null && settings.getBoolean("feedback.level-up-chat", true) && profile.notifications && progress.level() > previousLevel) {
                levelMessages.offer(profile.id, new LevelUpMessages.Notice(job.id(), job.name(), progress.level()));
                flushLevelMessages(player, now);
            }
            int milestone = Progression.milestoneCrossed(previousLevel, progress.level(), settings.getInt("feedback.milestone-level-interval", 50));
            if (milestone > 0)
                Bukkit.broadcast(Component.text(profile.name + " has reached level " + milestone + " " + job.name(), NamedTextColor.GOLD));
            if (player != null && settings.getBoolean("feedback.boss-bar", true) && profile.bossBar) {
                var display = bars.get(player.getUniqueId());
                if (display != null && display.expires() <= now) {
                    player.hideBossBar(display.bar());
                    bars.remove(player.getUniqueId());
                    display = null;
                }
                if (display != null && !display.job().equals(job.id()) && now - display.shown() < 2000) continue;
                boolean opening = display == null || !display.job().equals(job.id());
                if (opening && !barCooldowns.acquire(player.getUniqueId(), job.id(), now, job.bossBarCooldownSeconds() * 1000)) continue;
                var bar = display == null ? BossBar.bossBar(Component.empty(), 0, job.color(), BossBar.Overlay.PROGRESS) : display.bar();
                boolean capped = limit.signum() > 0 && capEarnings(profile, job.id(), now).compareTo(limit) >= 0;
                String capMessage = payday ? "Paycheck money limit reached" : "Hourly money limit reached";
                bar.name(Component.text(job.name() + " • Level " + progress.level() + " • " + format(progress.xp()) + " / " + format(progress.required()) + " XP"
                        + (capped ? " • " + capMessage : "")));
                bar.progress((float) progress.fraction()); bar.color(job.color());
                if (display == null) player.showBossBar(bar);
                long shown = opening ? now : display.shown();
                long expires = !opening && job.bossBarCooldownSeconds() > 0 ? display.expires()
                        : now + settings.getLong("feedback.boss-bar-seconds", 6) * 1000;
                bars.put(player.getUniqueId(), new Display(bar, job.id(), shown, expires));
            }
        }
    }

    public void discoverBiome(Player player, String biome) {
        var existing = players.get(player.getUniqueId());
        if (existing != null && existing.biomes.contains(biome)) return;
        if (!registry.rewards(JobRegistry.Activity.BIOME_DISCOVER, null, null, biome) || !eligible(player)) return;
        var profile = profile(player);
        if (!profile.biomes.add(biome)) return;
        dirty.add(profile.id);
        award(profile, player, JobRegistry.Activity.BIOME_DISCOVER, null, null, 1, true, biome);
    }

    public static String format(double value) { return String.format(java.util.Locale.ROOT, "%,.1f", value); }
    public boolean pvpAllowed(UUID first, UUID second) {
        String a = first.toString(), b = second.toString();
        String key = a.compareTo(b) < 0 ? a + ":" + b : b + ":" + a;
        long now = System.currentTimeMillis();
        if (now - pvpPairs.getOrDefault(key, 0L) < settings.getLong("rules.pvp-pair-cooldown-seconds", 60) * 1000) return false;
        pvpPairs.put(key, now);
        dirtyPairs.put(key, now);
        return true;
    }

    private void expireBars() {
        if (bars.isEmpty() && !levelMessages.hasPending()) return;
        long now = System.currentTimeMillis();
        for (var iterator = bars.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next(); var player = Bukkit.getPlayer(entry.getKey());
            if (entry.getValue().expires() <= now || player == null) {
                iterator.remove();
                if (player != null) player.hideBossBar(entry.getValue().bar());
            }
        }
        for (UUID id : levelMessages.pendingPlayers()) {
            var player = Bukkit.getPlayer(id);
            if (player == null) levelMessages.forget(id);
            else flushLevelMessages(player, now);
        }
    }
    private void flushLevelMessages(Player player, long now) {
        var profile = players.get(player.getUniqueId());
        if (profile == null || !profile.notifications || !settings.getBoolean("feedback.level-up-chat", true)) {
            levelMessages.forget(player.getUniqueId()); return;
        }
        levelMessages.flush(profile.id, now, settings.getLong("feedback.level-up-chat-interval-seconds", 10) * 1000,
                notice -> player.sendMessage(Component.text("Reached level " + notice.level() + " " + notice.name(), NamedTextColor.GREEN)));
    }
    public void hideBar(UUID id) {
        var display = bars.remove(id);
        var player = Bukkit.getPlayer(id);
        if (display != null && player != null) player.hideBossBar(display.bar());
    }
    public void forgetFeedback(UUID id) {
        hideBar(id);
        barCooldowns.forget(id);
        levelMessages.forget(id);
    }

    @FunctionalInterface interface StorageWork { void run() throws Exception; }
    void submit(StorageWork action) {
        if (worker == null || worker.isShutdown() || storageFailed) return;
        worker.submit(() -> {
            try { action.run(); }
            catch (Exception e) {
                storageFailed = true;
                getLogger().log(Level.SEVERE, "Storage failed; rewards have been stopped to protect saved balances.", e);
                main(() -> getServer().getPluginManager().disablePlugin(this));
            }
        });
    }
    void main(Runnable action) { if (isEnabled()) getServer().getScheduler().runTask(this, action); }
    public void save() {
        if (natural != null) natural.flush();
        var snapshots = dirty.stream().map(players::get).map(PlayerProfile::snapshot).toList();
        var pairs = Map.copyOf(dirtyPairs);
        dirty.clear(); dirtyPairs.clear();
        long now = System.currentTimeMillis();
        boolean prune = now - lastPrune >= 3_600_000;
        if (prune) { lastPrune = now; pvpPairs.entrySet().removeIf(e -> now - e.getValue() > 86_400_000); }
        if (!snapshots.isEmpty() || !pairs.isEmpty() || prune) submit(() -> {
            if (!snapshots.isEmpty() || !pairs.isEmpty()) store.save(snapshots, pairs);
            if (prune) store.prune(now);
        });
    }

    private void queueUnpaid() {
        payoutQueue.addAll(unpaid);
    }
    private void flushPayouts() {
        long now = System.currentTimeMillis();
        if (diagnostics != null) diagnostics.tick(now);
        if (now >= paydayBoundary) { paydayBoundary = Paycheck.next(now, paydayInterval()); queueUnpaid(); }
        if (payoutQueue.isEmpty() || economy == null || storageFailed || paymentBatchInFlight) return;
        int budget = 25;
        var reservations = new ArrayList<DataStore.Reservation>();
        var candidates = payoutQueue.iterator();
        while (candidates.hasNext() && budget-- > 0) {
            var id = candidates.next(); candidates.remove();
            var profile = players.get(id);
            if (paying.contains(profile.id)) continue;
            profile.paycheck.reconcile(profile.pending);
            if (profile.paycheck.advance(now, paydayInterval(), paydayEnabled())) dirty.add(id);
            if (settings.getBoolean("economy.whole-number-payouts", true) && profile.paycheck.deferBonusRemainders(paydayEnabled())) dirty.add(id);
            boolean bonusPayment = true;
            BigDecimal amount = economy.payable(profile.paycheck.available(true));
            if (amount.signum() <= 0) { bonusPayment = false; amount = economy.payable(profile.paycheck.available(false)); }
            if (amount.signum() <= 0) continue;
            paying.add(profile.id);
            reservedAmounts.put(profile.id, amount);
            if (bonusPayment) reservedBonuses.add(profile.id);
            profile.pending = profile.pending.subtract(amount);
            var breakdown = profile.paycheck.take(amount, bonusPayment);
            dirty.add(profile.id);
            var payment = new DataStore.Payment(UUID.randomUUID().toString(), profile.id, profile.name, amount, breakdown);
            reservations.add(new DataStore.Reservation(profile.snapshot(), payment));
        }
        if (reservations.isEmpty()) return;
        paymentBatchInFlight = true;
        submit(() -> {
            store.reserve(reservations);
            main(() -> executePayments(reservations));
        });
    }

    private void executePayments(List<DataStore.Reservation> reservations) {
        executePayments(reservations, true);
    }
    private void executePayments(List<DataStore.Reservation> reservations, boolean ownsBatch) {
        if (closing) return; // The durable reservation is recovered automatically on the next start.
        var results = new HashMap<String, PaymentDelivery.Result>();
        var completed = new ArrayList<DataStore.Reservation>();
        var waiting = new ArrayList<DataStore.Reservation>();
        for (var reservation : reservations) {
            var payment = reservation.payment();
            var result = economy == null ? new PaymentDelivery.Result(BigDecimal.ZERO, null, true) : economy.deposit(payment);
            if (result.complete()) { completed.add(reservation); results.put(payment.id(), result); }
            else waiting.add(reservation);
        }
        if (!waiting.isEmpty()) Bukkit.getScheduler().runTaskLater(this, () -> executePayments(waiting, false), 20);
        if (completed.isEmpty()) {
            if (ownsBatch) paymentBatchInFlight = false;
            return;
        }
        var settlements = new ArrayList<DataStore.Settlement>();
        var succeeded = new HashSet<UUID>();
        var paidJobs = new HashMap<String, Map<String, BigDecimal>>();
        for (var reservation : completed) {
            var payment = reservation.payment();
            var profile = players.get(payment.player());
            BigDecimal credited = results.get(payment.id()).credited();
            var remainder = new HashMap<>(payment.jobs());
            paidJobs.put(payment.id(), Paycheck.take(remainder, credited));
            Paycheck.byJob(paidJobs.get(payment.id())).forEach((job, amount) -> profile.economy(job).paid(amount));
            profile.paycheck.refund(remainder);
            profile.pending = profile.pending.add(payment.amount().subtract(credited));
            reservedAmounts.put(profile.id, credited);
            if (credited.signum() > 0) succeeded.add(profile.id);
            dirty.add(profile.id);
            settlements.add(new DataStore.Settlement(payment.id(), credited.compareTo(payment.amount()) == 0 ? "PAID" : credited.signum() > 0 ? "PARTIAL" : "REFUNDED",
                    profile.snapshot(), paidJobs.get(payment.id()), System.currentTimeMillis()));
        }
        submit(() -> {
            store.settle(settlements);
            main(() -> {
                for (var settlement : settlements) {
                    var profile = players.get(settlement.player().id());
                    paying.remove(profile.id);
                    reservedAmounts.remove(profile.id);
                    reservedBonuses.remove(profile.id);
                    if (profile.pending.signum() == 0) unpaid.remove(profile.id);
                    if (succeeded.contains(profile.id) && profile.pending.signum() > 0) payoutQueue.add(profile.id);
                }
                for (var reservation : completed) {
                    var payment = reservation.payment(); var credited = results.get(payment.id()).credited();
                    var player = Bukkit.getPlayer(payment.player());
                    if (diagnostics != null) diagnostics.payment(payment, credited, paidJobs.get(payment.id()));
                    var profile = players.get(payment.player());
                    notifyPayment(player, profile, credited, paidJobs.get(payment.id()));
                }
                if (ownsBatch) paymentBatchInFlight = false;
            });
        });
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "" : args[0].toLowerCase(java.util.Locale.ROOT);
        if (List.of("reload", "earnings", "backup", "economy").contains(sub)) {
            if (!sender.hasPermission("justjobs.admin")) { sender.sendMessage("You don't have permission to do that."); return true; }
            if (sub.equals("economy")) {
                if (sender instanceof Player player) records.openEconomy(player, 0);
                else records.economyText(sender);
            } else if (sub.equals("backup")) backup(sender);
            else if (sub.equals("reload")) {
                try {
                    loadSettings();
                    refreshEconomy();
                    scheduleTasks();
                    queueUnpaid();
                    menus.clearRankings();
                    for (var player : Bukkit.getOnlinePlayers())
                        if (player.getOpenInventory().getTopInventory().getHolder() instanceof JobsMenu.Page
                                || player.getOpenInventory().getTopInventory().getHolder() instanceof RecordsMenu.Page) player.closeInventory();
                    for (var id : new ArrayList<>(bars.keySet())) hideBar(id);
                    sender.sendMessage("Reloaded " + registry.jobs().size() + " jobs and all settings.");
                } catch (Exception e) { sender.sendMessage("Reload rejected; previous settings retained: " + e.getMessage()); }
            } else {
                String name = args.length > 1 ? args[1] : sender.getName();
                var profile = players.values().stream().filter(p -> p.name.equalsIgnoreCase(name)).findFirst().orElse(null);
                if (profile == null) { sender.sendMessage("No saved job progress for " + name + ". Usage: /jobs earnings <player>"); return true; }
                sender.sendMessage(profile.name + (paydayEnabled() ? " — earnings this pay period:" : " — earnings in the rolling hour:"));
                long now = System.currentTimeMillis();
                for (var job : registry.jobs()) {
                    var limit = hourlyLimit(job);
                    sender.sendMessage(Component.text(job.name() + ": ").append(currencyComponent(capEarnings(profile, job.id(), now)))
                            .append(Component.text(" / ")).append(limit.signum() == 0 ? Component.text("unlimited") : currencyComponent(limit)));
                }
                sender.sendMessage(Component.text("Unpaid earnings: ").append(currencyComponent(profile.pending)));
            }
            return true;
        }
        if (!(sender instanceof Player player)) { sender.sendMessage("Open jobs in-game, or use /jobs reload, /jobs backup, /jobs economy or /jobs earnings <player>."); return true; }
        if (sub.equals("notifications")) {
            toggleNotifications(player);
        } else if (sub.equals("bossbar")) toggleBossBar(player);
        else if (sub.equals("payday")) togglePaydayChat(player);
        else if (sub.equals("leaderboard")) menus.open(player, true, 0, null);
        else if (sub.equals("history")) records.openHistory(player, 0);
        else if (sub.isEmpty()) menus.open(player, false, 0, null);
        else player.sendMessage("Usage: /jobs [leaderboard|history|notifications|bossbar|payday]");
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 2 && args[0].equalsIgnoreCase("earnings") && sender.hasPermission("justjobs.admin")) {
            String prefix = args[1].toLowerCase(java.util.Locale.ROOT);
            var names = new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
            for (var profile : players.values())
                if (profile.name.toLowerCase(java.util.Locale.ROOT).startsWith(prefix)) names.add(profile.name);
            return List.copyOf(names);
        }
        if (args.length != 1) return List.of();
        var choices = new ArrayList<>(List.of("leaderboard", "history", "notifications", "bossbar", "payday"));
        if (sender.hasPermission("justjobs.admin")) choices.addAll(List.of("reload", "earnings", "backup", "economy"));
        return choices.stream().filter(s -> s.startsWith(args[0].toLowerCase(java.util.Locale.ROOT))).toList();
    }

    private void backup(CommandSender sender) {
        save();
        submit(() -> {
            if (storageFailed) { main(() -> sender.sendMessage("Backup stopped because storage is unavailable.")); return; }
            try {
                var folder = getDataFolder().toPath().resolve("backups");
                java.nio.file.Files.createDirectories(folder);
                String stamp = java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss-SSS")
                        .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now());
                var target = folder.resolve("jobs-" + stamp + ".db");
                store.backup(target);
                main(() -> sender.sendMessage("Saved job data to JustJobs/backups/" + target.getFileName() + ". Back up worlds and economy data separately."));
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "Could not back up job data", e);
                main(() -> sender.sendMessage("Could not save the job backup. Check the server log."));
            }
        });
    }

    @Override public void onDisable() {
        closing = true;
        scheduled.forEach(BukkitTask::cancel);
        if (workstations != null) workstations.flush();
        if (processing != null) processing.flush();
        if (activities != null) activities.stopTravel();
        for (UUID id : new ArrayList<>(bars.keySet())) hideBar(id);
        for (var player : Bukkit.getOnlinePlayers())
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof JobsMenu.Page
                    || player.getOpenInventory().getTopInventory().getHolder() instanceof RecordsMenu.Page) player.closeInventory();
        if (worker != null) {
            if (!storageFailed) save();
            worker.shutdown();
            try {
                if (!worker.awaitTermination(30, TimeUnit.SECONDS)) { getLogger().severe("Storage did not finish within 30 seconds; preserving the open database for the worker."); return; }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
        if (store != null) try { store.close(); } catch (Exception e) { getLogger().log(Level.SEVERE, "Could not close storage", e); }
        if (diagnostics != null) diagnostics.flush(System.currentTimeMillis());
    }

    public void toggleBossBar(Player player) {
        var profile = profile(player);
        profile.bossBar = !profile.bossBar;
        dirty.add(profile.id);
        if (!profile.bossBar) hideBar(profile.id);
        player.sendMessage("Job boss bar " + (profile.bossBar ? "enabled." : "disabled."));
        save();
    }
    public void toggleNotifications(Player player) {
        var profile = profile(player);
        profile.notifications = !profile.notifications;
        if (!profile.notifications) levelMessages.forget(profile.id);
        dirty.add(profile.id);
        player.sendMessage("Job level-up messages " + (profile.notifications ? "enabled." : "disabled."));
        save();
    }
    public boolean paydayEnabled() { return settings.getBoolean("economy.payday-enabled", true); }
    public long paydayInterval() { return settings.getLong("economy.payday-interval-minutes", 60) * 60_000; }
    public long nextPayday() { return Paycheck.next(System.currentTimeMillis(), paydayInterval()); }
    public BigDecimal unpaidEarnings(PlayerProfile profile) { return profile.pending.add(reservedAmounts.getOrDefault(profile.id, BigDecimal.ZERO)); }
    public BigDecimal nextPaycheckAmount(PlayerProfile profile) {
        BigDecimal earned = profile.pending.subtract(profile.paycheck.available(true));
        if (!reservedBonuses.contains(profile.id)) earned = earned.add(reservedAmounts.getOrDefault(profile.id, BigDecimal.ZERO));
        return economy == null ? Money.payable(earned, settings.getBoolean("economy.whole-number-payouts", true), -1) : economy.preview(earned);
    }
    public void togglePaydayChat(Player player) {
        var profile = profile(player); profile.paydayChat = !profile.paydayChat; dirty.add(profile.id);
        player.sendMessage("Payday messages " + (profile.paydayChat ? "enabled." : "disabled.")); save();
    }
    public void toggleTimeFormat(Player player) {
        var profile = profile(player);
        profile.timeFormat = timeFormat(profile) == 12 ? 24 : 12;
        dirty.add(profile.id);
        player.sendMessage("Job times now use a " + profile.timeFormat + "-hour clock.");
        save();
    }
    public Component paydayMessage(BigDecimal amount, Map<String, BigDecimal> jobs) {
        Component hover = Component.text("Paycheck breakdown", NamedTextColor.GOLD);
        for (var entry : new java.util.TreeMap<>(Paycheck.byJob(jobs)).entrySet()) if (entry.getValue().signum() > 0) {
            var job = registry.get(entry.getKey());
            String name = job != null ? job.name() : entry.getKey().equals(Paycheck.PREVIOUS) ? "Previous earnings" : entry.getKey();
            hover = hover.append(Component.newline()).append(Component.text(name + ": ", NamedTextColor.GRAY).append(rateComponent(entry.getValue())));
        }
        return Component.empty().append(Component.text("Payday!", NamedTextColor.GOLD).hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(hover)))
                .append(depositMessage(amount));
    }
    public void notifyPayday(Player player, PlayerProfile profile, BigDecimal credited, Map<String, BigDecimal> jobs) {
        if (player != null && credited.signum() > 0 && profile.paydayChat && settings.getBoolean("feedback.payday-chat", true)
                && (paydayEnabled() || settings.getBoolean("economy.payout-chat", false))) player.sendMessage(paydayMessage(credited, jobs));
    }
    public void notifyPayment(Player player, PlayerProfile profile, BigDecimal credited, Map<String, BigDecimal> sources) {
        if (player == null || credited.signum() <= 0) return;
        var regular = new HashMap<String, BigDecimal>();
        sources.forEach((key, value) -> { if (!Paycheck.isBonus(key)) regular.put(key, value); });
        notifyPayday(player, profile, Paycheck.total(regular), regular);
        var bonuses = Paycheck.bonusSources(sources);
        BigDecimal paid = Paycheck.total(bonuses);
        if (paid.signum() > 0 && settings.getBoolean("feedback.bonus-chat", true)) {
            Component hover = Component.text("Bonus sources", NamedTextColor.GOLD);
            for (var source : new java.util.TreeMap<>(bonuses).entrySet()) if (source.getValue().signum() > 0)
                hover = hover.append(Component.newline()).append(Component.text(source.getKey() + ": ", NamedTextColor.GRAY).append(rateComponent(source.getValue())));
            player.sendMessage(Component.empty().append(Component.text("Bonus!", NamedTextColor.GOLD)
                    .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(hover)))
                    .append(depositMessage(paid)));
        }
    }
    private Component depositMessage(BigDecimal amount) {
        return Component.text(" ", NamedTextColor.GREEN).append(rateComponent(amount))
                .append(Component.text(" has been deposited into your account."));
    }
    public String currencyRate(BigDecimal value) {
        return PlainTextComponentSerializer.plainText().serialize(rateComponent(value));
    }
    public String currency(BigDecimal value) {
        return PlainTextComponentSerializer.plainText().serialize(currencyComponent(value));
    }
    Component rateComponent(BigDecimal value) {
        return currency(value, true);
    }
    Component currencyComponent(BigDecimal value) {
        return currency(value, false);
    }
    private Component currency(BigDecimal value, boolean rate) {
        Component formatted = economy == null ? null : economy.format(value);
        if (formatted != null) return formatted;
        return Component.text(rate ? value.stripTrailingZeros().toPlainString() : money(value));
    }
    public static String money(BigDecimal value) {
        BigDecimal decimal = value.stripTrailingZeros();
        return decimal.scale() < 2 ? decimal.setScale(2).toPlainString() : decimal.toPlainString();
    }
}
