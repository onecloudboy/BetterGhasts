package com.betterghasts;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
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
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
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
    private static final double MIN_CLOUD_HEIGHT = -2048.0;
    private static final double MAX_CLOUD_HEIGHT = 2048.0;
    private static final double CLOUD_HEIGHT_HYSTERESIS = 1.0;
    private static final long UPDATE_INTERVAL_TICKS = 2L;
    private static final double EPSILON = 1.0e-6;
    private static final int MAX_LOG_ERROR_LENGTH = 200;
    private static final String ADMIN_PERMISSION = "betterghasts.admin";
    private static final Pattern DECIMAL_PATTERN = Pattern.compile("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)");
    private static final Pattern LINE_BREAK_PATTERN = Pattern.compile("\\R");

    private static final String KEY_SPEED = "speed";
    private static final String KEY_CLOUD_SPEED = "cloud-speed";
    private static final String KEY_CLOUD_HEIGHT = "cloud-height";
    private static final List<String> CONFIG_KEYS = List.of(
            KEY_SPEED,
            KEY_CLOUD_SPEED,
            KEY_CLOUD_HEIGHT
    );
    private static final List<String> ARG1_OPTIONS = List.of(
            KEY_SPEED,
            KEY_CLOUD_SPEED,
            KEY_CLOUD_HEIGHT,
            "reset",
            "reload"
    );
    private static final List<String> SPEED_SUGGESTIONS = List.of("1.0", "2.0");
    private static final List<String> CLOUD_SPEED_SUGGESTIONS = List.of("1.0", "4.0");
    private static final List<String> CLOUD_HEIGHT_SUGGESTIONS = List.of("192.0", "196.0");

    // Palette
    private static final TextColor COLOR_BRAND = TextColor.color(0x7DD3FC);
    private static final TextColor COLOR_VALUE = TextColor.color(0xFFFFFF);
    private static final TextColor COLOR_LABEL = TextColor.color(0xA8B3C2);
    private static final TextColor COLOR_MUTED = TextColor.color(0x7B8794);
    private static final TextColor COLOR_SUCCESS = TextColor.color(0x86EFAC);
    private static final TextColor COLOR_WARNING = TextColor.color(0xFCD34D);
    private static final TextColor COLOR_ERROR = TextColor.color(0xF87171);
    private static final Component MESSAGE_PREFIX = Component.text()
            .append(Component.text("BetterGhasts", COLOR_BRAND))
            .append(Component.text(" › ", COLOR_MUTED))
            .build();

    private final Set<UUID> boostedGhasts = new HashSet<>();
    private final Set<UUID> cloudBoostedGhasts = new HashSet<>();
    private final Set<UUID> activeRiders = new HashSet<>();
    private final Set<UUID> scratchRiddenGhasts = new HashSet<>();
    private final Set<String> pendingDirtyKeys = new HashSet<>();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean(false);
    private final AtomicBoolean saveInProgress = new AtomicBoolean(false);
    private final Object configFileLock = new Object();

    private NamespacedKey speedModifierKey;
    private BukkitTask updateTask;
    private Path configPath;
    private String defaultConfigTemplate;

    private double speed = DEFAULT_SPEED;
    private double cloudSpeed = DEFAULT_CLOUD_SPEED;
    private double speedModifierAmount = computeModifierAmount(DEFAULT_SPEED);
    private double cloudSpeedModifierAmount = computeModifierAmount(DEFAULT_CLOUD_SPEED);
    private double cloudHeight = DEFAULT_CLOUD_HEIGHT;

    private long settingsVersion = 0L;
    private long lastWrittenVersion = -1L;
    private boolean savePending = false;
    private Set<String> inFlightKeys = Set.of();
    private UUID pendingSavePlayerId;
    private CommandSender pendingSaveNonPlayerSender;

    private record ConfigSnapshot(
            long version,
            double speed,
            double cloudSpeed,
            double cloudHeight,
            Set<String> dirtyKeys
    ) {}

    @Override
    public void onEnable() {
        speedModifierKey = new NamespacedKey(this, "flight_speed_boost");
        configPath = getDataFolder().toPath().resolve("config.yml");
        defaultConfigTemplate = loadDefaultConfigTemplate();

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
        syncRiddenGhasts();
    }

    @Override
    public void onDisable() {
        stopUpdateTask();

        if ((savePending || saveInProgress.get()) && configPath != null) {
            Set<String> keysToFlush = new HashSet<>(inFlightKeys);
            keysToFlush.addAll(pendingDirtyKeys);
            savePending = false;
            pendingDirtyKeys.clear();
            inFlightKeys = Set.of();
            pendingSavePlayerId = null;
            pendingSaveNonPlayerSender = null;
            if (!keysToFlush.isEmpty()) {
                try {
                    writeConfigAtomically(configPath, snapshotSettings(Set.copyOf(keysToFlush)));
                } catch (IOException ex) {
                    getLogger().warning("Failed to flush config.yml on disable: " + sanitizeForLog(ex.getMessage()));
                }
            }
        }

        removeAllBoostedModifiers();
        cloudBoostedGhasts.clear();
        activeRiders.clear();
        scratchRiddenGhasts.clear();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityMount(EntityMountEvent event) {
        if (event.getEntity() instanceof Player player
                && event.getMount() instanceof HappyGhast ghast
                && ghast.isValid() && !ghast.isDead()) {
            activeRiders.add(player.getUniqueId());
            applySpeedModifier(ghast);
            ensureUpdateTaskRunning();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player.getVehicle() instanceof HappyGhast ghast
                && ghast.isValid() && !ghast.isDead()) {
            activeRiders.add(player.getUniqueId());
            applySpeedModifier(ghast);
            ensureUpdateTaskRunning();
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        activeRiders.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDismount(EntityDismountEvent event) {
        if (event.getEntity() instanceof Player player
                && event.getDismounted() instanceof HappyGhast ghast) {
            UUID playerId = player.getUniqueId();
            activeRiders.remove(playerId);
            if (!hasOtherPlayerPassenger(ghast, playerId)) {
                UUID ghastId = ghast.getUniqueId();
                if (boostedGhasts.remove(ghastId)) {
                    removeSpeedModifier(ghast);
                }
                cloudBoostedGhasts.remove(ghastId);
            }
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
            sender.sendMessage(prefixed("You do not have permission to use this command.", COLOR_ERROR));
            return true;
        }

        if (args.length == 0) {
            sendSettingsCard(sender, label);
            return true;
        }

        String arg = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            switch (arg) {
                case "reload" -> startAsyncReload(sender);
                case "reset" -> {
                    resetToDefaults();
                    pendingDirtyKeys.addAll(CONFIG_KEYS);
                    settingsVersion++;
                    syncRiddenGhasts();
                    queueAsyncSave(sender);
                    sender.sendMessage(prefixedWithSettings("Reset to defaults", COLOR_SUCCESS));
                }
                default -> {
                    if (!sendSingleSetting(sender, label, arg)) {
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
            return filterByPrefix(ARG1_OPTIONS, prefix);
        }
        if (args.length == 2) {
            String key = args[0].toLowerCase(Locale.ROOT);
            List<String> suggestions = switch (key) {
                case KEY_SPEED -> SPEED_SUGGESTIONS;
                case KEY_CLOUD_SPEED -> CLOUD_SPEED_SUGGESTIONS;
                case KEY_CLOUD_HEIGHT -> CLOUD_HEIGHT_SUGGESTIONS;
                default -> List.of();
            };
            if (suggestions.isEmpty()) {
                return List.of();
            }
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return filterByPrefix(suggestions, prefix);
        }
        return List.of();
    }

    private static List<String> filterByPrefix(List<String> options, String prefix) {
        List<String> matches = new ArrayList<>(options.size());
        for (String option : options) {
            if (option.startsWith(prefix)) {
                matches.add(option);
            }
        }
        return matches;
    }

    private void sendUsage(CommandSender sender, String label) {
        boolean interactive = sender instanceof Player;
        String base = "/" + label;
        sender.sendMessage(Component.text()
                .append(cardHeader("Usage"))
                .append(Component.newline())
                .append(buildUsageRow(interactive, base, null, "Show settings", base))
                .append(Component.newline())
                .append(buildUsageRow(interactive, base, "<key> [value]", "Set a value", base + " "))
                .append(Component.newline())
                .append(buildUsageRow(interactive, base, "reset", "Restore defaults", base + " reset"))
                .append(Component.newline())
                .append(buildUsageRow(interactive, base, "reload", "Reload config.yml", base + " reload"))
                .append(Component.newline())
                .append(cardRow(Component.text("Keys: " + String.join(", ", CONFIG_KEYS), COLOR_MUTED)))
                .build());
    }

    private static Component buildUsageRow(
            boolean interactive,
            String baseCommand,
            String argsText,
            String description,
            String suggestCommand
    ) {
        TextComponent.Builder content = Component.text()
                .append(Component.text(baseCommand, COLOR_BRAND));
        if (argsText != null) {
            content.append(Component.text(" " + argsText, COLOR_VALUE));
        }
        content.append(Component.text(" - ", COLOR_MUTED))
                .append(Component.text(description, COLOR_LABEL));

        Component row = cardRow(content.build());
        if (!interactive) {
            return row;
        }
        return row.hoverEvent(HoverEvent.showText(Component.text("Click to fill " + suggestCommand, COLOR_MUTED)))
                .clickEvent(ClickEvent.suggestCommand(suggestCommand));
    }

    private void sendSettingsCard(CommandSender sender, String label) {
        boolean interactive = sender instanceof Player;
        TextComponent.Builder message = Component.text().append(cardHeader("Settings"));
        for (String key : CONFIG_KEYS) {
            message.append(Component.newline()).append(buildSettingRow(interactive, label, key));
        }
        sender.sendMessage(message.build());
    }

    private Component buildSettingRow(boolean interactive, String label, String key) {
        double current = currentSettingValue(key);
        Component row = cardRow(Component.text()
                .append(Component.text(key + " ", COLOR_LABEL))
                .append(Component.text(formatSettingValue(key, current), COLOR_VALUE))
                .build());
        if (!interactive) {
            return row;
        }
        String suggest = "/" + label + " " + key + " ";
        Component tooltip = Component.text()
                .append(Component.text(settingMeta(key), COLOR_LABEL))
                .append(Component.newline())
                .append(Component.text("Click to edit", COLOR_MUTED))
                .build();
        return row.hoverEvent(HoverEvent.showText(tooltip))
                .clickEvent(ClickEvent.suggestCommand(suggest));
    }

    private boolean sendSingleSetting(CommandSender sender, String label, String key) {
        if (!CONFIG_KEYS.contains(key)) {
            return false;
        }
        double current = currentSettingValue(key);
        Component body = Component.text()
                .append(Component.text(key + " ", COLOR_LABEL))
                .append(Component.text(formatSettingValue(key, current), COLOR_VALUE))
                .append(Component.text(" (" + settingMeta(key) + ")", COLOR_MUTED))
                .build();
        Component message = prefixed(body);
        if (sender instanceof Player) {
            String suggest = "/" + label + " " + key + " ";
            message = message.hoverEvent(HoverEvent.showText(Component.text("Click to edit", COLOR_MUTED)))
                    .clickEvent(ClickEvent.suggestCommand(suggest));
        }
        sender.sendMessage(message);
        return true;
    }

    private boolean applySetting(CommandSender sender, String key, String rawValue) {
        double oldValue;
        double newValue;
        switch (key) {
            case KEY_SPEED -> {
                Double value = parseBoundedDecimal(sender, key, rawValue, MIN_SPEED, MAX_SPEED);
                if (value == null) {
                    return true;
                }
                oldValue = speed;
                newValue = value;
                setSpeed(newValue);
            }
            case KEY_CLOUD_SPEED -> {
                Double value = parseBoundedDecimal(sender, key, rawValue, MIN_SPEED, MAX_SPEED);
                if (value == null) {
                    return true;
                }
                oldValue = cloudSpeed;
                newValue = value;
                setCloudSpeed(newValue);
            }
            case KEY_CLOUD_HEIGHT -> {
                Double value = parseBoundedDecimal(sender, key, rawValue, MIN_CLOUD_HEIGHT, MAX_CLOUD_HEIGHT);
                if (value == null) {
                    return true;
                }
                oldValue = cloudHeight;
                newValue = value;
                cloudHeight = newValue;
            }
            default -> {
                return false;
            }
        }

        pendingDirtyKeys.add(key);
        settingsVersion++;
        syncRiddenGhasts();
        queueAsyncSave(sender);

        String formattedNew = formatSettingValue(key, newValue);
        if (Math.abs(newValue - oldValue) <= EPSILON) {
            sender.sendMessage(prefixed(Component.text()
                    .append(Component.text(key + " already ", COLOR_LABEL))
                    .append(Component.text(formattedNew, COLOR_VALUE))
                    .build()));
        } else {
            sender.sendMessage(prefixed(Component.text()
                    .append(Component.text(key + " ", COLOR_LABEL))
                    .append(Component.text(formatSettingValue(key, oldValue), COLOR_VALUE))
                    .append(Component.text(" → ", COLOR_MUTED))
                    .append(Component.text(formattedNew, COLOR_SUCCESS))
                    .build()));
        }
        return true;
    }

    private Double parseBoundedDecimal(CommandSender sender, String key, String rawValue, double min, double max) {
        Double value = parseDecimalDouble(rawValue);
        if (value == null || value < min || value > max) {
            sender.sendMessage(prefixed(Component.text()
                    .append(Component.text(key, COLOR_VALUE))
                    .append(Component.text(" must be a decimal number between ", COLOR_ERROR))
                    .append(Component.text(Double.toString(min), COLOR_VALUE))
                    .append(Component.text(" and ", COLOR_ERROR))
                    .append(Component.text(Double.toString(max), COLOR_VALUE))
                    .append(Component.text(".", COLOR_ERROR))
                    .build()));
            return null;
        }
        return value;
    }

    private Double parseDecimalDouble(String rawValue) {
        if (!DECIMAL_PATTERN.matcher(rawValue).matches()) {
            return null;
        }
        double value = Double.parseDouble(rawValue);
        if (!Double.isFinite(value)) {
            return null;
        }
        return value == 0.0 ? 0.0 : value;
    }

    private double currentSettingValue(String key) {
        return switch (key) {
            case KEY_SPEED -> speed;
            case KEY_CLOUD_SPEED -> cloudSpeed;
            case KEY_CLOUD_HEIGHT -> cloudHeight;
            default -> throw new IllegalArgumentException("Unknown key: " + key);
        };
    }

    private static String formatSettingValue(String key, double value) {
        return KEY_CLOUD_HEIGHT.equals(key) ? Double.toString(value) : value + "x";
    }

    private static String settingMeta(String key) {
        return switch (key) {
            case KEY_SPEED -> "default " + DEFAULT_SPEED + "x, " + MIN_SPEED + " to " + MAX_SPEED;
            case KEY_CLOUD_SPEED -> "default " + DEFAULT_CLOUD_SPEED + "x, " + MIN_SPEED + " to " + MAX_SPEED;
            case KEY_CLOUD_HEIGHT -> "default " + DEFAULT_CLOUD_HEIGHT + ", " + MIN_CLOUD_HEIGHT + " to " + MAX_CLOUD_HEIGHT;
            default -> throw new IllegalArgumentException("Unknown key: " + key);
        };
    }

    private Component formatSettingsInline() {
        return Component.text()
                .append(Component.text(KEY_SPEED + " ", COLOR_LABEL))
                .append(Component.text(speed + "x", COLOR_VALUE))
                .append(Component.text(", ", COLOR_MUTED))
                .append(Component.text(KEY_CLOUD_SPEED + " ", COLOR_LABEL))
                .append(Component.text(cloudSpeed + "x", COLOR_VALUE))
                .append(Component.text(", ", COLOR_MUTED))
                .append(Component.text(KEY_CLOUD_HEIGHT + " ", COLOR_LABEL))
                .append(Component.text(Double.toString(cloudHeight), COLOR_VALUE))
                .build();
    }

    private static Component prefixed(Component body) {
        return MESSAGE_PREFIX.append(body);
    }

    private static Component prefixed(String text, TextColor color) {
        return MESSAGE_PREFIX.append(Component.text(text, color));
    }

    private Component prefixedWithSettings(String text, TextColor color) {
        return MESSAGE_PREFIX.append(Component.text()
                .append(Component.text(text, color))
                .append(Component.text(" (", COLOR_MUTED))
                .append(formatSettingsInline())
                .append(Component.text(")", COLOR_MUTED))
                .build());
    }

    private static Component cardHeader(String section) {
        return Component.text()
                .append(Component.text("BetterGhasts", COLOR_BRAND))
                .append(Component.text(" (", COLOR_MUTED))
                .append(Component.text(section, COLOR_LABEL))
                .append(Component.text(")", COLOR_MUTED))
                .build();
    }

    private static Component cardRow(Component content) {
        return Component.text()
                .append(Component.text("│ ", COLOR_MUTED))
                .append(content)
                .build();
    }

    private void resetToDefaults() {
        setSpeed(DEFAULT_SPEED);
        setCloudSpeed(DEFAULT_CLOUD_SPEED);
        cloudHeight = DEFAULT_CLOUD_HEIGHT;
    }

    private static double computeModifierAmount(double multiplier) {
        // Vanilla Happy Ghast speed scales with FLYING_SPEED^2
        // (getRiddenInput uses 3.9 * FLYING_SPEED; travel uses 5/3 * FLYING_SPEED).
        // Entity.getInputVector normalizes input length above 1.0, so diagonal or
        // ascending flight begins saturating earlier (~13.1x / ~8.8x) than level
        // straight flight (~26.3x).
        return Math.sqrt(multiplier) - 1.0;
    }

    private void setSpeed(double value) {
        speed = value;
        speedModifierAmount = computeModifierAmount(value);
    }

    private void setCloudSpeed(double value) {
        cloudSpeed = value;
        cloudSpeedModifierAmount = computeModifierAmount(value);
    }

    private ConfigSnapshot snapshotSettings(Set<String> immutableDirtyKeys) {
        return new ConfigSnapshot(settingsVersion, speed, cloudSpeed, cloudHeight, immutableDirtyKeys);
    }

    private void queueAsyncSave(CommandSender sender) {
        UUID playerId = sender instanceof Player player ? player.getUniqueId() : null;
        CommandSender nonPlayerSender = playerId == null ? sender : null;
        queueAsyncSave(playerId, nonPlayerSender);
    }

    private void queueAsyncSave(UUID playerId, CommandSender nonPlayerSender) {
        if (!saveInProgress.compareAndSet(false, true)) {
            savePending = true;
            pendingSavePlayerId = playerId;
            pendingSaveNonPlayerSender = nonPlayerSender;
            return;
        }

        Set<String> keysToWrite = Set.copyOf(pendingDirtyKeys);
        pendingDirtyKeys.clear();
        inFlightKeys = keysToWrite;
        ConfigSnapshot snapshot = snapshotSettings(keysToWrite);
        Path targetPath = configPath;

        try {
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                boolean handedOff = false;
                try {
                    boolean failed = false;
                    try {
                        writeConfigAtomically(targetPath, snapshot);
                    } catch (Exception ex) {
                        failed = true;
                        String error = sanitizeForLog(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                        getLogger().warning("Failed to save config.yml: " + error);
                    }

                    if (!isEnabled()) {
                        return;
                    }

                    boolean finalFailed = failed;
                    getServer().getScheduler().runTask(this, () -> {
                        try {
                            if (finalFailed) {
                                pendingDirtyKeys.addAll(inFlightKeys);
                                CommandSender target = playerId != null ? getServer().getPlayer(playerId) : nonPlayerSender;
                                if (target != null) {
                                    target.sendMessage(prefixed(
                                            "Updated in memory, but failed to save config.yml. Check console.",
                                            COLOR_ERROR
                                    ));
                                }
                            }
                        } finally {
                            inFlightKeys = Set.of();
                            saveInProgress.set(false);
                            if (savePending) {
                                UUID retryPlayerId = pendingSavePlayerId;
                                CommandSender retryNonPlayer = pendingSaveNonPlayerSender;
                                pendingSavePlayerId = null;
                                pendingSaveNonPlayerSender = null;
                                savePending = false;
                                queueAsyncSave(retryPlayerId, retryNonPlayer);
                            }
                        }
                    });
                    handedOff = true;
                } catch (IllegalPluginAccessException ignored) {
                    // Plugin disabled while async save was finishing.
                } finally {
                    if (!handedOff) {
                        saveInProgress.set(false);
                    }
                }
            });
        } catch (IllegalPluginAccessException ex) {
            pendingDirtyKeys.addAll(inFlightKeys);
            inFlightKeys = Set.of();
            saveInProgress.set(false);
            getLogger().warning("Could not schedule async config save: " + sanitizeForLog(ex.getMessage()));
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
            String content;
            if (Files.exists(targetPath)) {
                content = updateConfigContent(Files.readString(targetPath, StandardCharsets.UTF_8), snapshot);
            } else {
                ConfigSnapshot fullSnapshot = new ConfigSnapshot(
                        snapshot.version(),
                        snapshot.speed(),
                        snapshot.cloudSpeed(),
                        snapshot.cloudHeight(),
                        Set.copyOf(CONFIG_KEYS)
                );
                content = updateConfigContent(defaultConfigTemplate, fullSnapshot);
            }

            Path tempPath = targetPath.resolveSibling(targetPath.getFileName() + ".tmp");
            boolean moved = false;
            try {
                Files.writeString(tempPath, content, StandardCharsets.UTF_8);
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

    // Caller must hold configFileLock and verify targetPath does not exist.
    private void createDefaultConfigIfMissing(Path targetPath) throws IOException {
        Path parent = targetPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            Files.writeString(
                    targetPath,
                    defaultConfigTemplate,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW
            );
        } catch (FileAlreadyExistsException ignored) {
            // Created concurrently; leave the new file intact.
        }
    }

    private static String updateConfigContent(String existing, ConfigSnapshot snapshot) {
        String lineSep = existing.contains("\r\n") ? "\r\n" : "\n";
        String[] rawLines = LINE_BREAK_PATTERN.split(existing, -1);
        int lineCount = rawLines.length;
        if (lineCount > 0 && rawLines[lineCount - 1].isEmpty()) {
            lineCount--;
        }

        int keyCount = CONFIG_KEYS.size();
        String[] formattedValues = new String[keyCount];
        Set<String> remaining = new HashSet<>(snapshot.dirtyKeys());
        for (int k = 0; k < keyCount; k++) {
            String key = CONFIG_KEYS.get(k);
            if (remaining.contains(key)) {
                formattedValues[k] = snapshotValueString(snapshot, key);
            }
        }

        StringBuilder out = new StringBuilder(existing.length() + 64);
        for (int i = 0; i < lineCount; i++) {
            String line = rawLines[i];
            for (int k = 0; k < keyCount; k++) {
                String formatted = formattedValues[k];
                if (formatted == null) {
                    continue;
                }
                String key = CONFIG_KEYS.get(k);
                String updated = replaceTopLevelKey(line, key, formatted);
                if (updated != null) {
                    line = updated;
                    remaining.remove(key);
                    break;
                }
            }
            out.append(line).append(lineSep);
        }

        for (int k = 0; k < keyCount; k++) {
            String key = CONFIG_KEYS.get(k);
            if (remaining.contains(key)) {
                out.append(key).append(": ").append(formattedValues[k]).append(lineSep);
            }
        }
        return out.toString();
    }

    private static String snapshotValueString(ConfigSnapshot s, String key) {
        return switch (key) {
            case KEY_SPEED -> Double.toString(s.speed());
            case KEY_CLOUD_SPEED -> Double.toString(s.cloudSpeed());
            case KEY_CLOUD_HEIGHT -> Double.toString(s.cloudHeight());
            default -> throw new IllegalArgumentException("Unknown key: " + key);
        };
    }

    private static String replaceTopLevelKey(String line, String key, String formattedValue) {
        if (!line.startsWith(key)) {
            return null;
        }
        int pos = key.length();
        while (pos < line.length() && (line.charAt(pos) == ' ' || line.charAt(pos) == '\t')) {
            pos++;
        }
        if (pos >= line.length() || line.charAt(pos) != ':') {
            return null;
        }
        pos++;
        int afterColon = pos;
        boolean hasTab = false;
        while (pos < line.length() && (line.charAt(pos) == ' ' || line.charAt(pos) == '\t')) {
            if (line.charAt(pos) == '\t') {
                hasTab = true;
            }
            pos++;
        }
        String prefix = (pos == afterColon || hasTab)
                ? line.substring(0, afterColon) + " "
                : line.substring(0, pos);
        int commentIdx = line.indexOf('#', pos);
        if (commentIdx >= 0) {
            int wsStart = commentIdx;
            while (wsStart > pos && (line.charAt(wsStart - 1) == ' ' || line.charAt(wsStart - 1) == '\t')) {
                wsStart--;
            }
            String commentPrefix = wsStart == commentIdx ? " " : "";
            return prefix + formattedValue + commentPrefix + line.substring(wsStart);
        }
        return prefix + formattedValue;
    }

    private String loadDefaultConfigTemplate() {
        try (InputStream stream = getResource("config.yml")) {
            if (stream != null) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException ex) {
            getLogger().warning("Failed to read bundled config.yml template: " + sanitizeForLog(ex.getMessage()));
        }
        throw new IllegalStateException("Bundled config.yml resource is missing or unreadable.");
    }

    private void startAsyncReload(CommandSender sender) {
        if (saveInProgress.get() || savePending) {
            sender.sendMessage(prefixed("Config save in progress. Try reloading shortly.", COLOR_WARNING));
            return;
        }
        if (!reloadInProgress.compareAndSet(false, true)) {
            sender.sendMessage(prefixed("Reload already in progress.", COLOR_WARNING));
            return;
        }

        Path targetPath = configPath;
        long versionAtStart = settingsVersion;
        UUID playerId = sender instanceof Player player ? player.getUniqueId() : null;
        CommandSender nonPlayerSender = playerId == null ? sender : null;

        try {
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                boolean handedOff = false;
                try {
                    YamlConfiguration loaded = null;
                    boolean missingFile = false;
                    boolean failed = false;

                    try {
                        synchronized (configFileLock) {
                            if (Files.notExists(targetPath)) {
                                missingFile = true;
                                createDefaultConfigIfMissing(targetPath);
                            } else {
                                YamlConfiguration yaml = new YamlConfiguration();
                                yaml.loadFromString(Files.readString(targetPath, StandardCharsets.UTF_8));
                                loaded = yaml;
                            }
                        }
                    } catch (IOException | InvalidConfigurationException | RuntimeException ex) {
                        failed = true;
                        String error = sanitizeForLog(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                        getLogger().warning("Failed to reload config.yml: " + error);
                    }

                    if (!isEnabled()) {
                        return;
                    }

                    YamlConfiguration finalLoaded = loaded;
                    boolean finalMissing = missingFile;
                    boolean finalFailed = failed;
                    getServer().getScheduler().runTask(this, () -> {
                        try {
                            CommandSender target = playerId != null ? getServer().getPlayer(playerId) : nonPlayerSender;
                            finishReload(target, versionAtStart, finalLoaded, finalMissing, finalFailed);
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
            sender.sendMessage(prefixed("Could not schedule reload.", COLOR_ERROR));
        }
    }

    private void finishReload(
            CommandSender target,
            long versionAtStart,
            YamlConfiguration loaded,
            boolean missingFile,
            boolean failed
    ) {
        if (versionAtStart != settingsVersion) {
            if (target != null) {
                target.sendMessage(prefixed("Reload skipped because settings changed while reloading.", COLOR_WARNING));
            }
            return;
        }
        if (failed) {
            if (target != null) {
                target.sendMessage(prefixed("Failed to reload config.yml. Check console. Keeping previous settings.", COLOR_ERROR));
            }
            return;
        }
        if (missingFile) {
            resetToDefaults();
            pendingDirtyKeys.clear();
            syncRiddenGhasts();
            getLogger().warning("config.yml was not found; recreated default config.");
            if (target != null) {
                target.sendMessage(prefixedWithSettings("config.yml not found; recreated defaults", COLOR_WARNING));
            }
            return;
        }

        loadSettings(loaded);
        pendingDirtyKeys.clear();
        syncRiddenGhasts();
        if (target != null) {
            target.sendMessage(prefixedWithSettings("Reloaded", COLOR_SUCCESS));
        }
    }

    private void loadSettings(FileConfiguration config) {
        for (String key : config.getKeys(false)) {
            if (!CONFIG_KEYS.contains(key)) {
                getLogger().warning(
                        "Unknown config key '" + sanitizeForLog(key)
                                + "' ignored. Valid keys: " + String.join(", ", CONFIG_KEYS) + "."
                );
            }
        }
        setSpeed(readClampedDouble(config, KEY_SPEED, DEFAULT_SPEED, MIN_SPEED, MAX_SPEED, true));
        setCloudSpeed(readClampedDouble(config, KEY_CLOUD_SPEED, DEFAULT_CLOUD_SPEED, MIN_SPEED, MAX_SPEED, true));
        cloudHeight = readClampedDouble(
                config,
                KEY_CLOUD_HEIGHT,
                DEFAULT_CLOUD_HEIGHT,
                MIN_CLOUD_HEIGHT,
                MAX_CLOUD_HEIGHT,
                false
        );
    }

    private double readClampedDouble(
            FileConfiguration config,
            String path,
            double defaultValue,
            double min,
            double max,
            boolean requirePositive
    ) {
        Double raw = readNumber(config, path, defaultValue);
        if (raw == null) {
            return defaultValue;
        }
        double value = raw;
        if (!Double.isFinite(value) || (requirePositive && value <= 0.0)) {
            getLogger().warning("Invalid value for '" + path + "' (" + value + "); using default " + defaultValue + ".");
            return defaultValue;
        }
        if (value < min) {
            getLogger().warning("Value for '" + path + "' (" + value + ") is below " + min + "; clamping to " + min + ".");
            return min;
        }
        if (value > max) {
            getLogger().warning("Value for '" + path + "' (" + value + ") exceeds " + max + "; clamping to " + max + ".");
            return max;
        }
        return value == 0.0 ? 0.0 : value;
    }

    private Double readNumber(FileConfiguration config, String path, double defaultValue) {
        Object raw = config.get(path, null);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Number number)) {
            getLogger().warning(
                    "Invalid type for '" + path + "' (expected number, got "
                            + raw.getClass().getSimpleName() + "); using default " + defaultValue + "."
            );
            return null;
        }
        return number.doubleValue();
    }

    private static String sanitizeForLog(String text) {
        if (text == null || text.isEmpty()) {
            return "unknown error";
        }
        StringBuilder out = new StringBuilder(Math.min(text.length(), MAX_LOG_ERROR_LENGTH));
        boolean lastSpace = false;
        for (int i = 0; i < text.length() && out.length() < MAX_LOG_ERROR_LENGTH; i++) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t' || Character.isISOControl(c)) {
                if (!lastSpace && !out.isEmpty()) {
                    out.append(' ');
                    lastSpace = true;
                }
            } else {
                out.append(c);
                lastSpace = (c == ' ');
            }
        }
        return out.toString().trim();
    }

    private void syncRiddenGhasts() {
        if (updateRiddenGhasts(true)) {
            ensureUpdateTaskRunning();
        } else {
            stopUpdateTask();
        }
    }

    private void pollRiddenGhasts() {
        if (!updateRiddenGhasts(false)) {
            stopUpdateTask();
        }
    }

    private void ensureUpdateTaskRunning() {
        if (updateTask == null && isEnabled()) {
            updateTask = getServer().getScheduler().runTaskTimer(
                    this,
                    this::pollRiddenGhasts,
                    UPDATE_INTERVAL_TICKS,
                    UPDATE_INTERVAL_TICKS
            );
        }
    }

    private void stopUpdateTask() {
        if (updateTask != null) {
            updateTask.cancel();
            updateTask = null;
        }
    }

    private boolean updateRiddenGhasts(boolean scanAllPlayers) {
        scratchRiddenGhasts.clear();
        try {
            if (scanAllPlayers) {
                activeRiders.clear();
                for (Player player : getServer().getOnlinePlayers()) {
                    if (player.getVehicle() instanceof HappyGhast ghast && ghast.isValid() && !ghast.isDead()) {
                        activeRiders.add(player.getUniqueId());
                        UUID ghastId = ghast.getUniqueId();
                        if (scratchRiddenGhasts.add(ghastId)) {
                            applySpeedModifier(ghast, ghastId);
                        }
                    }
                }
            } else {
                Iterator<UUID> riderIterator = activeRiders.iterator();
                while (riderIterator.hasNext()) {
                    Player player = getServer().getPlayer(riderIterator.next());
                    if (player != null && player.isOnline()
                            && player.getVehicle() instanceof HappyGhast ghast
                            && ghast.isValid() && !ghast.isDead()) {
                        UUID ghastId = ghast.getUniqueId();
                        if (scratchRiddenGhasts.add(ghastId)) {
                            applySpeedModifier(ghast, ghastId);
                        }
                    } else {
                        riderIterator.remove();
                    }
                }
            }

            if (scratchRiddenGhasts.isEmpty()) {
                removeAllBoostedModifiers();
                cloudBoostedGhasts.clear();
                return false;
            }

            if (!boostedGhasts.isEmpty()) {
                Iterator<UUID> iterator = boostedGhasts.iterator();
                while (iterator.hasNext()) {
                    UUID id = iterator.next();
                    if (!scratchRiddenGhasts.contains(id)) {
                        Entity entity = getServer().getEntity(id);
                        if (entity instanceof HappyGhast ghast) {
                            removeSpeedModifier(ghast);
                        }
                        iterator.remove();
                    }
                }
            }

            if (!cloudBoostedGhasts.isEmpty()) {
                cloudBoostedGhasts.retainAll(scratchRiddenGhasts);
            }
            return true;
        } finally {
            scratchRiddenGhasts.clear();
        }
    }

    private void removeAllBoostedModifiers() {
        if (boostedGhasts.isEmpty()) {
            return;
        }
        for (UUID id : boostedGhasts) {
            Entity entity = getServer().getEntity(id);
            if (entity instanceof HappyGhast ghast) {
                removeSpeedModifier(ghast);
            }
        }
        boostedGhasts.clear();
    }

    private void applySpeedModifier(HappyGhast ghast) {
        applySpeedModifier(ghast, ghast.getUniqueId());
    }

    private void applySpeedModifier(HappyGhast ghast, UUID ghastId) {
        AttributeInstance flyingSpeed = ghast.getAttribute(Attribute.FLYING_SPEED);
        if (flyingSpeed == null) {
            return;
        }

        double targetAmount = isAboveClouds(ghast, ghastId) ? cloudSpeedModifierAmount : speedModifierAmount;
        if (Math.abs(targetAmount) <= EPSILON) {
            if (boostedGhasts.remove(ghastId)) {
                flyingSpeed.removeModifier(speedModifierKey);
            }
            return;
        }

        AttributeModifier existing = flyingSpeed.getModifier(speedModifierKey);
        if (existing != null) {
            if (existing.getOperation() == AttributeModifier.Operation.MULTIPLY_SCALAR_1
                    && Math.abs(existing.getAmount() - targetAmount) <= EPSILON) {
                boostedGhasts.add(ghastId);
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
        boostedGhasts.add(ghastId);
    }

    private void removeSpeedModifier(HappyGhast ghast) {
        AttributeInstance flyingSpeed = ghast.getAttribute(Attribute.FLYING_SPEED);
        if (flyingSpeed != null) {
            flyingSpeed.removeModifier(speedModifierKey);
        }
    }

    private boolean isAboveClouds(HappyGhast ghast, UUID ghastId) {
        World.Environment environment = ghast.getWorld().getEnvironment();
        if (environment == World.Environment.NETHER || environment == World.Environment.THE_END) {
            cloudBoostedGhasts.remove(ghastId);
            return false;
        }

        // Fallback during EntityMountEvent before the passenger list is updated.
        boolean foundPlayer = false;
        double y = 0.0;
        for (Entity passenger : ghast.getPassengers()) {
            if (passenger instanceof Player player && player.isOnline()) {
                y = player.getY();
                foundPlayer = true;
                break;
            }
        }
        if (!foundPlayer) {
            y = ghast.getY() + ghast.getHeight();
        }

        boolean wasAbove = cloudBoostedGhasts.contains(ghastId);
        double threshold = wasAbove ? cloudHeight - CLOUD_HEIGHT_HYSTERESIS : cloudHeight;
        boolean isAbove = y >= threshold;
        if (isAbove != wasAbove) {
            if (isAbove) {
                cloudBoostedGhasts.add(ghastId);
            } else {
                cloudBoostedGhasts.remove(ghastId);
            }
        }
        return isAbove;
    }

    private boolean hasOtherPlayerPassenger(HappyGhast ghast, UUID excludedPlayerId) {
        for (Entity passenger : ghast.getPassengers()) {
            if (passenger instanceof Player player
                    && player.isOnline()
                    && !player.getUniqueId().equals(excludedPlayerId)) {
                return true;
            }
        }
        return false;
    }
}
