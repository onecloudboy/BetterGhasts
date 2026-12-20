package com.betterghasts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
    private static final double MAX_SPEED_MULTIPLIER = 25.0;
    private static final double DEFAULT_CLOUD_HEIGHT = 196.0;
    private static final boolean DEFAULT_OVERWORLD_ONLY = true;
    private static final long UPDATE_INTERVAL_TICKS = 2L;
    private static final double EPSILON = 1.0e-6;
    private static final String ADMIN_PERMISSION = "betterghasts.admin";

    private final Set<UUID> boostedGhasts = new HashSet<>();
    private final AtomicBoolean reloadInProgress = new AtomicBoolean(false);

    private NamespacedKey speedModifierKey;
    private BukkitTask updateTask;

    private double normalSpeedMultiplier = DEFAULT_NORMAL_MULTIPLIER;
    private double aboveCloudsSpeedMultiplier = DEFAULT_ABOVE_CLOUDS_MULTIPLIER;
    private double cloudHeight = DEFAULT_CLOUD_HEIGHT;
    private boolean overworldOnlyCloudBoost = DEFAULT_OVERWORLD_ONLY;

    @Override
    public void onEnable() {
        speedModifierKey = new NamespacedKey(this, "flight_speed_boost");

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

        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            startAsyncReload(sender);
            return true;
        }

        sender.sendMessage(Component.text("Usage: /" + label + " reload", NamedTextColor.YELLOW));
        return true;
    }

    private void startAsyncReload(CommandSender sender) {
        if (!reloadInProgress.compareAndSet(false, true)) {
            sender.sendMessage(Component.text("A reload is already in progress.", NamedTextColor.YELLOW));
            return;
        }

        Path configPath = getDataFolder().toPath().resolve("config.yml");
        UUID playerId = sender instanceof Player player ? player.getUniqueId() : null;

        try {
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                boolean handedOff = false;
                try {
                    YamlConfiguration loaded = null;
                    boolean missingFile = false;
                    String errorMessage = null;

                    try {
                        if (Files.notExists(configPath)) {
                            missingFile = true;
                        } else {
                            String content = Files.readString(configPath, StandardCharsets.UTF_8);
                            YamlConfiguration yaml = new YamlConfiguration();
                            yaml.loadFromString(content);
                            loaded = yaml;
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
                            finishReload(target, finalLoaded, finalMissing, finalError);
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

    private void finishReload(CommandSender target, YamlConfiguration loaded, boolean missingFile, String errorMessage) {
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
        if (args.length == 1 && sender.hasPermission(ADMIN_PERMISSION)) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            if ("reload".startsWith(prefix)) {
                return List.of("reload");
            }
        }
        return List.of();
    }

    private void loadSettings(FileConfiguration config) {
        normalSpeedMultiplier = readSpeedMultiplier(config, "normal-speed-multiplier", DEFAULT_NORMAL_MULTIPLIER);
        aboveCloudsSpeedMultiplier = readSpeedMultiplier(
                config,
                "above-clouds-speed-multiplier",
                DEFAULT_ABOVE_CLOUDS_MULTIPLIER
        );
        cloudHeight = readFiniteDouble(config, "cloud-height", DEFAULT_CLOUD_HEIGHT);
        overworldOnlyCloudBoost = config.getBoolean("overworld-only-cloud-boost", DEFAULT_OVERWORLD_ONLY);
    }

    private double readSpeedMultiplier(FileConfiguration config, String path, double defaultValue) {
        double value = config.getDouble(path, defaultValue);
        if (!Double.isFinite(value) || value <= 0.0) {
            getLogger().warning("Invalid value for '" + path + "' (" + value + "); using default " + defaultValue + ".");
            return defaultValue;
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
        double value = config.getDouble(path, defaultValue);
        if (!Double.isFinite(value)) {
            getLogger().warning("Invalid value for '" + path + "' (" + value + "); using default " + defaultValue + ".");
            return defaultValue;
        }
        return value;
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
