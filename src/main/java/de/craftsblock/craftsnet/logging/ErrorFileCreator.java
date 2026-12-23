package de.craftsblock.craftsnet.logging;

import de.craftsblock.craftscore.utils.FileUtils;
import de.craftsblock.craftscore.utils.id.Snowflake;
import de.craftsblock.craftsnet.CraftsNet;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Stream;

/**
 * A utility class for creating error log files.
 *
 * @author Philipp Maywald
 * @author CraftsBlock
 * @since 4.0.0
 */
public class ErrorFileCreator {

    private static final Path LOG_FOLDER = Path.of("logs");

    private static final DateTimeFormatter DATE_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String ERROR_SEPARATOR =
            "-".repeat(60) + "[ Stacktrace ]" + "-".repeat(60);

    private final CraftsNet craftsNet;
    private final long maxErrorFiles;

    /**
     * Constructs a new ErrorFileCreator.
     *
     * @param craftsNet     The owning CraftsNet instance.
     * @param maxErrorFiles Maximum number of error log files.
     *                      Zero disables rotation.
     */
    public ErrorFileCreator(CraftsNet craftsNet, long maxErrorFiles) {
        this.craftsNet = Objects.requireNonNull(craftsNet, "craftsNet");

        if (maxErrorFiles < 0) {
            throw new IllegalArgumentException(
                    "Max error log files limit must not be negative."
            );
        }

        this.maxErrorFiles = maxErrorFiles;
    }

    /**
     * Creates an error log containing the given exception.
     *
     * @param throwable The throwable to log.
     * @param protocol  The associated protocol.
     * @param path      The associated path.
     * @return The error log identifier.
     */
    public long create(Throwable throwable, String protocol, String path) {
        return create(throwable, protocol, path, Map.of());
    }

    /**
     * Creates an error log containing the given exception.
     *
     * @param throwable  The throwable to log.
     * @param protocol   The associated protocol.
     * @param path       The associated path.
     * @param additional Additional information.
     * @return The error log identifier.
     */
    public long create(Throwable throwable, String protocol, String path, Map<String, String> additional) {
        Map<String, String> merged = new LinkedHashMap<>();

        merged.put("Protocol", protocol);
        merged.put("Path", path);
        merged.putAll(additional);

        return create(throwable, merged);
    }

    /**
     * Creates an error log containing the given exception.
     *
     * @param throwable The throwable to log.
     * @return The error log identifier.
     */
    public long create(Throwable throwable) {
        return create(throwable, Collections.emptyMap());
    }

    /**
     * Creates an error log containing the given exception and additional information.
     *
     * @param throwable  The throwable to log.
     * @param additional Additional information.
     * @return The error log identifier.
     */
    public synchronized long create(Throwable throwable, Map<String, String> additional) {
        Objects.requireNonNull(throwable, "throwable");
        Objects.requireNonNull(additional, "additional");

        try {
            Path errorsFolder = LOG_FOLDER.resolve("errors");

            Files.createDirectories(errorsFolder);
            rotateFiles(maxErrorFiles, errorsFolder);

            long identifier = Snowflake.generate();

            Path errorFile = errorsFolder.resolve(
                    "error_" + identifier + ".log"
            );

            try (PrintStream output = new PrintStream(
                    Files.newOutputStream(errorFile),
                    true,
                    StandardCharsets.UTF_8
            )) {
                output.println("Identifier: " + identifier);
                output.println(
                        "Time: " + OffsetDateTime.now().format(DATE_TIME_FORMAT)
                );

                for (Map.Entry<String, String> entry : additional.entrySet()) {
                    output.println(entry.getKey() + ": " + entry.getValue());
                }

                output.println();
                output.println(ERROR_SEPARATOR);
                output.println();

                throwable.printStackTrace(output);

                if (output.checkError()) {
                    throw new IOException(
                            "Failed to write error log: " + errorFile
                    );
                }
            }

            return identifier;

        } catch (IOException e) {
            throw new RuntimeException("Failed to create error log.", e);
        }
    }

    /**
     * Removes the oldest files if the configured limit is exceeded.
     *
     * @param max    Maximum number of files. Zero disables rotation.
     * @param folder Folder containing the log files.
     */
    private void rotateFiles(long max, Path folder) {
        if (max == 0 || Files.notExists(folder)) {
            return;
        }

        try (Stream<Path> files = Files.walk(folder, 1)) {
            long count = files.filter(Files::isRegularFile).count();
            if (count < max) {
                return;
            }

            long amountToDelete = count - max + 1;
            for (Path file : FileUtils.getOldestNFiles(folder, amountToDelete)) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            throw new RuntimeException(
                    "Failed to rotate log folder: " + folder,
                    e
            );
        }
    }

    /**
     * Returns the owning CraftsNet instance.
     *
     * @return The CraftsNet instance.
     */
    public CraftsNet getCraftsNet() {
        return craftsNet;
    }

}
