package dev.gaboron.spwtrackmix;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.StringJoiner;

/** Only named snapshots are persisted. Session IDs keep stale panel actions from selecting a replacement. */
final class MixPresets {
    record Item(int id, String name, MixSettings mix) {}

    private final Path file;
    private volatile List<Item> items = List.of();
    private int nextId = 1;
    private boolean unreadable;

    MixPresets(Path file) {
        this.file = file;
        if (Files.notExists(file)) return;
        var values = new Properties();
        try (var input = Files.newInputStream(file)) {
            values.load(input);
            var loaded = new ArrayList<Item>();
            for (String name : values.stringPropertyNames().stream().sorted().toList()) {
                try {
                    loaded.add(new Item(nextId++, validate(name), decode(values.getProperty(name))));
                } catch (IllegalArgumentException invalid) {
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                            "Skipping invalid mix preset", invalid);
                }
            }
            items = List.copyOf(loaded);
        } catch (IOException | IllegalArgumentException error) {
            unreadable = true;
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Cannot read mix presets", error);
        }
    }

    List<Item> items() {
        return items;
    }

    static String validate(String name) {
        if (name.isBlank() || name.length() > 32 || name.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请输入 1～32 个字符的预设名称");
        }
        return name.strip();
    }

    synchronized void save(String name, MixSettings current) throws IOException {
        String key = validate(name);
        var updated = new ArrayList<>(items);
        updated.removeIf(item -> item.name.equals(key));
        updated.add(new Item(nextId++, key, current.editPreset()));
        updated.sort(java.util.Comparator.comparing(Item::name));
        write(updated);
    }

    synchronized void remove(Item target) throws IOException {
        var updated = new ArrayList<>(items);
        if (updated.remove(target)) write(updated);
    }

    private void write(List<Item> updated) throws IOException {
        if (unreadable) throw new IOException("无法读取已有预设，已阻止覆盖");
        var values = new Properties();
        for (var item : updated) {
            var mix = item.mix;
            var fields = new StringJoiner(",");
            for (int lane = 0; lane < MixSettings.STEMS; lane++) {
                fields.add(Integer.toString(mix.configuredVolume(lane)));
            }
            fields.add(Integer.toString(mix.muteMask())).add(Integer.toString(mix.soloMask()));
            values.setProperty(item.name, fields.toString());
        }
        Files.createDirectories(file.getParent());
        Path pending = file.resolveSibling("presets.pending");
        try (var output = Files.newOutputStream(pending)) {
            values.store(output, null);
        }
        Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        items = List.copyOf(updated);
    }

    private static MixSettings decode(String value) {
        String[] fields = value.split(",", -1);
        int[] levels = new int[MixSettings.STEMS];
        if (fields.length != levels.length + 2) throw new IllegalArgumentException("Invalid mix preset");
        for (int lane = 0; lane < levels.length; lane++) {
            levels[lane] = Integer.parseInt(fields[lane]);
        }
        int muted = Integer.parseInt(fields[levels.length]);
        int solo = Integer.parseInt(fields[levels.length + 1]);
        if (((muted | solo) >>> levels.length) != 0) throw new IllegalArgumentException("Invalid stem mask");
        return new MixSettings(MixSettings.Preset.CUSTOM, levels, muted, solo);
    }
}
