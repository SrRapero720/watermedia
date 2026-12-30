package org.watermedia;

import me.srrapero720.waterconfig.ConfigGroup;
import me.srrapero720.waterconfig.WaterConfig;
import me.srrapero720.waterconfig.api.Control;
import me.srrapero720.waterconfig.api.IConfigField;
import org.watermedia.WaterMediaConfig.Player.WaterTx.CacheCodec;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;

/** Loads {@code watermedia.toml} in a process of its own, since the configuration loads once. */
public final class WaterMediaConfigProbe {
    private WaterMediaConfigProbe() {}

    public static void main(final String[] arguments) throws Exception {
        final Path root = Path.of("").toAbsolutePath(), file = root.resolve("config/watermedia.toml");
        WaterConfig.setPath(root.resolve("config"));
        final CacheCodec expected = switch (arguments[0]) {
            case "default" -> CacheCodec.BC7;
            case "chosen" -> CacheCodec.BC1;
            default -> throw new IllegalArgumentException("Unknown scenario: " + arguments[0]);
        };
        if (expected != CacheCodec.BC7) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, "[player.watertx]\n    cacheCodec = \"" + expected + "\"\n");
        }
        WaterMedia.start("PROBE", root.resolve("temp"), root, false);
        if (WaterMediaConfig.player.tx.cacheCodec != expected) throw new AssertionError("Loaded " + WaterMediaConfig.player.tx.cacheCodec + " instead of " + expected);
        if (WaterMediaConfig.player.tx.texturesBudget != 32) throw new AssertionError("The settings beside it lost their default: " + WaterMediaConfig.player.tx.texturesBudget);

        // THE SETTINGS SCREEN SHOWS AN ENUM ONLY UNDER A CONTROL THAT PICKS ONE
        final IConfigField<?, ?> field = field(WaterConfig.spec(WaterMedia.ID).getFields(), "player", "watertx", "cacheCodec");
        if (field == null || field.type() != CacheCodec.class || field.control() != Control.DROPDOWN) throw new AssertionError("The settings screen gets no list for it: " + field);
        if (expected == CacheCodec.BC7 && !Files.readString(file).contains("cacheCodec")) throw new AssertionError("The new file does not offer the setting");
        System.out.println("PROBE_OK " + arguments[0]);
    }

    // UTILITY
    private static IConfigField<?, ?> field(final Collection<IConfigField<?, ?>> fields, final String... path) {
        IConfigField<?, ?> found = null;
        Collection<IConfigField<?, ?>> level = fields;
        for (final String name: path) {
            found = level.stream().filter(field -> field.name().equals(name)).findFirst().orElse(null);
            if (found == null) return null;
            if (found instanceof final ConfigGroup group) level = group.getFields();
        }
        return found;
    }
}
