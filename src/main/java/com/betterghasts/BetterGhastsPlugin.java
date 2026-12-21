package com.betterghasts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.HappyGhast;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class BetterGhastsPlugin extends JavaPlugin implements Listener, TabExecutor {
    private static final double DEFAULT_SPEED = 2.0;
    private static final double DEFAULT_CLOUD_SPEED = 4.0;
    private static final double MIN_SPEED = 0.25;
    private static final double MAX_SPEED = 25.0;
    private static final double DEFAULT_CLOUD_HEIGHT = 196.0;
    private static final double CLOUD_HEIGHT_HYSTERESIS = 1.0;
    private static final long UPDATE_INTERVAL_TICKS = 2L;
    private static final double EPSILON = 1.0e-6;
    private static final String ADMIN_PERMISSION = "betterghasts.admin";

    private static final String KEY_SPEED = "speed";
    private static final String KEY_CLOUD_SPEED = "cloud-speed";
    private static final String KEY_CLOUD_HEIGHT = "cloud-height";
    private static final List<String> ARG1_OPTIONS = List.of(
            KEY_SPEED,
            KEY_CLOUD_SPEED,
            KEY_CLOUD_HEIGHT,
            "reset",
            "reload"
    );

    private final Set<UUID> boostedGhasts = new HashSet<>();
    private final Set<UUID> cloudBoostedGhasts = new HashSet<>();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean(false);
    private final Object configFileLock = new Object();

    private NamespacedKey speedModifierKey;
    private BukkitTask updateTask;
    private Path configPath;

    private double speed = DEFAULT_SPEED;
    private double cloudSpeed = DEFAULT_CLOUD_SPEED;
    private double cloudHeight = DEFAULT_CLOUD_HEIGHT;

    private long settingsVersion = 0L;
    private long lastWrittenVersion = -1L;
    private boolean saveInProgress = false;
    private boolean savePending = false;

    private record ConfigSnapshot(
            long version,
            double speed,
            double cloudSpeed,
            double cloudHeight
    ) {}

    @Override
    public void onEnable() {
        speedModifierKey = new NamespacedKey(this, "flight_speed_boost");
        configPath = getDataFolder().toPath().resolve("config.yml");

        saveDefaultConfig();
        loadSettings(getConfig());

        PluginCommand command = getCommand("betterghasts");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        } else {
            getLogger().warning("Could not register /betterghasts command.");
        }

        getServer().getPluginManager().registerEvents(this, this);
        updateRiddenGhasts();
        updateTask = getServer().getScheduler().runTaskTimer(
                this,
                this::updateRiddenGhasts,
                UPDATE_INTERVAL_TICKS,
                UPDATE_INTERVAL_TICKS
        );
    }

    @Override
    public void onDisable() {
        if (updateTask != null) {
            updateTask.cancel();
            updateTask = null;
        }

        if ((savePending || saveInProgress) && configPath != null) {
            savePending = false;
            try {
                writeConfigAtomically(configPath, snapshotSettings());
            } catch (IOException ex) {
                getLogger().warning("Failed to flush config.yml on disable: " + ex.getMessage());
            }
        }

        for (World world : getServer().getWorlds()) {
            for (HappyGhast ghast : world.getEntitiesByClass(HappyGhast.class)) {
                removeSpeedModifier(ghast);
            }
        }
        boostedGhasts.clear();
        cloudBoostedGhasts.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityMount(EntityMountEvent event) {
        if (event.getEntity() instanceof Player
                && event.getMount() instanceof HappyGhast ghast
                && ghast.isValid() && !ghast.isDead()) {
            applySpeedModifier(ghast);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDismount(EntityDismountEvent event) {
        if (event.getEntity() instanceof Player player
                && event.getDismounted() instanceof HappyGhast ghast
                && !hasOtherPlayerPassenger(ghast, player.getUniqueId())) {
            UUID ghastId = ghast.getUniqueId();
            removeSpeedModifier(ghast);
            boostedGhasts.remove(ghastId);
            cloudBoostedGhasts.remove(ghastId);
        }
    }

    @EventHandler
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (boostedGhasts.isEmpty() && cloudBoostedGhasts.isEmpty()) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            if (entity instanceof HappyGhast ghast) {
                UUID ghastId = ghast.getUniqueId();
                boolean wasBoosted = boostedGhasts.remove(ghastId);
                cloudBoostedGhasts.remove(ghastId);
                if (wasBoosted) {
                    removeSpeedModifier(ghast);
                }
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage(Component.text("You do not have permission to use this command.", NamedTextColor.RED));
            return true;
        }

        if (args.length == 0) {
            sender.sendMessage(Component.text("BetterGhasts: " + formatSettings(), NamedTextColor.GREEN));
            return true;
        }

        String arg = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            switch (arg) {
                case "reload" -> startAsyncReload(sender);
                case "reset" -> {
                    resetToDefaults();
                    settingsVersion++;
                    updateRiddenGhasts();
                    queueAsyncSave(sender);
                    sender.sendMessage(Component.text("Reset to defaults: " + formatSettings(), NamedTextColor.GREEN));
                }
                default -> {
                    String value = formatValue(arg);
                    if (value != null) {
                        sender.sendMessage(Component.text(arg + ": " + value, NamedTextColor.GREEN));
                    } else {
                        sendUsage(sender, label);
                    }
                }
            }
            return true;
        }

        if (args.length == 2 && applySetting(sender, arg, args[1])) {
            return true;
        }

        sendUsage(sender, label);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            return List.of();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return ARG1_OPTIONS.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        if (args.length == 2) {
            String key = args[0].toLowerCase(Locale.ROOT);
            List<String> suggestions = switch (key) {
                case KEY_SPEED -> List.of("1.0", "2.0");
                case KEY_CLOUD_SPEED -> List.of("1.0", "4.0");
                case KEY_CLOUD_HEIGHT -> List.of("192.0", "196.0");
                default -> List.of();
            };
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return suggestions.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        return List.of();
    }

    private void sendUsage(CommandSender sender, String label) {
        sender.sendMessage(Component.text(
                "Usage: /" + label + " [speed|cloud-speed|cloud-height] [value] | reset | reload",
                NamedTextColor.YELLOW
        ));
    }

    private boolean applySetting(CommandSender sender, String key, String rawValue) {
        switch (key) {
            case KEY_SPEED -> {
                Double value = parseSpeed(sender, key, rawValue);
                if (value == null) {
                    return true;
                }
                speed = value;
            }
            case KEY_CLOUD_SPEED -> {
                Double value = parseSpeed(sender, key, rawValue);
                if (value == null) {
                    return true;
                }
                cloudSpeed = value;
            }
            case KEY_CLOUD_HEIGHT -> {
                Double value = parseFiniteDouble(rawValue);
                if (value == null) {
                    sender.sendMessage(Component.text("Value for " + key + " must be a finite number.", NamedTextColor.RED));
                    return true;
                }
                cloudHeight = value == 0.0 ? 0.0 : value;
            }
            default -> {
                return false;
            }
        }

        settingsVersion++;
        updateRiddenGhasts();
        queueAsyncSave(sender);
        sender.sendMessage(Component.text("Set " + key + " to " + formatValue(key) + ".", NamedTextColor.GREEN));
        return true;
    }

    private Double parseSpeed(CommandSender sender, String key, String rawValue) {
        Double value = parseFiniteDouble(rawValue);
        if (value == null || value < MIN_SPEED || value > MAX_SPEED) {
            sender.sendMessage(Component.text(
                    "Value for " + key + " must be between " + MIN_SPEED + " and " + MAX_SPEED + ".",
                    NamedTextColor.RED
            ));
            return null;
        }
        return value;
    }

    private Double parseFiniteDouble(String rawValue) {
        try {
            double value = Double.parseDouble(rawValue);
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String formatValue(String key) {
        return switch (key) {
            case KEY_SPEED -> speed + "x";
            case KEY_CLOUD_SPEED -> cloudSpeed + "x";
            case KEY_CLOUD_HEIGHT -> Double.toString(cloudHeight);
            default -> null;
        };
    }

    private String formatSettings() {
        return KEY_SPEED + "=" + speed + "x, "
                + KEY_CLOUD_SPEED + "=" + cloudSpeed + "x, "
                + KEY_CLOUD_HEIGHT + "=" + cloudHeight;
    }

    private void resetToDefaults() {
        speed = DEFAULT_SPEED;
        cloudSpeed = DEFAULT_CLOUD_SPEED;
        cloudHeight = DEFAULT_CLOUD_HEIGHT;
    }

    private ConfigSnapshot snapshotSettings() {
        return new ConfigSnapshot(settingsVersion, speed, cloudSpeed, cloudHeight);
    }

    private void queueAsyncSave(CommandSender sender) {
        if (saveInProgress) {
            savePending = true;
            return;
        }

        saveInProgress = true;
        ConfigSnapshot snapshot = snapshotSettings();
        Path targetPath = configPath;
        UUID playerId = sender instanceof Player player ? player.getUniqueId() : null;

        try {
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                boolean handedOff = false;
                try {
                    String error = null;
                    try {
                        writeConfigAtomically(targetPath, snapshot);
                    } catch (IOException ex) {
                        error = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    }

                    if (!isEnabled()) {
                        return;
                    }

                    String finalError = error;
                    getServer().getScheduler().runTask(this, () -> {
                        try {
                            if (finalError != null) {
                                getLogger().warning("Failed to save config.yml: " + finalError);
                                CommandSender target = playerId != null ? getServer().getPlayer(playerId) : sender;
                                if (target != null && isEnabled()) {
                                    target.sendMessage(Component.text(
                                            "Updated in memory, but failed to save config.yml. Check console.",
                                            NamedTextColor.RED
                                    ));
                                }
                            }
                        } finally {
                            saveInProgress = false;
                            if (savePending && isEnabled()) {
                                savePending = false;
                                queueAsyncSave(null);
                            }
                        }
                    });
                    handedOff = true;
                } catch (IllegalPluginAccessException ignored) {
                    // Plugin disabled while async save was finishing.
                } finally {
                    if (!handedOff) {
                        saveInProgress = false;
                    }
                }
            });
        } catch (IllegalPluginAccessException ex) {
            saveInProgress = false;
            getLogger().warning("Could not schedule async config save: " + ex.getMessage());
        }
    }

    private void writeConfigAtomically(Path targetPath, ConfigSnapshot snapshot) throws IOException {
        synchronized (configFileLock) {
            if (snapshot.version() <= lastWrittenVersion) {
                return;
            }
            Path parent = targetPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tempPath = targetPath.resolveSibling(targetPath.getFileName() + ".tmp");
            boolean moved = false;
            try {
                Files.writeString(tempPath, renderConfigYaml(snapshot), StandardCharsets.UTF_8);
                try {
                    Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
                }
                lastWrittenVersion = snapshot.version();
                moved = true;
            } finally {
                if (!moved) {
                    try {
                        Files.deleteIfExists(tempPath);
                    } catch (IOException ignored) {
                        // Best-effort cleanup of temp file.
                    }
                }
            }
        }
    }

    private static String renderConfigYaml(ConfigSnapshot s) {
        return "# Speed multipliers (1.0 = vanilla, range 0.25 to 25.0).\n"
                + KEY_SPEED + ": " + s.speed() + "\n"
                + KEY_CLOUD_SPEED + ": " + s.cloudSpeed() + "\n\n"
                + "# Player Y-level counted as above the clouds (vanilla Overworld clouds are Y=192 to Y=196).\n"
                + "# Cloud speed boost is disabled in the Nether and the End.\n"
                + KEY_CLOUD_HEIGHT + ": " + s.cloudHeight() + "\n";
    }

    private void startAsyncReload(CommandSender sender) {
        if (saveInProgress || savePending) {
            sender.sendMessage(Component.text("Config save in progress. Try reloading again shortly.", NamedTextColor.YELLOW));
            return;
        }
        if (!reloadInProgress.compareAndSet(false, true)) {
            sender.sendMessage(Component.text("Reload already in progress.", NamedTextColor.YELLOW));
            return;
        }

        Path targetPath = configPath;
        long versionAtStart = settingsVersion;
        UUID playerId = sender instanceof Player player ? player.getUniqueId() : null;

        try {
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                boolean handedOff = false;
                try {
                    YamlConfiguration loaded = null;
                    boolean missingFile = false;
                    String error = null;

                    try {
                        synchronized (configFileLock) {
                            if (Files.notExists(targetPath)) {
                                missingFile = true;
                            } else {
                                YamlConfiguration yaml = new YamlConfiguration();
                                yaml.loadFromString(Files.readString(targetPath, StandardCharsets.UTF_8));
                                loaded = yaml;
                            }
                        }
                    } catch (IOException | InvalidConfigurationException ex) {
                        error = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    }

                    if (!isEnabled()) {
                        return;
                    }

                    YamlConfiguration finalLoaded = loaded;
                    boolean finalMissing = missingFile;
                    String finalError = error;
                    getServer().getScheduler().runTask(this, () -> {
                        try {
                            if (!isEnabled()) {
                                return;
                            }
                            CommandSender target = playerId != null ? getServer().getPlayer(playerId) : sender;
                            finishReload(target, versionAtStart, finalLoaded, finalMissing, finalError);
                        } finally {
                            reloadInProgress.set(false);
                        }
                    });
                    handedOff = true;
                } catch (IllegalPluginAccessException ignored) {
                    // Plugin disabled while async reload was finishing.
                } finally {
                    if (!handedOff) {
                        reloadInProgress.set(false);
                    }
                }
            });
        } catch (IllegalPluginAccessException ex) {
            reloadInProgress.set(false);
            sender.sendMessage(Component.text("Could not schedule reload.", NamedTextColor.RED));
        }
    }

    private void finishReload(
            CommandSender target,
            long versionAtStart,
            YamlConfiguration loaded,
            boolean missingFile,
            String error
    ) {
        if (versionAtStart != settingsVersion) {
            if (target != null) {
                target.sendMessage(Component.text("Reload skipped because settings changed while reloading.", NamedTextColor.YELLOW));
            }
            return;
        }
        if (error != null) {
            getLogger().warning("Failed to reload config.yml: " + error);
            if (target != null) {
                target.sendMessage(Component.text("Failed to reload config.yml. Check console. Keeping previous settings.", NamedTextColor.RED));
            }
            return;
        }
        if (missingFile) {
            resetToDefaults();
            updateRiddenGhasts();
            getLogger().warning("config.yml was not found; using default settings.");
            if (target != null) {
                target.sendMessage(Component.text("config.yml not found; using defaults: " + formatSettings(), NamedTextColor.YELLOW));
            }
            return;
        }

        loadSettings(loaded);
        updateRiddenGhasts();
        if (target != null) {
            target.sendMessage(Component.text("Reloaded: " + formatSettings(), NamedTextColor.GREEN));
        }
    }

    private void loadSettings(FileConfiguration config) {
        speed = readSpeed(config, KEY_SPEED, DEFAULT_SPEED);
        cloudSpeed = readSpeed(config, KEY_CLOUD_SPEED, DEFAULT_CLOUD_SPEED);
        cloudHeight = readFiniteDouble(config, KEY_CLOUD_HEIGHT, DEFAULT_CLOUD_HEIGHT);
    }

    private double readSpeed(FileConfiguration config, String path, double defaultValue) {
        Double raw = readNumber(config, path, defaultValue);
        if (raw == null) {
            return defaultValue;
        }
        double value = raw;
        if (!Double.isFinite(value) || value <= 0.0) {
            getLogger().warning("Invalid value for '" + path + "' (" + value + "); using default " + defaultValue + ".");
            return defaultValue;
        }
        if (value < MIN_SPEED) {
            getLogger().warning("Value for '" + path + "' (" + value + ") is below " + MIN_SPEED + "; clamping to " + MIN_SPEED + ".");
            return MIN_SPEED;
        }
        if (value > MAX_SPEED) {
            getLogger().warning("Value for '" + path + "' (" + value + ") exceeds " + MAX_SPEED + "; clamping to " + MAX_SPEED + ".");
            return MAX_SPEED;
        }
        return value;
    }

    private double readFiniteDouble(FileConfiguration config, String path, double defaultValue) {
        Double raw = readNumber(config, path, defaultValue);
        if (raw == null) {
            return defaultValue;
        }
        if (!Double.isFinite(raw)) {
            getLogger().warning("Invalid value for '" + path + "' (" + raw + "); using default " + defaultValue + ".");
            return defaultValue;
        }
        return raw;
    }

    private Double readNumber(FileConfiguration config, String path, double defaultValue) {
        if (!config.contains(path, true)) {
            return null;
        }
        Object raw = config.get(path, null);
        if (!(raw instanceof Number number)) {
            warnInvalidType(path, "number", raw, defaultValue);
            return null;
        }
        return number.doubleValue();
    }

    private void warnInvalidType(String path, String expected, Object raw, Object defaultValue) {
        String typeName = raw == null ? "null" : raw.getClass().getSimpleName();
        getLogger().warning("Invalid type for '" + path + "' (expected " + expected + ", got " + typeName + "); using default " + defaultValue + ".");
    }

    private void updateRiddenGhasts() {
        Set<UUID> currentlyRidden = null;
        for (Player player : getServer().getOnlinePlayers()) {
            if (player.getVehicle() instanceof HappyGhast ghast && ghast.isValid() && !ghast.isDead()) {
                if (currentlyRidden == null) {
                    currentlyRidden = new HashSet<>();
                }
                if (currentlyRidden.add(ghast.getUniqueId())) {
                    applySpeedModifier(ghast);
                }
            }
        }

        if (!boostedGhasts.isEmpty()) {
            Iterator<UUID> iterator = boostedGhasts.iterator();
            while (iterator.hasNext()) {
                UUID id = iterator.next();
                if (currentlyRidden == null || !currentlyRidden.contains(id)) {
                    Entity entity = getServer().getEntity(id);
                    if (entity instanceof HappyGhast ghast) {
                        removeSpeedModifier(ghast);
                    }
                    iterator.remove();
                }
            }
        }

        if (!cloudBoostedGhasts.isEmpty()) {
            Set<UUID> active = currentlyRidden;
            cloudBoostedGhasts.removeIf(id -> active == null || !active.contains(id));
        }
    }

    private void applySpeedModifier(HappyGhast ghast) {
        AttributeInstance flyingSpeed = ghast.getAttribute(Attribute.FLYING_SPEED);
        if (flyingSpeed == null) {
            return;
        }

        double multiplier = isAboveClouds(ghast) ? cloudSpeed : speed;
        // Vanilla Happy Ghast speed scales with FLYING_SPEED^2
        // (getRiddenInput uses 3.9 * FLYING_SPEED; travel uses 5/3 * FLYING_SPEED).
        double targetAmount = Math.sqrt(multiplier) - 1.0;

        if (Math.abs(targetAmount) <= EPSILON) {
            removeSpeedModifier(flyingSpeed);
            boostedGhasts.remove(ghast.getUniqueId());
            return;
        }

        AttributeModifier existing = flyingSpeed.getModifier(speedModifierKey);
        if (existing != null) {
            if (existing.getOperation() == AttributeModifier.Operation.MULTIPLY_SCALAR_1
                    && Math.abs(existing.getAmount() - targetAmount) <= EPSILON) {
                boostedGhasts.add(ghast.getUniqueId());
                return;
            }
            flyingSpeed.removeModifier(existing);
        }

        flyingSpeed.addTransientModifier(new AttributeModifier(
                speedModifierKey,
                targetAmount,
                AttributeModifier.Operation.MULTIPLY_SCALAR_1,
                EquipmentSlotGroup.ANY
        ));
        boostedGhasts.add(ghast.getUniqueId());
    }

    private void removeSpeedModifier(HappyGhast ghast) {
        AttributeInstance flyingSpeed = ghast.getAttribute(Attribute.FLYING_SPEED);
        if (flyingSpeed != null) {
            removeSpeedModifier(flyingSpeed);
        }
    }

    private void removeSpeedModifier(AttributeInstance flyingSpeed) {
        AttributeModifier existing = flyingSpeed.getModifier(speedModifierKey);
        if (existing != null) {
            flyingSpeed.removeModifier(existing);
        }
    }

    private boolean isAboveClouds(HappyGhast ghast) {
        UUID ghastId = ghast.getUniqueId();
        World.Environment environment = ghast.getWorld().getEnvironment();
        if (environment == World.Environment.NETHER || environment == World.Environment.THE_END) {
            cloudBoostedGhasts.remove(ghastId);
            return false;
        }

        // Fallback during EntityMountEvent before the passenger list is updated.
        double y = ghast.getLocation().getY() + 4.0;
        for (Entity passenger : ghast.getPassengers()) {
            if (passenger instanceof Player player) {
                y = player.getLocation().getY();
                break;
            }
        }

        boolean wasAbove = cloudBoostedGhasts.contains(ghastId);
        double threshold = wasAbove ? cloudHeight - CLOUD_HEIGHT_HYSTERESIS : cloudHeight;
        boolean isAbove = y >= threshold;
        if (isAbove) {
            cloudBoostedGhasts.add(ghastId);
        } else {
            cloudBoostedGhasts.remove(ghastId);
        }
        return isAbove;
    }

    private boolean hasOtherPlayerPassenger(HappyGhast ghast, UUID excludedPlayerId) {
        for (Entity passenger : ghast.getPassengers()) {
            if (passenger instanceof Player && !passenger.getUniqueId().equals(excludedPlayerId)) {
                return true;
            }
        }
        return false;
    }
}
