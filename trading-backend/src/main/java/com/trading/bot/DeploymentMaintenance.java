package com.trading.bot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Persistent entry pause survives process replacement; protective exits remain enabled. */
public final class DeploymentMaintenance {
    private DeploymentMaintenance() {}

    public static boolean isActive() {
        String directory = System.getenv("DATA_DIR");
        return isActive(Path.of(directory == null || directory.isBlank() ? "data" : directory)
            .resolve("deployment-maintenance.json"));
    }

    static boolean isActive(Path marker) {
        try {
            Files.readAttributes(marker, BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (NoSuchFileException absent) {
            return false;
        } catch (IOException | SecurityException unknown) {
            // Unknown persistent state must not authorize new exposure.
            return true;
        }
    }
}
