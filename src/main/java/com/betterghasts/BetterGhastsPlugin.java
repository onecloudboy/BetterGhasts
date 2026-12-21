package com.betterghasts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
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
    private static final double DEFAULT_NORMAL_MULTIPLIER = 2.0;
    private static final double DEFAULT_ABOVE_CLOUDS_MULTIPLIER = 4.0;
    private static final double MIN_SPEED_MULTIPLIER = 0.25;
    private static final double MAX_SPEED_MULTIPLIER = 25.0;
    private static final double DEFAULT_CLOUD_HEIGHT = 196.0;
    private static final boolean DEFAULT_OVERWORLD_ONLY = true;
    private static final long UPDATE_INTERVAL_TICKS = 2L;
    private static final double EPSILON = 1.0e-6;
    private static final String ADMIN_PERMISSION = "betterghasts.admin";
    private static final String KEY_NORMAL_MULTIPLIER = "normal-speed-multiplier";
    private static final String KEY_ABOVE_CLOUDS_MULTIPLIER = "above-clouds-speed-multiplier";
    private static final String KEY_CLOUD_HEIGHT = "cloud-height";
    private static final String KEY_OVERWORLD_ONLY = "overworld-only-cloud-boost";
    private static final List<String> CONFIG_KEYS = List.of(
            KEY_NORMAL_MULTIPLIER,
            KEY_ABOVE_CLOUDS_MULTIPLIER,
            KEY_CLOUD_HEIGHT,
            KEY_OVERWORLD_ONLY
    );
    private static final List<String> SUBCOMMANDS = List.of("get", "set", "reset", "reload");
    private static final List<String> BOOLEAN_SUGGESTIONS = List.of("true", "false");
    private static final List<String> NORMAL_MULTIPLIER_SUGGESTIONS = List.of("1.0", "2.0");
    private static final List<String> ABOVE_CLOUDS_SUGGESTIONS = List.of("1.0", "4.0");
    private static final List<String> CLOUD_HEIGHT_SUGGESTIONS = List.of("192.0", "196.0");

    private final Set<UUID> boostedGhasts = new HashSet<>();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean(false);
    private final Object configFileLock = new Object();

    private NamespacedKey speedModifierKey;
    private BukkitTask updateTask;
    private Path configPath;

    private double normalSpeedMultiplier = DEFAULT_NORMAL_MULTIPLIER;
    private double aboveCloudsSpeedMultiplier = DEFAULT_ABOVE_CLOUDS_MULTIPLIER;
    private double cloudHeight = DEFAULT_CLOUD_HEIGHT;
    private boolean overworldOnlyCloudBoost = DEFAULT_OVERWORLD_ONLY;

    private long settingsVersion = 0L;
    private long lastWrittenVersion = -1L;
    private boolean saveInProgress = false;
    private boolean savePending = false;

    private record ConfigSnapshot(
            long version,
            double normalSpeedMultiplier,
            double aboveCloudsSpeedMultiplier,
            double cloudHeight,
            boolean overworldOnlyCloudBoost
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
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityMount(EntityMountEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }
        if (event.getMount() instanceof HappyGhast ghast && ghast.isValid() && !ghast.isDead()) {
            applySpeedModifier(ghast);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDismount(EntityDismountEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }
        if (!(event.getDismounted() instanceof HappyGhast ghast)) {
            return;
        }
        if (!hasOtherPlayerPassenger(ghast, player.getUniqueId())) {
            removeSpeedModifier(ghast);
            boostedGhasts.remove(ghast.getUniqueId());
        }
    }

    @EventHandler
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (boostedGhasts.isEmpty()) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            if (entity instanceof HappyGhast ghast && boostedGhasts.remove(ghast.getUniqueId())) {
                removeSpeedModifier(ghast);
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
            sendUsage(sender, label);
            return true;
        }

        String subcommand = args[0].toLowerCase(Locale.ROOT);
        return switch (subcommand) {
            case "reload" -> {
                if (args.length != 1) {
                    sendUsage(sender, label);
                } else {
                    startAsyncReload(sender);
                }
                yield true;
            }
            case "get" -> {
                handleGet(sender, label, args);
                yield true;
            }
            case "set" -> {
                handleSet(sender, label, args);
                yield true;
            }
            case "reset" -> {
                handleReset(sender, label, args);
                yield true;
            }
            default -> {
                sendUsage(sender, label);
                yield true;
            }
        };
    }

    private void sendUsage(CommandSender sender, String label) {
        sender.sendMessage(Component.text(
                "Usage: /" + label + " <get|set|reset|reload> [key] [value]",
                NamedTextColor.YELLOW
        ));
    }

    private void handleGet(CommandSender sender, String label, String[] args) {
        if (args.length == 1) {
            sender.sendMessage(Component.text("BetterGhasts settings (" + formatSettings() + ").", NamedTextColor.GREEN));
            return;
        }
        if (args.length != 2) {
            sendUsage(sender, label);
            return;
        }

        String key = args[1].toLowerCase(Locale.ROOT);
        String formatted = formatSettingValue(key);
        if (formatted == null) {
            sendUnknownKey(sender);
            return;
        }

        sender.sendMessage(Component.text(key + ": " + formatted, NamedTextColor.GREEN));
    }

    private void handleSet(CommandSender sender, String label, String[] args) {
        if (args.length != 3) {
            sendUsage(sender, label);
            return;
        }

        String key = args[1].toLowerCase(Locale.ROOT);
        String rawValue = args[2];

        switch (key) {
            case KEY_NORMAL_MULTIPLIER -> {
                Double parsed = parseMultiplier(sender, key, rawValue);
                if (parsed == null) {
                    return;
                }
                normalSpeedMultiplier = parsed;
            }
            case KEY_ABOVE_CLOUDS_MULTIPLIER -> {
                Double parsed = parseMultiplier(sender, key, rawValue);
                if (parsed == null) {
                    return;
                }
                aboveCloudsSpeedMultiplier = parsed;
            }
            case KEY_CLOUD_HEIGHT -> {
                Double parsed = parseFiniteDouble(rawValue);
                if (parsed == null) {
                    sender.sendMessage(Component.text(
                            "Value for " + key + " must be a finite number.",
                            NamedTextColor.RED
                    ));
                    return;
                }
                cloudHeight = parsed == 0.0 ? 0.0 : parsed;
            }
            case KEY_OVERWORLD_ONLY -> {
                Boolean parsed = parseStrictBoolean(rawValue);
                if (parsed == null) {
                    sender.sendMessage(Component.text(
                            "Value for " + key + " must be true or false.",
                            NamedTextColor.RED
                    ));
                    return;
                }
                overworldOnlyCloudBoost = parsed;
            }
            default -> {
                sendUnknownKey(sender);
                return;
            }
        }

        settingsVersion++;
        updateRiddenGhasts();
        queueAsyncSave(sender);
        sender.sendMessage(Component.text("Set " + key + " to " + formatSettingValue(key) + ".", NamedTextColor.GREEN));
    }

    private void handleReset(CommandSender sender, String label, String[] args) {
        if (args.length == 1) {
            resetToDefaults();
            settingsVersion++;
            updateRiddenGhasts();
            queueAsyncSave(sender);
            sender.sendMessage(Component.text(
                    "Reset all BetterGhasts settings to defaults (" + formatSettings() + ").",
                    NamedTextColor.GREEN
            ));
            return;
        }
        if (args.length != 2) {
            sendUsage(sender, label);
            return;
        }

        String key = args[1].toLowerCase(Locale.ROOT);
        switch (key) {
            case KEY_NORMAL_MULTIPLIER -> normalSpeedMultiplier = DEFAULT_NORMAL_MULTIPLIER;
            case KEY_ABOVE_CLOUDS_MULTIPLIER -> aboveCloudsSpeedMultiplier = DEFAULT_ABOVE_CLOUDS_MULTIPLIER;
            case KEY_CLOUD_HEIGHT -> cloudHeight = DEFAULT_CLOUD_HEIGHT;
            case KEY_OVERWORLD_ONLY -> overworldOnlyCloudBoost = DEFAULT_OVERWORLD_ONLY;
            default -> {
                sendUnknownKey(sender);
                return;
            }
        }

        settingsVersion++;
        updateRiddenGhasts();
        queueAsyncSave(sender);
        sender.sendMessage(Component.text("Reset " + key + " to " + formatSettingValue(key) + ".", NamedTextColor.GREEN));
    }

    private void sendUnknownKey(CommandSender sender) {
        sender.sendMessage(Component.text(
                "Unknown key. Valid keys: " + String.join(", ", CONFIG_KEYS),
                NamedTextColor.RED
        ));
    }

    private Double parseMultiplier(CommandSender sender, String key, String rawValue) {
        Double parsed = parseFiniteDouble(rawValue);
        if (parsed == null || parsed < MIN_SPEED_MULTIPLIER || parsed > MAX_SPEED_MULTIPLIER) {
            sender.sendMessage(Component.text(
                    "Value for " + key + " must be a number between "
                            + MIN_SPEED_MULTIPLIER + " and " + MAX_SPEED_MULTIPLIER + ".",
                    NamedTextColor.RED
            ));
            return null;
        }
        return parsed;
    }

    private Double parseFiniteDouble(String rawValue) {
        try {
            double value = Double.parseDouble(rawValue);
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Boolean parseStrictBoolean(String rawValue) {
        String normalized = rawValue.toLowerCase(Locale.ROOT);
        if ("true".equals(normalized)) {
            return Boolean.TRUE;
        }
        if ("false".equals(normalized)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private String formatSettingValue(String key) {
        return switch (key) {
            case KEY_NORMAL_MULTIPLIER -> normalSpeedMultiplier + "x";
            case KEY_ABOVE_CLOUDS_MULTIPLIER -> aboveCloudsSpeedMultiplier + "x";
            case KEY_CLOUD_HEIGHT -> Double.toString(cloudHeight);
            case KEY_OVERWORLD_ONLY -> Boolean.toString(overworldOnlyCloudBoost);
            default -> null;
        };
    }

    private ConfigSnapshot snapshotSettings() {
        return new ConfigSnapshot(
                settingsVersion,
                normalSpeedMultiplier,
                aboveCloudsSpeedMultiplier,
                cloudHeight,
                overworldOnlyCloudBoost
        );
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
                    String errorMessage = null;
                    try {
                        writeConfigAtomically(targetPath, snapshot);
                    } catch (IOException ex) {
                        errorMessage = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    }

                    if (!isEnabled()) {
                        return;
                    }

                    String finalError = errorMessage;
                    getServer().getScheduler().runTask(this, () -> {
                        try {
                            if (finalError != null) {
                                getLogger().warning("Failed to save config.yml: " + finalError);
                                if (isEnabled()) {
                                    CommandSender target = playerId != null ? getServer().getPlayer(playerId) : sender;
                                    if (target != null) {
                                        target.sendMessage(Component.text(
                                                "Updated in memory, but failed to save config.yml. Check the server console for details.",
                                                NamedTextColor.RED
                                        ));
                                    }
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
                    Files.move(
                            tempPath,
                            targetPath,
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE
                    );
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

    private static String renderConfigYaml(ConfigSnapshot snapshot) {
        return "# Speed multiplier applied to ridden Happy Ghasts (1.0 = vanilla speed, range 0.25 to 25.0).\n"
                + KEY_NORMAL_MULTIPLIER + ": " + snapshot.normalSpeedMultiplier() + "\n\n"
                + "# Speed multiplier applied to ridden Happy Ghasts above the clouds (1.0 = vanilla speed, range 0.25 to 25.0).\n"
                + KEY_ABOVE_CLOUDS_MULTIPLIER + ": " + snapshot.aboveCloudsSpeedMultiplier() + "\n\n"
                + "# Y-level at or above which a Happy Ghast counts as above the clouds.\n"
                + "# Vanilla Overworld clouds sit between Y=192 and Y=196.\n"
                + KEY_CLOUD_HEIGHT + ": " + snapshot.cloudHeight() + "\n\n"
                + "# Only apply the above-clouds boost in Overworld-type dimensions (where clouds exist).\n"
                + KEY_OVERWORLD_ONLY + ": " + snapshot.overworldOnlyCloudBoost() + "\n";
    }

    private void startAsyncReload(CommandSender sender) {
        if (saveInProgress || savePending) {
            sender.sendMessage(Component.text(
                    "A config save is in progress. Please try reloading again in a moment.",
                    NamedTextColor.YELLOW
            ));
            return;
        }
        if (!reloadInProgress.compareAndSet(false, true)) {
            sender.sendMessage(Component.text("A reload is already in progress.", NamedTextColor.YELLOW));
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
                    String errorMessage = null;

                    try {
                        synchronized (configFileLock) {
                            if (Files.notExists(targetPath)) {
                                missingFile = true;
                            } else {
                                String content = Files.readString(targetPath, StandardCharsets.UTF_8);
                                YamlConfiguration yaml = new YamlConfiguration();
                                yaml.loadFromString(content);
                                loaded = yaml;
                            }
                        }
                    } catch (IOException | InvalidConfigurationException ex) {
                        errorMessage = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    }

                    if (!isEnabled()) {
                        return;
                    }

                    YamlConfiguration finalLoaded = loaded;
                    boolean finalMissing = missingFile;
                    String finalError = errorMessage;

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
            String errorMessage
    ) {
        if (versionAtStart != settingsVersion) {
            if (target != null) {
                target.sendMessage(Component.text(
                        "Reload skipped because settings were changed via command while reloading.",
                        NamedTextColor.YELLOW
                ));
            }
            return;
        }

        if (errorMessage != null) {
            getLogger().warning("Failed to reload config.yml: " + errorMessage);
            if (target != null) {
                target.sendMessage(Component.text(
                        "Failed to reload config.yml. Check the server console for details. Keeping previous settings.",
                        NamedTextColor.RED
                ));
            }
            return;
        }

        if (missingFile) {
            resetToDefaults();
            updateRiddenGhasts();
            getLogger().warning("config.yml was not found; using default settings.");
            if (target != null) {
                target.sendMessage(Component.text(
                        "config.yml was not found; using default settings (" + formatSettings() + ").",
                        NamedTextColor.YELLOW
                ));
            }
            return;
        }

        loadSettings(loaded);
        updateRiddenGhasts();
        if (target != null) {
            target.sendMessage(Component.text(
                    "BetterGhasts reloaded (" + formatSettings() + ").",
                    NamedTextColor.GREEN
            ));
        }
    }

    private String formatSettings() {
        return "normal: " + normalSpeedMultiplier
                + "x, above clouds: " + aboveCloudsSpeedMultiplier
                + "x at Y >= " + cloudHeight
                + ", overworld only: " + overworldOnlyCloudBoost;
    }

    private void resetToDefaults() {
        normalSpeedMultiplier = DEFAULT_NORMAL_MULTIPLIER;
        aboveCloudsSpeedMultiplier = DEFAULT_ABOVE_CLOUDS_MULTIPLIER;
        cloudHeight = DEFAULT_CLOUD_HEIGHT;
        overworldOnlyCloudBoost = DEFAULT_OVERWORLD_ONLY;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            return List.of();
        }
        if (args.length == 1) {
            return filterByPrefix(SUBCOMMANDS, args[0]);
        }
        String subcommand = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2 && ("get".equals(subcommand) || "set".equals(subcommand) || "reset".equals(subcommand))) {
            return filterByPrefix(CONFIG_KEYS, args[1]);
        }
        if (args.length == 3 && "set".equals(subcommand)) {
            String key = args[1].toLowerCase(Locale.ROOT);
            List<String> suggestions = switch (key) {
                case KEY_NORMAL_MULTIPLIER -> NORMAL_MULTIPLIER_SUGGESTIONS;
                case KEY_ABOVE_CLOUDS_MULTIPLIER -> ABOVE_CLOUDS_SUGGESTIONS;
                case KEY_CLOUD_HEIGHT -> CLOUD_HEIGHT_SUGGESTIONS;
                case KEY_OVERWORLD_ONLY -> BOOLEAN_SUGGESTIONS;
                default -> List.of();
            };
            return filterByPrefix(suggestions, args[2]);
        }
        return List.of();
    }

    private List<String> filterByPrefix(List<String> options, String rawPrefix) {
        String prefix = rawPrefix.toLowerCase(Locale.ROOT);
        List<String> matches = new ArrayList<>();
        for (String option : options) {
            if (option.startsWith(prefix)) {
                matches.add(option);
            }
        }
        return matches;
    }

    private void loadSettings(FileConfiguration config) {
        normalSpeedMultiplier = readSpeedMultiplier(config, KEY_NORMAL_MULTIPLIER, DEFAULT_NORMAL_MULTIPLIER);
        aboveCloudsSpeedMultiplier = readSpeedMultiplier(
                config,
                KEY_ABOVE_CLOUDS_MULTIPLIER,
                DEFAULT_ABOVE_CLOUDS_MULTIPLIER
        );
        cloudHeight = readFiniteDouble(config, KEY_CLOUD_HEIGHT, DEFAULT_CLOUD_HEIGHT);
        overworldOnlyCloudBoost = readBoolean(config, KEY_OVERWORLD_ONLY, DEFAULT_OVERWORLD_ONLY);
    }

    private double readSpeedMultiplier(FileConfiguration config, String path, double defaultValue) {
        Double raw = readNumber(config, path, defaultValue);
        if (raw == null) {
            return defaultValue;
        }
        double value = raw;
        if (!Double.isFinite(value) || value <= 0.0) {
            getLogger().warning("Invalid value for '" + path + "' (" + value + "); using default " + defaultValue + ".");
            return defaultValue;
        }
        if (value < MIN_SPEED_MULTIPLIER) {
            getLogger().warning(
                    "Value for '" + path + "' (" + value + ") is below minimum "
                            + MIN_SPEED_MULTIPLIER + "; clamping to " + MIN_SPEED_MULTIPLIER + "."
            );
            return MIN_SPEED_MULTIPLIER;
        }
        if (value > MAX_SPEED_MULTIPLIER) {
            getLogger().warning(
                    "Value for '" + path + "' (" + value + ") exceeds maximum "
                            + MAX_SPEED_MULTIPLIER + "; clamping to " + MAX_SPEED_MULTIPLIER + "."
            );
            return MAX_SPEED_MULTIPLIER;
        }
        return value;
    }

    private double readFiniteDouble(FileConfiguration config, String path, double defaultValue) {
        Double raw = readNumber(config, path, defaultValue);
        if (raw == null) {
            return defaultValue;
        }
        double value = raw;
        if (!Double.isFinite(value)) {
            getLogger().warning("Invalid value for '" + path + "' (" + value + "); using default " + defaultValue + ".");
            return defaultValue;
        }
        return value;
    }

    private Double readNumber(FileConfiguration config, String path, double defaultValue) {
        if (!config.contains(path, true)) {
            return null;
        }
        Object raw = config.get(path, null);
        if (!(raw instanceof Number number)) {
            String typeName = raw == null ? "null" : raw.getClass().getSimpleName();
            getLogger().warning(
                    "Invalid type for '" + path + "' (expected number, got " + typeName
                            + "); using default " + defaultValue + "."
            );
            return null;
        }
        return number.doubleValue();
    }

    private boolean readBoolean(FileConfiguration config, String path, boolean defaultValue) {
        if (!config.contains(path, true)) {
            return defaultValue;
        }
        Object raw = config.get(path, null);
        if (!(raw instanceof Boolean bool)) {
            String typeName = raw == null ? "null" : raw.getClass().getSimpleName();
            getLogger().warning(
                    "Invalid type for '" + path + "' (expected boolean, got " + typeName
                            + "); using default " + defaultValue + "."
            );
            return defaultValue;
        }
        return bool;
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

        if (boostedGhasts.isEmpty()) {
            return;
        }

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

    private void applySpeedModifier(HappyGhast ghast) {
        AttributeInstance flyingSpeed = ghast.getAttribute(Attribute.FLYING_SPEED);
        if (flyingSpeed == null) {
            return;
        }

        double multiplier = isAboveClouds(ghast)
                ? aboveCloudsSpeedMultiplier
                : normalSpeedMultiplier;
        // Ridden Happy Ghast speed scales with FLYING_SPEED^2 in vanilla
        // (getRiddenInput multiplies by 3.9 * FLYING_SPEED, and travel multiplies by 5/3 * FLYING_SPEED).
        // Taking the square root makes the actual flight speed match the configured multiplier.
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

        AttributeModifier modifier = new AttributeModifier(
                speedModifierKey,
                targetAmount,
                AttributeModifier.Operation.MULTIPLY_SCALAR_1,
                EquipmentSlotGroup.ANY
        );
        flyingSpeed.addTransientModifier(modifier);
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
        if (overworldOnlyCloudBoost
                && ghast.getWorld().getEnvironment() != World.Environment.NORMAL) {
            return false;
        }
        return ghast.getLocation().getY() >= cloudHeight;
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
