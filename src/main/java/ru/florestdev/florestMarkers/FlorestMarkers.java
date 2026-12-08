package ru.florestdev.florestMarkers;

import com.flowpowered.math.vector.Vector3d;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;

public class FlorestMarkers extends JavaPlugin implements CommandExecutor {

    private static final String MARKER_SET_ID = "player_markers";
    private static final String MARKER_SET_LABEL = "Метки игроков";

    private File file;
    private final Map<UUID, MarkerEntry> markers = new ConcurrentHashMap<>();
    private final Object saveLock = new Object();
    private ExecutorService saveExecutor;
    private volatile BlueMapAPI blueMapAPI;
    private Consumer<BlueMapAPI> enableListener;
    private Consumer<BlueMapAPI> disableListener;

    @Override
    public void onEnable() {
        saveExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "FlorestMarkers-IO"));
        file = new File(getDataFolder(), "markers.yml");
        if (!file.exists()) {
            try {
                getDataFolder().mkdirs();
                file.createNewFile();
            } catch (IOException ex) {
                getLogger().log(Level.SEVERE, "Не удалось создать markers.yml", ex);
            }
        }

        loadMarkersFromDisk();
        getCommand("map").setExecutor(this);

        enableListener = api -> {
            blueMapAPI = api;
            getLogger().info("BlueMap подключен");
            loadAllMarkers();
        };
        disableListener = api -> {
            if (blueMapAPI == api) {
                blueMapAPI = null;
            }
        };
        BlueMapAPI.onEnable(enableListener);
        BlueMapAPI.onDisable(disableListener);
    }

    @Override
    public void onDisable() {
        if (enableListener != null) {
            BlueMapAPI.unregisterListener(enableListener);
            enableListener = null;
        }
        if (disableListener != null) {
            BlueMapAPI.unregisterListener(disableListener);
            disableListener = null;
        }
        blueMapAPI = null;
        if (saveExecutor != null) {
            saveExecutor.shutdown();
            try {
                if (!saveExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    saveExecutor.shutdownNow();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                saveExecutor.shutdownNow();
            }
        }
        saveSnapshot();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Только для игроков");
            return true;
        }

        if (!player.hasPermission("markers.add")) {
            player.sendMessage("§cУ вас нет разрешения markers.add!");
            return true;
        }

        if (args.length < 2 || !args[0].equalsIgnoreCase("add")) {
            player.sendMessage("§cИспользование: /map add <название>");
            return true;
        }

        String name = String.join(" ", Arrays.copyOfRange(args, 1, args.length)).trim();
        if (name.isEmpty()) {
            player.sendMessage("§cНазвание метки не может быть пустым");
            return true;
        }

        Location loc = player.getLocation();
        World world = loc.getWorld();
        if (world == null) {
            player.sendMessage("§cМир не найден");
            return true;
        }

        MarkerEntry entry = new MarkerEntry(
                UUID.randomUUID(),
                name,
                world.getName(),
                loc.getX(),
                loc.getY(),
                loc.getZ()
        );
        markers.put(entry.id(), entry);
        saveAsync();
        addMarker(entry);

        player.sendMessage("§aМетка создана: §f" + name);
        return true;
    }

    private void loadMarkersFromDisk() {
        markers.clear();
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection root = yaml.getRoot();
        if (root == null) return;

        for (String key : root.getKeys(false)) {
            Object obj = root.get(key);
            if (obj instanceof ConfigurationSection section) {
                if (isMarkerSection(section)) {
                    readMarkerSection(key, section);
                } else {
                    traverseLegacySection(section, key);
                }
            }
        }
    }

    private void traverseLegacySection(ConfigurationSection section, String currentPath) {
        for (String key : section.getKeys(false)) {
            String fullPath = currentPath + " -> " + key;
            Object obj = section.get(key);
            if (obj instanceof ConfigurationSection subSection) {
                if (isMarkerSection(subSection)) {
                    readMarkerSection(fullPath, subSection);
                } else {
                    traverseLegacySection(subSection, fullPath);
                }
            }
        }
    }

    private void readMarkerSection(String fallbackName, ConfigurationSection section) {
        String world = section.getString("world");
        if (world == null || world.isEmpty()) return;

        String name = section.getString("name");
        if (name == null || name.isBlank()) {
            name = fallbackName;
        }

        UUID id = parseUuidOrGenerate(section.getName());
        MarkerEntry entry = new MarkerEntry(
                id,
                name,
                world,
                section.getDouble("x"),
                section.getDouble("y"),
                section.getDouble("z")
        );
        markers.put(id, entry);
    }

    private UUID parseUuidOrGenerate(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return UUID.randomUUID();
        }
    }

    private boolean isMarkerSection(ConfigurationSection section) {
        return section.contains("world") && section.contains("x") && section.contains("y") && section.contains("z");
    }

    private void loadAllMarkers() {
        BlueMapAPI api = blueMapAPI;
        if (api == null) return;

        for (BlueMapWorld bWorld : api.getWorlds()) {
            for (BlueMapMap map : bWorld.getMaps()) {
                MarkerSet set = map.getMarkerSets().get(MARKER_SET_ID);
                if (set != null) {
                    set.getMarkers().clear();
                }
            }
        }

        for (MarkerEntry entry : markers.values()) {
            addMarker(entry);
        }
    }

    private void addMarker(MarkerEntry entry) {
        BlueMapAPI api = blueMapAPI;
        if (api == null) return;

        api.getWorld(entry.world()).ifPresent(bWorld ->
                bWorld.getMaps().stream().findFirst().ifPresent(map -> {
                    MarkerSet set = map.getMarkerSets().computeIfAbsent(
                            MARKER_SET_ID,
                            id -> MarkerSet.builder().label(MARKER_SET_LABEL).build()
                    );
                    POIMarker marker = POIMarker.builder()
                            .label(entry.name())
                            .position(new Vector3d(entry.x(), entry.y(), entry.z()))
                            .build();
                    set.getMarkers().put(entry.id().toString(), marker);
                })
        );
    }

    private void saveAsync() {
        if (saveExecutor == null || saveExecutor.isShutdown()) {
            saveSnapshot();
            return;
        }
        YamlConfiguration yaml = buildSnapshotYaml();
        saveExecutor.execute(() -> writeYaml(yaml));
    }

    private void saveSnapshot() {
        writeYaml(buildSnapshotYaml());
    }

    private YamlConfiguration buildSnapshotYaml() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (MarkerEntry entry : markers.values()) {
            String key = entry.id().toString();
            yaml.set(key + ".name", entry.name());
            yaml.set(key + ".world", entry.world());
            yaml.set(key + ".x", entry.x());
            yaml.set(key + ".y", entry.y());
            yaml.set(key + ".z", entry.z());
        }
        return yaml;
    }

    private void writeYaml(YamlConfiguration yaml) {
        synchronized (saveLock) {
            try {
                yaml.save(file);
            } catch (IOException ex) {
                getLogger().log(Level.WARNING, "Не удалось сохранить markers.yml", ex);
            }
        }
    }

    private record MarkerEntry(UUID id, String name, String world, double x, double y, double z) {}
}
