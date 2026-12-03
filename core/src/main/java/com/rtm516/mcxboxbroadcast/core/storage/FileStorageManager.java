package com.rtm516.mcxboxbroadcast.core.storage;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

public class FileStorageManager implements StorageManager {
    private final String cacheFolder;
    private final String screenshotPath;
    private final PlayerHistoryStorage playerHistoryStorage;

    public FileStorageManager(String cacheFolder, String screenshotPath) {
        this.cacheFolder = cacheFolder;
        this.screenshotPath = screenshotPath;

        try {
            Files.createDirectories(Paths.get(cacheFolder));
        } catch (IOException e) {
            throw new RuntimeException("Failed to create cache folder", e);
        }

        this.playerHistoryStorage = new SqlitePlayerHistoryStorage(Paths.get(cacheFolder, "player_history.db"));
    }

    private String read(String file) throws IOException {
        Path cacheFile = Paths.get(cacheFolder, file);
        if (!Files.exists(cacheFile)) {
            return "";
        }
        return Files.readString(cacheFile);
    }

    private void write(String file, String data) throws IOException {
        Path filePath = Paths.get(cacheFolder, file);
        // Cleanup the file if the data is empty
        if (data == null || data.isBlank()) {
            Files.deleteIfExists(filePath);
            return;
        }

        // Write to a second file and swap it in, so a write that is cut short can't leave the
        // sign-in or the account list half written
        Path temp = filePath.resolveSibling(file + ".tmp");
        Files.writeString(temp, data);
        try {
            Files.move(temp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, filePath, StandardCopyOption.REPLACE_EXISTING);
        }
    }


    @Override
    public String cache() throws IOException {
        return read("cache.json");
    }

    @Override
    public void cache(String data) throws IOException {
        write("cache.json", data);
    }

    @Override
    public String subSessions() throws IOException {
        return read("sub_sessions.json");
    }

    @Override
    public void subSessions(String data) throws IOException {
        write("sub_sessions.json", data);
    }

    @Override
    public String lastSessionResponse() throws IOException {
        return read("lastSessionResponse.json");
    }

    @Override
    public void lastSessionResponse(String data) throws IOException {
        write("lastSessionResponse.json", data);
    }

    @Override
    public String currentSessionResponse() throws IOException {
        return read("currentSessionResponse.json");
    }

    @Override
    public void currentSessionResponse(String data) throws IOException {
        write("currentSessionResponse.json", data);
    }

    @Override
    public StorageManager subSession(String id) {
        return new FileStorageManager(subSessionFolder(id).toString(), screenshotPath);
    }

    @Override
    public boolean hasSubSession(String id) {
        try {
            return Files.exists(subSessionFolder(id));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * @return The folder of a sub-session, which is always directly inside this folder
     * @throws IllegalArgumentException If the ID would resolve to any other place
     */
    private Path subSessionFolder(String id) {
        Path root = Paths.get(cacheFolder).toAbsolutePath().normalize();
        Path folder = root.resolve(id).normalize();
        if (!root.equals(folder.getParent()) || !folder.getFileName().toString().equals(id)) {
            throw new IllegalArgumentException("'" + id + "' can't be used as an account ID");
        }
        return folder;
    }

    @Override
    public File screenshot() {
        return new File(screenshotPath);
    }

    @Override
    public void close() {
        playerHistoryStorage.close();
    }

    @Override
    public void cleanup() throws IOException {
        // An open database can't be deleted on Windows
        close();

        Path cache = Paths.get(cacheFolder);
        if (!Files.exists(cache)) {
            return;
        }

        // Children before their folders, and a file that can't be deleted is an error
        try (Stream<Path> files = Files.walk(cache)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    @Override
    public PlayerHistoryStorage playerHistory() {
        return playerHistoryStorage;
    }

    public class SqlitePlayerHistoryStorage implements PlayerHistoryStorage {
        private final Path dbFile;
        private Connection connection;
        private boolean closed;

        public SqlitePlayerHistoryStorage(Path dbFile) {
            this.dbFile = dbFile;
        }

        /**
         * Open the database on first use. A database that can't be opened then only fails the
         * history requests of its own account, instead of keeping the storage from being created.
         */
        private synchronized Connection connection() throws Exception {
            if (closed) {
                throw new IOException("The player history is closed");
            }

            if (connection == null) {
                Class.forName("org.sqlite.JDBC");

                Connection opened = DriverManager.getConnection("jdbc:sqlite:" + dbFile);
                try (Statement createPlayersTable = opened.createStatement()) {
                    createPlayersTable.executeUpdate("CREATE TABLE IF NOT EXISTS players (xuid VARCHAR(32), lastSeen INTEGER, PRIMARY KEY(xuid));");
                } catch (Exception e) {
                    opened.close();
                    throw e;
                }
                connection = opened;
            }

            return connection;
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (connection != null) {
                try {
                    connection.close();
                } catch (Exception ignored) {
                }
                connection = null;
            }
        }

        @Override
        public void lastSeen(String xuid, Instant lastSeen) throws IOException {
            try (Statement statement = connection().createStatement()) {
                statement.executeUpdate("INSERT OR REPLACE INTO players (xuid, lastSeen) VALUES ('" + xuid + "', " + lastSeen.getEpochSecond() + ");");
            } catch (Exception e) {
                throw new IOException("Failed to update the player history of " + xuid + ": " + e.getMessage(), e);
            }
        }

        @Override
        public Instant lastSeen(String xuid) throws IOException {
            try (Statement statement = connection().createStatement()) {
                var resultSet = statement.executeQuery("SELECT lastSeen FROM players WHERE xuid = '" + xuid + "';");
                if (resultSet.next()) {
                    long lastSeenEpoch = resultSet.getLong("lastSeen");
                    return Instant.ofEpochSecond(lastSeenEpoch);
                } else {
                    return null;
                }
            } catch (Exception e) {
                throw new IOException("Failed to read the player history of " + xuid + ": " + e.getMessage(), e);
            }
        }

        @Override
        public void clear(String xuid) throws IOException {
            try (Statement statement = connection().createStatement()) {
                statement.executeUpdate("DELETE FROM players WHERE xuid = '" + xuid + "';");
            } catch (Exception e) {
                throw new IOException("Failed to clear the player history of " + xuid + ": " + e.getMessage(), e);
            }
        }

        @Override
        public Map<String, Instant> all() throws IOException {
            try (Statement statement = connection().createStatement()) {
                var resultSet = statement.executeQuery("SELECT xuid, lastSeen FROM players;");
                Map<String, Instant> playerHistory = new HashMap<>();
                while (resultSet.next()) {
                    String xuid = resultSet.getString("xuid");
                    long lastSeenEpoch = resultSet.getLong("lastSeen");
                    playerHistory.put(xuid, Instant.ofEpochSecond(lastSeenEpoch));
                }
                return playerHistory;
            } catch (Exception e) {
                throw new IOException("Failed to read the player history: " + e.getMessage(), e);
            }
        }
    }
}
