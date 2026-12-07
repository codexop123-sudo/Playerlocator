package me.plocator;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class PLocator extends JavaPlugin implements Listener {

    private NamespacedKey trackerKey;
    private NamespacedKey targetKey;

    private File selectedFile;
    private final Set<UUID> selected = new HashSet<>();

    // Who each selected player is currently tracking (selectedUUID -> targetUUID). Not saved
    // across restarts; after a restart, re-run /plocator locate <player> true to resume.
    private final Map<UUID, UUID> tracking = new HashMap<>();

    private File lastLocationsFile;
    private final Map<UUID, StoredLocation> lastLocations = new HashMap<>();

    private record StoredLocation(String world, double x, double y, double z) {
    }

    @Override
    public void onEnable() {
        trackerKey = new NamespacedKey(this, "plocator_tracker");
        targetKey = new NamespacedKey(this, "plocator_target");

        selectedFile = new File(getDataFolder(), "selected.yml");
        lastLocationsFile = new File(getDataFolder(), "lastlocations.yml");
        loadSelected();
        loadLastLocations();

        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::updateAllCompasses, 0L, 20L);

        getLogger().info("PLocator enabled. " + selected.size() + " player(s) selected.");
    }

    // ---------- Commands ----------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("plocator")) {
            return false;
        }

        if (args.length >= 1 && args[0].equalsIgnoreCase("locate")) {
            return handleLocate(sender, args);
        }
        return handleAdmin(sender, args);
    }

    private boolean handleAdmin(CommandSender sender, String[] args) {
        if (!sender.isOp()) {
            sender.sendMessage("You don't have permission to do that.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("list")) {
            if (selected.isEmpty()) {
                sender.sendMessage("No players are currently selected.");
                return true;
            }
            StringBuilder sb = new StringBuilder();
            for (UUID id : selected) {
                String name = Bukkit.getOfflinePlayer(id).getName();
                sb.append(name != null ? name : id.toString()).append(", ");
            }
            sb.setLength(sb.length() - 2);
            sender.sendMessage("Selected players: " + sb);
            return true;
        }

        if (args.length == 2 && (args[0].equalsIgnoreCase("select") || args[0].equalsIgnoreCase("remove"))) {
            OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
            if (!target.hasPlayedBefore() && !target.isOnline()) {
                sender.sendMessage("That player has never joined this server.");
                return true;
            }
            if (args[0].equalsIgnoreCase("select")) {
                selected.add(target.getUniqueId());
                saveSelected();
                sender.sendMessage(args[1] + " can now use /plocator.");
            } else {
                selected.remove(target.getUniqueId());
                saveSelected();
                sender.sendMessage(args[1] + " can no longer use /plocator.");
            }
            return true;
        }

        sender.sendMessage("Usage: /plocator select <player> | remove <player> | list | locate <player> true/false");
        return true;
    }

    private boolean handleLocate(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use this command.");
            return true;
        }
        if (!selected.contains(player.getUniqueId())) {
            sender.sendMessage("You don't have permission to use this.");
            return true;
        }
        if (args.length != 3 || !(args[2].equalsIgnoreCase("true") || args[2].equalsIgnoreCase("false"))) {
            player.sendMessage("Usage: /plocator locate <player> true/false");
            return true;
        }

        OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
        if (!target.hasPlayedBefore() && !target.isOnline()) {
            player.sendMessage("That player has never joined this server.");
            return true;
        }

        if (args[2].equalsIgnoreCase("false")) {
            return stopTracking(player);
        }

        Location targetLoc = resolveLocation(target.getUniqueId());
        if (targetLoc == null) {
            player.sendMessage("No known location for that player yet.");
            return true;
        }

        int slot = findTaggedCompass(player);
        if (slot < 0) {
            slot = findPlainCompass(player);
        }
        if (slot < 0) {
            player.sendMessage("You need a compass in your inventory.");
            return true;
        }

        ItemStack compass = player.getInventory().getItem(slot);
        CompassMeta meta = (CompassMeta) compass.getItemMeta();
        meta.setLodestoneTracked(false); // We set the target ourselves; not tied to a real lodestone block.
        meta.setLodestone(targetLoc);
        meta.setLodestoneTracked(true);
        meta.getPersistentDataContainer().set(trackerKey, PersistentDataType.BYTE, (byte) 1);
        meta.getPersistentDataContainer().set(targetKey, PersistentDataType.STRING, target.getUniqueId().toString());
        compass.setItemMeta(meta);
        player.getInventory().setItem(slot, compass);

        tracking.put(player.getUniqueId(), target.getUniqueId());
        player.sendMessage("Now tracking " + target.getName() + "'s compass.");
        return true;
    }

    private boolean stopTracking(Player player) {
        int slot = findTaggedCompass(player);
        if (slot < 0) {
            player.sendMessage("You're not tracking anyone.");
            return true;
        }
        ItemStack compass = player.getInventory().getItem(slot);
        CompassMeta meta = (CompassMeta) compass.getItemMeta();
        meta.setLodestoneTracked(false);
        meta.setLodestone(null);
        meta.getPersistentDataContainer().remove(trackerKey);
        meta.getPersistentDataContainer().remove(targetKey);
        compass.setItemMeta(meta);
        player.getInventory().setItem(slot, compass);

        tracking.remove(player.getUniqueId());
        player.sendMessage("Stopped tracking.");
        return true;
    }

    // ---------- Inventory helpers ----------

    private int findTaggedCompass(Player player) {
        ItemStack[] contents = player.getInventory().getStorageContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (item != null && item.getType() == Material.COMPASS && item.hasItemMeta()
                    && item.getItemMeta().getPersistentDataContainer().has(trackerKey, PersistentDataType.BYTE)) {
                return i;
            }
        }
        return -1;
    }

    private int findPlainCompass(Player player) {
        ItemStack[] contents = player.getInventory().getStorageContents();
        for (int i = 0; i < contents.length; i++) {
            ItemStack item = contents[i];
            if (item != null && item.getType() == Material.COMPASS) {
                return i;
            }
        }
        return -1;
    }

    // ---------- Periodic compass refresh ----------

    private void updateAllCompasses() {
        for (Map.Entry<UUID, UUID> entry : tracking.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null) {
                continue; // Selected player is offline; nothing to update right now.
            }
            Location targetLoc = resolveLocation(entry.getValue());
            if (targetLoc == null) {
                continue;
            }
            int slot = findTaggedCompass(player);
            if (slot < 0) {
                continue; // They dropped/sold the compass; nothing to update.
            }
            ItemStack compass = player.getInventory().getItem(slot);
            CompassMeta meta = (CompassMeta) compass.getItemMeta();
            meta.setLodestone(targetLoc);
            meta.setLodestoneTracked(true);
            compass.setItemMeta(meta);
            player.getInventory().setItem(slot, compass);
        }
    }

    private Location resolveLocation(UUID targetId) {
        Player online = Bukkit.getPlayer(targetId);
        if (online != null) {
            return online.getLocation();
        }
        StoredLocation stored = lastLocations.get(targetId);
        if (stored == null) {
            return null;
        }
        World world = Bukkit.getWorld(stored.world());
        if (world == null) {
            return null;
        }
        return new Location(world, stored.x(), stored.y(), stored.z());
    }

    // ---------- Last-known-location persistence ----------

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Location loc = event.getPlayer().getLocation();
        lastLocations.put(event.getPlayer().getUniqueId(),
                new StoredLocation(loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ()));
        saveLastLocations();
    }

    private void loadLastLocations() {
        lastLocations.clear();
        if (!lastLocationsFile.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(lastLocationsFile);
        var section = yaml.getConfigurationSection("locations");
        if (section == null) {
            return;
        }
        for (String key : section.getKeys(false)) {
            var sub = section.getConfigurationSection(key);
            if (sub == null) {
                continue;
            }
            try {
                lastLocations.put(UUID.fromString(key), new StoredLocation(
                        sub.getString("world", "world"),
                        sub.getDouble("x"), sub.getDouble("y"), sub.getDouble("z")));
            } catch (IllegalArgumentException ignored) {
                // Skip a corrupted entry.
            }
        }
    }

    private void saveLastLocations() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<UUID, StoredLocation> entry : lastLocations.entrySet()) {
            String path = "locations." + entry.getKey();
            yaml.set(path + ".world", entry.getValue().world());
            yaml.set(path + ".x", entry.getValue().x());
            yaml.set(path + ".y", entry.getValue().y());
            yaml.set(path + ".z", entry.getValue().z());
        }
        try {
            if (!getDataFolder().exists()) {
                getDataFolder().mkdirs();
            }
            yaml.save(lastLocationsFile);
        } catch (IOException e) {
            getLogger().severe("Could not save lastlocations.yml: " + e.getMessage());
        }
    }

    // ---------- Selected-player persistence ----------

    private void loadSelected() {
        selected.clear();
        if (!selectedFile.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(selectedFile);
        for (String id : yaml.getStringList("selected")) {
            try {
                selected.add(UUID.fromString(id));
            } catch (IllegalArgumentException ignored) {
                // Skip a corrupted entry.
            }
        }
    }

    private void saveSelected() {
        YamlConfiguration yaml = new YamlConfiguration();
        List<String> ids = new ArrayList<>();
        for (UUID id : selected) {
            ids.add(id.toString());
        }
        yaml.set("selected", ids);
        try {
            if (!getDataFolder().exists()) {
                getDataFolder().mkdirs();
            }
            yaml.save(selectedFile);
        } catch (IOException e) {
            getLogger().severe("Could not save selected.yml: " + e.getMessage());
        }
    }
}
