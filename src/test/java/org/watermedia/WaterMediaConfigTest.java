package org.watermedia;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;

import static org.watermedia.test.support.MediaBootstrap.runProbe;

/** Verifies how {@link WaterMediaConfig} reads and writes the format of the cached animations (one child JVM per case). */
@DisplayName("Configuration file")
public class WaterMediaConfigTest {
    @TempDir
    private Path directory;

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = { "default", "chosen" })
    @DisplayName("player.watertx.cacheCodec starts at BC7, keeps the value of the file and shows as a list in the settings")
    void cacheCodec(final String scenario) throws Exception {
        runProbe(WaterMediaConfigProbe.class, this.directory, scenario, false);
    }
}
