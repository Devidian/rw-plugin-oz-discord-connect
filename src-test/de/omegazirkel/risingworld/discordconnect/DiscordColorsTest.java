package de.omegazirkel.risingworld.discordconnect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import com.google.gson.JsonParser;
import de.omegazirkel.risingworld.tools.settings.JsonSettingsFile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DiscordColorsTest {
    @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void acceptsHexAndMigratesLegacyTags() {
        assertEquals("#AbC", DiscordColors.hexValue("#AbC"));
        assertEquals("<color=#AAbbCC>", DiscordColors.tag("#AbC"));
        assertEquals("#102030", DiscordColors.hexValue(" #102030 "));
        assertEquals("#ABCDEF", DiscordColors.hexValue("<color=#ABCDEF>"));
        assertEquals("#123", DiscordColors.hexValue("<COLOR=#123></color>"));
        assertEquals("#123456", DiscordColors.hexValue("<color=123456>"));
        assertNull(DiscordColors.hexValue("<color=#1234>"));
        assertNull(DiscordColors.hexValue("<color=#abcdef>unexpected"));
    }

    @Test
    public void persistsMigratedColorsWithoutChangingUnrelatedJson() throws Exception {
        Path file = temporaryFolder.newFile("settings.test.json").toPath();
        Files.writeString(file, """
                {
                  "color": {"localSelf": "<color=#123>", "localAdmin": "<color=#??? >"},
                  "colorLocalDiscord": "<color=#abcDEF>",
                  "other": ["one", 2]
                }
                """);

        var configured = JsonSettingsFile.loadProperties(file);
        assertEquals("#123", PluginSettings.readColor(file, configured, "colorLocalSelf", "#ddffdd"));
        assertEquals("#db3208", PluginSettings.readColor(file, configured, "colorLocalAdmin", "#db3208"));
        assertEquals("#abcDEF", PluginSettings.readColor(file, configured, "colorLocalDiscord", "#ddddff"));
        var reloaded = JsonSettingsFile.loadProperties(file);
        assertEquals("#123", reloaded.getProperty("color.localSelf"));
        assertEquals("#db3208", reloaded.getProperty("color.localAdmin"));
        assertEquals("#abcDEF", reloaded.getProperty("color.localDiscord"));
        assertEquals("[\"one\",2]", JsonParser.parseString(Files.readString(file)).getAsJsonObject()
                .getAsJsonArray("other").toString());

        Files.setLastModifiedTime(file, FileTime.fromMillis(60_000));
        assertEquals("#123", PluginSettings.readColor(file, reloaded, "colorLocalSelf", "#ddffdd"));
        assertEquals(60_000, Files.getLastModifiedTime(file).toMillis());
    }
}
