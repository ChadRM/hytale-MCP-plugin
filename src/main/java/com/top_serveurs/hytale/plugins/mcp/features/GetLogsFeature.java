package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.hypixel.hytale.logger.HytaleLogger;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

public class GetLogsFeature implements McpFeature {
    private static final Gson GSON = new Gson();
    private static final int MAX_LINES = 1000;
    private static final int DEFAULT_LINES = 100;
    private final HytaleLogger logger;

    public GetLogsFeature(HytaleLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "get_logs";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
            "get_logs",
            "Returns the last N lines of the newest server log (the server writes one log file per start). Optionally filter by level (stack traces stay attached to their entry) or pick the newest log from a given date. Default: 100 lines, all levels.",
            "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.schemaWithProperties(
            java.util.Map.of(
                "lines", McpToolSchema.integerProperty("Number of lines to return (max 1000)"),
                "level", McpToolSchema.stringProperty("Filter by log level: INFO, WARN, SEVERE (or FINE etc.)"),
                "date", McpToolSchema.stringProperty("Use the newest log from this date (YYYY-MM-DD) instead of the newest overall")
            ),
            java.util.List.of()
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, McpAuthManager.AuthLevel authLevel) {
        try {
            int lineCount = DEFAULT_LINES;
            String logLevel = null;
            String date = null;

            if (call.getArguments() != null) {
                Object linesObj = call.getArguments().get("lines");
                if (linesObj != null) {
                    try {
                        lineCount = Integer.parseInt(linesObj.toString());
                        if (lineCount <= 0) {
                            return McpToolResponse.error("Line count must be positive");
                        }
                        if (lineCount > MAX_LINES) {
                            lineCount = MAX_LINES;
                        }
                    } catch (NumberFormatException e) {
                        return McpToolResponse.error("Invalid line count: must be a number");
                    }
                }

                Object levelObj = call.getArguments().get("level");
                if (levelObj != null) {
                    logLevel = levelObj.toString().toUpperCase();
                }

                Object dateObj = call.getArguments().get("date");
                if (dateObj != null) {
                    date = dateObj.toString();
                }
            }

            File logFile = findLogFile(date);
            String logContent = readLogs(logFile, lineCount, logLevel, date);

            JsonObject response = new JsonObject();
            response.addProperty("lineCount", lineCount);
            if (logLevel != null) {
                response.addProperty("level", logLevel);
            }
            if (date != null) {
                response.addProperty("date", date);
            }
            response.addProperty("file", logFile != null ? logFile.getName() : null);
            response.addProperty("content", logContent);
            response.addProperty("timestamp", LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));

            return McpToolResponse.success(GSON.toJson(response));
        } catch (Exception e) {
            logger.atSevere().withCause(e).log("Error retrieving logs");
            return McpToolResponse.error("Failed to retrieve logs: " + e.getMessage());
        }
    }

    /**
     * Returns the LAST {@code lineCount} matching lines of the chosen log file.
     *
     * <p>Server log lines look like {@code [2026/12/03 19:37:22   INFO]   [Source] message}; a stack
     * trace's continuation lines don't start with {@code [}. With a level filter, continuation lines
     * stay attached to the entry they belong to, so filtering on SEVERE keeps the trace instead of
     * just its headline.
     */
    private String readLogs(File logFile, int lineCount, String logLevel, String date) throws IOException {
        if (logFile == null || !logFile.exists()) {
            return "No log file found" + (date != null ? " for date: " + date : "");
        }

        if (!logFile.canRead()) {
            return "Permission denied: cannot read log file";
        }

        String levelTag = logLevel != null ? " " + logLevel.trim().toUpperCase() + "]" : null;
        Deque<String> tail = new ArrayDeque<>(Math.min(lineCount, 1024));
        boolean inMatchingEntry = false;

        try (BufferedReader reader = new BufferedReader(new FileReader(logFile))) {
            String line;
            while ((line = reader.readLine()) != null) {
                boolean entryStart = line.startsWith("[");
                if (levelTag != null) {
                    if (entryStart) {
                        int close = line.indexOf(']');
                        inMatchingEntry = close > 0 && line.substring(0, close + 1).toUpperCase().endsWith(levelTag);
                    }
                    if (!inMatchingEntry) {
                        continue;
                    }
                }
                if (tail.size() == lineCount) {
                    tail.removeFirst();
                }
                tail.addLast(line);
            }
        }

        if (tail.isEmpty()) {
            return "No logs found" + (logLevel != null ? " with level: " + logLevel : "");
        }

        return String.join("\n", tail);
    }

    /**
     * The newest log file, or the newest one from {@code date} (YYYY-MM-DD) if given.
     *
     * <p>The server writes one {@code YYYY-MM-DD_HH-MM-SS_server.log} per start, no {@code latest.log}.
     * Names sort chronologically, so "newest" is the greatest name rather than whatever order
     * {@code listFiles} happens to return (unspecified, and how this once served a months-old log).
     */
    private File findLogFile(String date) {
        if (date == null) {
            // Kept for servers that do write a latest.log.
            for (Path dir : LOG_DIRS) {
                File latest = dir.resolve("latest.log").toFile();
                if (latest.isFile()) {
                    return latest;
                }
            }
        }

        for (Path dir : LOG_DIRS) {
            File[] logFiles = dir.toFile().listFiles((d, name) -> name.endsWith(".log")
                    && (date == null || name.startsWith(date)));
            if (logFiles != null && logFiles.length > 0) {
                return Arrays.stream(logFiles).max(Comparator.comparing(File::getName)).get();
            }
        }

        return null;
    }

    private static final Path[] LOG_DIRS = {
        Paths.get("logs"),
        Paths.get("..", "logs"),
        Paths.get("server", "logs"),
        Paths.get("..", "..", "logs")
    };

    @Override
    public boolean hasPermission(McpAuthManager.AuthLevel authLevel, McpConfig config) {
        if (authLevel == McpAuthManager.AuthLevel.ADMIN) {
            return config.getFeatures().getAdmins().canGetLogs();
        }
        if (authLevel == McpAuthManager.AuthLevel.PLAYER) {
            return config.getFeatures().getPlayers().canGetLogs();
        }
        return false;
    }
}
