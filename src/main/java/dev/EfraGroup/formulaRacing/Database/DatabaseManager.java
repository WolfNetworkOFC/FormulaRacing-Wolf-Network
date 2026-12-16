package dev.EfraGroup.formulaRacing.Database;

import dev.EfraGroup.formulaRacing.FileManager;
import dev.EfraGroup.formulaRacing.FormulaRacing;
import dev.EfraGroup.formulaRacing.Heat.Heats;
import dev.EfraGroup.formulaRacing.Heat.TeamHeatEntry;
import dev.EfraGroup.formulaRacing.Heat.GimmickConfig;
import dev.EfraGroup.formulaRacing.team.Team;
import dev.EfraGroup.formulaRacing.Utils.DiscordUtils;
import dev.EfraGroup.formulaRacing.Utils.ItemComponentParser;
import dev.EfraGroup.formulaRacing.Utils.MinecraftVersion;
import dev.EfraGroup.formulaRacing.Utils.TimerUtils;
import dev.EfraGroup.formulaRacing.Utils.WorldEditSelect;
import dev.EfraGroup.formulaRacing.TimeTrial.Timing.OfficialTime;
import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import dev.EfraGroup.formulaRacing.Utils.SchedulerHelper;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.ItemMeta;

public class DatabaseManager {

    private String resolvePlatform(UUID playerUUID, String playerName) {
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("Floodgate")
                    || Bukkit.getPluginManager().isPluginEnabled("floodgate")) {
                if (org.geysermc.floodgate.api.FloodgateApi.getInstance().isFloodgatePlayer(playerUUID)) {
                    return "BEDROCK";
                }
                return "JAVA";
            }
        } catch (NoClassDefFoundError | Exception ignored) {
        }
        return (playerName != null && (playerName.startsWith("*") || playerName.startsWith("."))) ? "BEDROCK" : "JAVA";
    }

    private final FormulaRacing plugin;
    private Connection connection;
    private final Map<String, List<RegionData>> checkpointsCache =
        new ConcurrentHashMap<>();
    private final Map<String, Integer> checkpointCountCache =
        new ConcurrentHashMap<>();
    /** Bulk-loaded once from getAllTrackTags(); avoids one query per track. */
    private Map<String, List<String>> trackTagsCache;
    private final Map<UUID, Boolean> ttScoreboardCache =
        new ConcurrentHashMap<>();
    private final Map<UUID, String> languageCache = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> ttEnabledCache = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> compactScoreboardCache =
        new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> raceProgressBarCache =
        new ConcurrentHashMap<>();
    private final Map<UUID, String> playerColor1Cache =
        new ConcurrentHashMap<>();
    private final Map<UUID, String> playerColor2Cache =
        new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> suspendedTimeTrialFlag =
        new ConcurrentHashMap<>();

    public enum DatabaseType {
        SQLITE,
        MYSQL,
    }

    private DatabaseType databaseType;
    private boolean isDatabaseInitialized = false; // Flag to ensure single initialization
    private boolean trackSchemaReady = false;
    private boolean playerTimeSchemaReady = false;

    public DatabaseManager(FormulaRacing plugin, FileManager fileManager) {
        this.plugin = plugin;

        // 1. Sets the database type
        try {
            this.databaseType = DatabaseType.valueOf(
                fileManager.getDatabaseType().toUpperCase()
            );
        } catch (IllegalArgumentException e) {
            this.databaseType = DatabaseType.SQLITE;
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Invalid database type in config. Using SQLite by default."
                );
        }

        // 2. Opens initial connection and initializes tables
        try {
            getOrConnect();
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Initial database connection established successfully (" +
                        databaseType +
                        ")."
                );
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] CRITICAL FAILURE connecting to database: " +
                        e.getMessage()
                );
            // Optional: Disable plugin if database is essential
            // Bukkit.getPluginManager().disablePlugin(plugin);
        }
    }

    public synchronized Connection getOrConnect() throws SQLException {
        // 1. If the connection already exists, test if it still works
        if (connection != null && !connection.isClosed()) {
            try (Statement stmt = connection.createStatement()) {
                stmt.setQueryTimeout(1); // Quick timeout for the test
                stmt.execute("SELECT 1;");
                this.ensureTrackSchema(connection);
                this.ensurePlayerTimeSchema(connection);
                return connection; // Connection is alive, return it
            } catch (SQLException e) {
                // If SELECT 1 fails, the connection died. Close and create a new one.
                try {
                    connection.close();
                } catch (SQLException ignored) {}
            }
        }

        // 2. If we got here, it's either the first time or the old connection dropped
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists()) {
            dataFolder.mkdirs();
        }

        File dbFile = new File(dataFolder, plugin.getFileManager().getSQLiteFile());
        SQLException lastException = null;

        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                // Creates the SINGLE connection
                this.connection = DriverManager.getConnection(
                    "jdbc:sqlite:" + dbFile.getAbsolutePath()
                );

                try (Statement stmt = connection.createStatement()) {
                    stmt.execute("PRAGMA journal_mode=WAL;");
                    stmt.execute("PRAGMA synchronous=NORMAL;");
                    stmt.execute("PRAGMA busy_timeout=15000;");
                }

                if (!isDatabaseInitialized) {
                    initDatabase(connection);
                    this.isDatabaseInitialized = true;
                }
                // Safety net: ensure team tables exist even if initDatabase
                // aborted midway on legacy DBs (e.g. an ALTER failing before the
                // CREATE TABLE statements run). IF NOT EXISTS makes this cheap.
                try (Statement stmt = connection.createStatement()) {
                    stmt.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS fr_teams (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE, creatorUUID TEXT, dateCreated INTEGER, tuning TEXT)"
                    );
                    stmt.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS fr_team_players (teamId INTEGER NOT NULL, playerUUID TEXT NOT NULL, PRIMARY KEY(teamId, playerUUID))"
                    );
                    stmt.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS fr_team_heat_entries (id INTEGER PRIMARY KEY AUTOINCREMENT, heatId INTEGER NOT NULL, teamId INTEGER NOT NULL, activeDriverUUID TEXT, currentLap INTEGER DEFAULT 0, currentCheckpoint INTEGER DEFAULT 0, startPosition INTEGER DEFAULT 0, pits INTEGER DEFAULT 0, laps INTEGER DEFAULT 0, finished INTEGER DEFAULT 0, lastSwapLap INTEGER DEFAULT -1, startTime INTEGER, endTime INTEGER)"
                    );
                    stmt.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS fr_team_laps (id INTEGER PRIMARY KEY AUTOINCREMENT, teamHeatEntryId INTEGER NOT NULL, lapStart INTEGER, lapEnd INTEGER, pitted INTEGER NOT NULL DEFAULT 0)"
                    );
                } catch (SQLException ignored) {}
                this.ensureTrackSchema(connection);
                this.ensurePlayerTimeSchema(connection);

                return connection;
            } catch (SQLException e) {
                lastException = e;
                if (
                    e.getMessage() != null &&
                    (e.getMessage().contains("database is locked") ||
                        e.getMessage().contains("SQLITE_BUSY"))
                ) {
                    try {
                        Thread.sleep(50L * attempt);
                    } catch (InterruptedException ignored) {}
                    continue;
                }
                throw e;
            }
        }
        throw lastException != null
            ? lastException
            : new SQLException("Não foi possível obter conexão SQLite");
    }

    public boolean saveDrsZone(
            String trackName,
            String type, // "detect", "drs", "end"
            Location min,
            Location max
    ) {
        // Validate inputs
        if (trackName == null || trackName.isBlank()) {
            Bukkit.getLogger().warning("[FormulaRacing] saveDrsZone: trackName is null or blank");
            return false;
        }
        if (type == null || type.isBlank()) {
            Bukkit.getLogger().warning("[FormulaRacing] saveDrsZone: type is null or blank");
            return false;
        }
        if (min == null || max == null) {
            Bukkit.getLogger().warning("[FormulaRacing] saveDrsZone: min or max location is null");
            return false;
        }
        if (min.getWorld() == null) {
            Bukkit.getLogger().warning("[FormulaRacing] saveDrsZone: min location has no world");
            return false;
        }

        // Normalize coordinates (ensure min is actually the minimum)
        double minX = Math.min(min.getX(), max.getX());
        double minY = Math.min(min.getY(), max.getY());
        double minZ = Math.min(min.getZ(), max.getZ());
        double maxX = Math.max(min.getX(), max.getX());
        double maxY = Math.max(min.getY(), max.getY());
        double maxZ = Math.max(min.getZ(), max.getZ());

        String sql = "INSERT INTO fr_drs (trackNameWS, world, type, " +
                "regionMinX, regionMinY, regionMinZ, " +
                "regionMaxX, regionMaxY, regionMaxZ) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?);";

        try (Connection conn = getOrConnect();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackName.toLowerCase().replaceAll("\\s+", ""));
            ps.setString(2, min.getWorld().getName());
            ps.setString(3, type.toLowerCase());
            ps.setDouble(4, minX);
            ps.setDouble(5, minY);
            ps.setDouble(6, minZ);
            ps.setDouble(7, maxX);
            ps.setDouble(8, maxY);
            ps.setDouble(9, maxZ);

            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            Bukkit.getLogger().severe("[FormulaRacing] Erro ao adicionar nova zona de DRS (" + type + "): " + e.getMessage());
            return false;
        }
    }
    /**
     * Remove todas as zonas de DRS vinculadas a uma pista específica.
     */
    public boolean clearAllDrsRegions(String trackName) {
        // Use DELETE to remove all rows that share the track name
        String sql = "DELETE FROM fr_drs WHERE trackNameWS = ?;";

        try (
                Connection conn = getOrConnect();
                PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, trackName);

            // Instead of just checking > 0, we execute the action.
            // If there's nothing to delete, it's not necessarily an "error".
            ps.executeUpdate();
            return true;

        } catch (SQLException e) {
            Bukkit.getLogger().severe(
                    "[FormulaRacing] Erro ao deletar regiões de DRS da pista " +
                            trackName + ": " + e.getMessage()
            );
            return false;
        }
    }


    /**
     * Salva as coordenadas da região de START (onde o carro para) no banco de dados.
     */
    public synchronized boolean savePitStopStart(
        String trackName,
        Location min,
        Location max
    ) {
        if (trackName == null) return false;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String sql =
            "INSERT INTO fr_pit_stops (trackNameWS, " +
            "minX, minY, minZ, maxX, maxY, maxZ, " +
            "startMinX, startMinY, startMinZ, startMaxX, startMaxY, startMaxZ, world) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET " +
            "startMinX=excluded.startMinX, startMinY=excluded.startMinY, startMinZ=excluded.startMinZ, " +
            "startMaxX=excluded.startMaxX, startMaxY=excluded.startMaxY, startMaxZ=excluded.startMaxZ, " +
            "minX=excluded.minX, minY=excluded.minY, minZ=excluded.minZ, " +
            "maxX=excluded.maxX, maxY=excluded.maxY, maxZ=excluded.maxZ";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, min.getX());
                ps.setDouble(3, min.getY());
                ps.setDouble(4, min.getZ());
                ps.setDouble(5, max.getX());
                ps.setDouble(6, max.getY());
                ps.setDouble(7, max.getZ());
                ps.setDouble(8, min.getX());
                ps.setDouble(9, min.getY());
                ps.setDouble(10, min.getZ());
                ps.setDouble(11, max.getX());
                ps.setDouble(12, max.getY());
                ps.setDouble(13, max.getZ());
                ps.setString(14, min.getWorld().getName());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Inicializa todas as tabelas do banco de dados.
     * @param conn A conexão ativa passada pelo método inicializador para evitar recursão.
     */
    private void initDatabase(Connection conn) {
        try {
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                // 1. Global Table Configurations (Cameras, Tracks, Regions)
                stmt.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS fr_cameras (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        trackNameWS TEXT DEFAULT NULL,
                        worldName TEXT NOT NULL,
                        x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL,
                        yaw REAL NOT NULL, pitch REAL NOT NULL
                    )"""
                );
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN cam_index INTEGER DEFAULT NULL"); } catch (SQLException ignored) {}
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN min_x REAL DEFAULT NULL"); } catch (SQLException ignored) {}
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN min_y REAL DEFAULT NULL"); } catch (SQLException ignored) {}
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN min_z REAL DEFAULT NULL"); } catch (SQLException ignored) {}
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN max_x REAL DEFAULT NULL"); } catch (SQLException ignored) {}
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN max_y REAL DEFAULT NULL"); } catch (SQLException ignored) {}
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN max_z REAL DEFAULT NULL"); } catch (SQLException ignored) {}
                try { stmt.executeUpdate("ALTER TABLE fr_cameras ADD COLUMN label TEXT DEFAULT NULL"); } catch (SQLException ignored) {}
                try {
                    stmt.executeUpdate("UPDATE fr_player_times SET plataforma = 'JAVA' WHERE plataforma = 'Java'");
                } catch (SQLException ignored) {}
                // Teams
                stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS fr_teams (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE, creatorUUID TEXT, dateCreated INTEGER, tuning TEXT)"
                );
                stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS fr_team_players (teamId INTEGER NOT NULL, playerUUID TEXT NOT NULL, PRIMARY KEY(teamId, playerUUID))"
                );
                stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS fr_team_heat_entries (id INTEGER PRIMARY KEY AUTOINCREMENT, heatId INTEGER NOT NULL, teamId INTEGER NOT NULL, activeDriverUUID TEXT, currentLap INTEGER DEFAULT 0, currentCheckpoint INTEGER DEFAULT 0, startPosition INTEGER DEFAULT 0, pits INTEGER DEFAULT 0, laps INTEGER DEFAULT 0, finished INTEGER DEFAULT 0, lastSwapLap INTEGER DEFAULT -1, startTime INTEGER, endTime INTEGER)"
                );
                stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS fr_team_laps (id INTEGER PRIMARY KEY AUTOINCREMENT, teamHeatEntryId INTEGER NOT NULL, lapStart INTEGER, lapEnd INTEGER, pitted INTEGER NOT NULL DEFAULT 0)"
                );
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_tracks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    trackName TEXT NOT NULL,
                    trackNameWS TEXT DEFAULT NULL,
                    uuid TEXT NOT NULL,
                    description TEXT,
                    creatorName TEXT,
                    creatorUUID TEXT,
                    spawnPoint_x REAL, spawnPoint_y REAL, spawnPoint_z REAL,
                    spawnPoint_yaw REAL, spawnPoint_pitch REAL,
                    finishAll_x REAL, finishAll_y REAL, finishAll_z REAL,
                    finishAll_yaw REAL, finishAll_pitch REAL,
                    worldName TEXT, icon_name TEXT, open INTEGER DEFAULT 0,
                    TAGS TEXT DEFAULT '',
                    DIFFICULTY TEXT DEFAULT '',
                    gridsPerRow INTEGER DEFAULT 0,
                    minVersion TEXT DEFAULT NULL,
                    contributors TEXT DEFAULT ''
                )"""
            );
            ensureTrackMinVersionColumn(connection);
            ensureTrackGridsPerRowColumn(connection);

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_track_finish_positions (
                    trackNameWS TEXT NOT NULL,
                    position INTEGER NOT NULL,
                    x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL,
                    yaw REAL NOT NULL, pitch REAL NOT NULL, worldName TEXT,
                    PRIMARY KEY (trackNameWS, position)
                )"""
            );

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_track_medals (
                    trackNameWS TEXT NOT NULL,
                    medal TEXT NOT NULL,
                    time_seconds REAL NOT NULL,
                    PRIMARY KEY (trackNameWS, medal)
                )"""
            );

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_player_medals (
                    player_uuid TEXT NOT NULL,
                    trackNameWS TEXT NOT NULL,
                    medal TEXT NOT NULL,
                    time_seconds REAL NOT NULL,
                    achieved_at INTEGER DEFAULT NULL,
                    PRIMARY KEY (player_uuid, trackNameWS, medal)
                )"""
            );
            try {
                stmt.executeUpdate("ALTER TABLE fr_player_medals ADD COLUMN achieved_at INTEGER DEFAULT NULL");
            } catch (SQLException ignored) {}

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_regions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    trackNameWS TEXT DEFAULT NULL,
                    regionType TEXT, regionShape TEXT, worldName TEXT,
                    min_x REAL, min_y REAL, min_z REAL,
                    max_x REAL, max_y REAL, max_z REAL,
                    points TEXT
                )"""
            );
            
            try {
                stmt.executeUpdate("ALTER TABLE fr_regions ADD COLUMN regionShape TEXT DEFAULT 'AABB'");
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate("ALTER TABLE fr_regions ADD COLUMN points TEXT");
            } catch (SQLException ignored) {}

            // 2. Official Race System (Events, Rounds, Heats, Drivers, Laps)
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_events (id INTEGER PRIMARY KEY AUTOINCREMENT, creatorUUID TEXT NOT NULL, name TEXT NOT NULL, trackNameWS TEXT DEFAULT NULL, creationTime INTEGER DEFAULT NULL, state TEXT NOT NULL, openSign INTEGER NOT NULL DEFAULT 1)"
            );
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_rounds (id INTEGER PRIMARY KEY AUTOINCREMENT, eventId INTEGER NOT NULL, roundIndex INTEGER NOT NULL DEFAULT 1, type TEXT DEFAULT NULL, state TEXT NOT NULL)"
            );
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_heats (id INTEGER PRIMARY KEY AUTOINCREMENT, roundId INTEGER NOT NULL, heatNumber INTEGER NOT NULL, state TEXT NOT NULL, startTime INTEGER DEFAULT NULL, endTime INTEGER DEFAULT NULL, fastestLapUUID TEXT, totalLaps INTEGER DEFAULT NULL, totalPitstops INTEGER DEFAULT NULL, timeLimit INTEGER DEFAULT NULL, startDelay INTEGER DEFAULT NULL, maxDrivers INTEGER DEFAULT NULL, lonely INTEGER DEFAULT NULL, canReset INTEGER DEFAULT NULL, lapReset INTEGER DEFAULT NULL, colisao TEXT DEFAULT 'DISABLED', drs INTEGER DEFAULT 0, driverswap INTEGER DEFAULT 0, drsdowntime REAL DEFAULT 0.0, drsdownpower REAL DEFAULT 0.0, reversegrid INTEGER DEFAULT 0, ghostingdelta REAL DEFAULT 0.0, pushtopass INTEGER DEFAULT 0, pushtopasspower REAL DEFAULT 0.0, realistc INTEGER DEFAULT 0, eliminationInterval INTEGER DEFAULT 30, minimumDrivers INTEGER DEFAULT 2, rowStartDelay INTEGER DEFAULT 0, finalRaceTimeout INTEGER DEFAULT 120, ers INTEGER DEFAULT 0, heatconfig TEXT DEFAULT NULL)"
            );
            // Idempotent ALTER TABLE columns for existing databases
            String[] heatAlterColumns = {
                "ALTER TABLE fr_heats ADD COLUMN colisao TEXT DEFAULT 'DISABLED'",
                "ALTER TABLE fr_heats ADD COLUMN drs INTEGER DEFAULT 0",
                "ALTER TABLE fr_heats ADD COLUMN driverswap INTEGER DEFAULT 0",
                "ALTER TABLE fr_heats ADD COLUMN drsdowntime REAL DEFAULT 0.0",
                "ALTER TABLE fr_heats ADD COLUMN drsdownpower REAL DEFAULT 0.0",
                "ALTER TABLE fr_heats ADD COLUMN reversegrid INTEGER DEFAULT 0",
                "ALTER TABLE fr_heats ADD COLUMN ghostingdelta REAL DEFAULT 0.0",
                "ALTER TABLE fr_heats ADD COLUMN pushtopass INTEGER DEFAULT 0",
                "ALTER TABLE fr_heats ADD COLUMN pushtopasspower REAL DEFAULT 0.0",
                "ALTER TABLE fr_heats ADD COLUMN realistc INTEGER DEFAULT 0",
                "ALTER TABLE fr_heats ADD COLUMN eliminationInterval INTEGER DEFAULT 30",
                "ALTER TABLE fr_heats ADD COLUMN minimumDrivers INTEGER DEFAULT 2",
                "ALTER TABLE fr_heats ADD COLUMN rowStartDelay INTEGER DEFAULT 0",
                "ALTER TABLE fr_heats ADD COLUMN finalRaceTimeout INTEGER DEFAULT 120",
                "ALTER TABLE fr_heats ADD COLUMN ers INTEGER DEFAULT 0",
                "ALTER TABLE fr_heats ADD COLUMN heatconfig TEXT DEFAULT NULL",
            };
            for (String alterSql : heatAlterColumns) {
                try {
                    stmt.executeUpdate(alterSql);
                } catch (SQLException ignored) {}
            }
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_drivers (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT NOT NULL, heatId INTEGER NOT NULL, position INTEGER NOT NULL, startPosition INTEGER NOT NULL, startTime INTEGER, endTime INTEGER, pitstops INTEGER, qualifyingTime INTEGER)"
            );
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_laps (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT NOT NULL, heatId INTEGER NOT NULL, tracknameWS TEXT NOT NULL, lapStart INTEGER, lapEnd INTEGER, pitted INTEGER NOT NULL DEFAULT 0)"
            );
            // Teams
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_teams (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE, creatorUUID TEXT, dateCreated INTEGER, tuning TEXT)"
            );
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_team_players (teamId INTEGER NOT NULL, playerUUID TEXT NOT NULL, PRIMARY KEY(teamId, playerUUID))"
            );
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_team_heat_entries (id INTEGER PRIMARY KEY AUTOINCREMENT, heatId INTEGER NOT NULL, teamId INTEGER NOT NULL, activeDriverUUID TEXT, currentLap INTEGER DEFAULT 0, currentCheckpoint INTEGER DEFAULT 0, startPosition INTEGER DEFAULT 0, pits INTEGER DEFAULT 0, laps INTEGER DEFAULT 0, finished INTEGER DEFAULT 0, lastSwapLap INTEGER DEFAULT -1, startTime INTEGER, endTime INTEGER)"
            );
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_team_laps (id INTEGER PRIMARY KEY AUTOINCREMENT, teamHeatEntryId INTEGER NOT NULL, lapStart INTEGER, lapEnd INTEGER, pitted INTEGER NOT NULL DEFAULT 0)"
            );

            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_event_signups (id INTEGER PRIMARY KEY AUTOINCREMENT, eventId INTEGER NOT NULL, uuid TEXT NOT NULL, type TEXT NOT NULL DEFAULT 'SUBSCRIBER', subscriptionTime INTEGER NOT NULL, confirmed INTEGER NOT NULL DEFAULT 0)"
            );
            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_event_signups ADD COLUMN type TEXT NOT NULL DEFAULT 'SUBSCRIBER'"
                );
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_event_signups ADD COLUMN confirmed INTEGER NOT NULL DEFAULT 0"
                );
            } catch (SQLException ignored) {}

            // Soft-delete columns
            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_events ADD COLUMN isRemoved INTEGER NOT NULL DEFAULT 0"
                );
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_rounds ADD COLUMN isRemoved INTEGER NOT NULL DEFAULT 0"
                );
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_heats ADD COLUMN isRemoved INTEGER NOT NULL DEFAULT 0"
                );
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_drivers ADD COLUMN isRemoved INTEGER NOT NULL DEFAULT 0"
                );
            } catch (SQLException ignored) {}

            // 3. BoatUtils and Checkpoints
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_boatutils (
                    trackNameWS TEXT PRIMARY KEY,
                    stepHeight REAL DEFAULT 1.25,
                    defaultSlipperiness REAL DEFAULT 0.6,
                    fallDamage BOOLEAN DEFAULT TRUE,
                    waterElevation BOOLEAN DEFAULT FALSE,
                    airControl BOOLEAN DEFAULT TRUE,
                    jumpForce REAL DEFAULT 0.36,
                    gravity DOUBLE DEFAULT -0.03999999910593033,
                    yawAcceleration REAL DEFAULT 1.0,
                    forwardAcceleration REAL DEFAULT 0.04,
                    backwardAcceleration REAL DEFAULT 0.005,
                    turningForwardAcceleration REAL DEFAULT 0.005,
                    allowAccelerationStacking BOOLEAN DEFAULT TRUE,
                    underwaterControl BOOLEAN DEFAULT TRUE,
                    surfaceWaterControl BOOLEAN DEFAULT TRUE,
                    coyoteTime INT DEFAULT 0,
                    waterJumping BOOLEAN DEFAULT TRUE,
                    swimForce REAL DEFAULT 0.0,
                    collisionMode SMALLINT DEFAULT 0,
                    airStepping BOOLEAN DEFAULT FALSE,
                    tenStepInterpolation BOOLEAN DEFAULT FALSE,
                    collisionResolution TINYINT DEFAULT 5,
                    customSlipperiness TEXT DEFAULT NULL,
                    perBlockSetting TEXT DEFAULT NULL,
                    walltapMultiplier REAL DEFAULT 0.0,
                    jumps INT DEFAULT 1,
                    scale REAL DEFAULT 1.0,
                    stepUpSlipperiness REAL DEFAULT 1.0,
                    fixDoubleWaterElevation BOOLEAN DEFAULT FALSE,
                    lateralSlipperiness REAL DEFAULT 1.0,
                    brakeSlipperiness REAL DEFAULT 1.0,
                    multiStepping BOOLEAN DEFAULT FALSE,
                    maxSpeed REAL DEFAULT -1.0,
                    maxSpeedResistance REAL DEFAULT 0.0,
                    honeyCompatibility BOOLEAN DEFAULT FALSE,
                    collisionFilter TEXT DEFAULT NULL,
                    minObuVersion INT DEFAULT 1
                )"""
            );
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN walltapMultiplier REAL DEFAULT 0.0;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN jumps INT DEFAULT 1;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN scale REAL DEFAULT 1.0;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN stepUpSlipperiness REAL DEFAULT 1.0;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN fixDoubleWaterElevation BOOLEAN DEFAULT FALSE;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN lateralSlipperiness REAL DEFAULT 1.0;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN brakeSlipperiness REAL DEFAULT 1.0;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN multiStepping BOOLEAN DEFAULT FALSE;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN maxSpeed REAL DEFAULT -1.0;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN maxSpeedResistance REAL DEFAULT 0.0;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN honeyCompatibility BOOLEAN DEFAULT FALSE;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN collisionFilter TEXT DEFAULT NULL;");
            } catch (SQLException ignored) {}
            try {
                stmt.execute("ALTER TABLE fr_boatutils ADD COLUMN minObuVersion INT DEFAULT 1;");
            } catch (SQLException ignored) {}

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_checkpoint (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    trackNameWS TEXT DEFAULT NULL,
                    checkpointId INTEGER NOT NULL,
                    worldName TEXT NOT NULL,
                    shape TEXT DEFAULT 'AABB',
                    points TEXT,
                    min_x REAL NOT NULL, min_y REAL NOT NULL, min_z REAL NOT NULL,
                    max_x REAL NOT NULL, max_y REAL NOT NULL, max_z REAL NOT NULL
                )"""
            );

            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_checkpoint ADD COLUMN shape TEXT DEFAULT 'AABB'"
                );
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate(
                    "ALTER TABLE fr_checkpoint ADD COLUMN points TEXT"
                );
            } catch (SQLException ignored) {}

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_checkpoint_times (
                    timetrial_id INTEGER NOT NULL,
                    player_uuid TEXT NOT NULL,
                    trackNameWS TEXT DEFAULT NULL,
                    checkpointId INTEGER NOT NULL,
                    time REAL NOT NULL,
                    PRIMARY KEY (player_uuid, trackNameWS, checkpointId)
                )"""
            );

            stmt.executeUpdate("DROP TABLE IF EXISTS fr_timetrial_duels");
            stmt.executeUpdate("DROP TABLE IF EXISTS fr_timetrial_dueltimes");
            stmt.executeUpdate(
                "DROP TABLE IF EXISTS fr_timetrial_duel_players"
            );

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_timetrial_duels_checkpoint_times (
                    timetrial_id INTEGER NOT NULL,
                    duel_id INTEGER NOT NULL,
                    player_uuid TEXT NOT NULL,
                    trackNameWS TEXT DEFAULT NULL,
                    checkpointId INTEGER NOT NULL,
                    time REAL NOT NULL,
                    PRIMARY KEY (player_uuid, trackNameWS, checkpointId)
                )"""
            );
            // 4. DUEL System
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_timetrial_duels (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    owner VARCHAR(36) NOT NULL,
                    trackNameWS VARCHAR(64) NOT NULL,
                    started_in TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    finished_in TIMESTAMP NULL,
                    laps INT DEFAULT 1,
                    time_limit DOUBLE DEFAULT 0,
                    lonely BOOLEAN DEFAULT TRUE,
                    state VARCHAR(20) DEFAULT 'WAITING',
                    winner VARCHAR(36) NULL
                )"""
            );
            try {
                stmt.execute(
                    "ALTER TABLE fr_players ADD COLUMN lang STRING DEFAULT NULL;"
                );
            } catch (SQLException ignored) {}
            try {
                stmt.execute(
                    "ALTER TABLE fr_players ADD COLUMN selectedHeat INTEGER DEFAULT NULL;"
                );
            } catch (SQLException ignored) {}
            try {
                stmt.execute(
                    "ALTER TABLE fr_players ADD COLUMN raceProgressBar INTEGER DEFAULT 1;"
                );
            } catch (SQLException ignored) {}

            // Safe migration for the winner column
            try {
                stmt.execute(
                    "ALTER TABLE fr_timetrial_duels ADD COLUMN winner VARCHAR(36) NULL;"
                );
            } catch (SQLException ignored) {}

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_timetrial_dueltimes (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    duel_id INTEGER NOT NULL,
                    playerName VARCHAR(36) NOT NULL,
                    time DOUBLE DEFAULT 0,
                    checkpointsReached INT DEFAULT 0,
                    finished BOOLEAN DEFAULT FALSE,
                    FOREIGN KEY (duel_id) REFERENCES fr_timetrial_duels(id) ON DELETE CASCADE
                )"""
            );

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_timetrial_duel_players (
                     duel_id INTEGER PRIMARY KEY,
                     players TEXT NOT NULL,
                     FOREIGN KEY (duel_id) REFERENCES fr_timetrial_duels(id) ON DELETE CASCADE
                )"""
            );
            try {
                stmt.executeUpdate("DROP TABLE IF EXISTS fr_drs;");
            } catch (SQLException ignored) {}
            // 5. Player and Time System (Time Trial)
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_player_times (
                     id INTEGER PRIMARY KEY AUTOINCREMENT,
                     trackNameWS TEXT NOT NULL,
                     player_uuid TEXT NOT NULL,
                     player_name TEXT NOT NULL,
                     bestTime REAL DEFAULT 0,
                     checkpointsReached INTEGER DEFAULT 0,
                     finished BOOLEAN DEFAULT FALSE,
                    plataforma TEXT DEFAULT 'JAVA',
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    official_ticks INTEGER DEFAULT NULL,
                    display_millis INTEGER DEFAULT NULL,
                    timing_source TEXT DEFAULT 'LEGACY',
                    run_id TEXT
                )"""
            );
            ensurePlayerTimeColumns(stmt);
            migratePlayerTimes(stmt);

            stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS fr_drs (" +
                            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "trackNameWS TEXT NOT NULL, " +
                            "regionMinX REAL, regionMinY REAL, regionMinZ REAL, " +
                            "regionMaxX REAL, regionMaxY REAL, regionMaxZ REAL, " +
                            "world TEXT NOT NULL, " + // <-- Comma added here
                            "type TEXT NOT NULL" +     // <-- Now the type goes in a separate column
                            ");"
            );

            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_players (
                    uuid TEXT PRIMARY KEY,
                    displayName TEXT NOT NULL,
                    color1 TEXT, color2 TEXT,
                    timetrialScoreboard INTEGER DEFAULT 1,
                    baseBoat INTEGER DEFAULT 1,
                    timetrial INTEGER DEFAULT 1,
                    announceCheckpoint INTEGER DEFAULT 1,
                    announceLap INTEGER DEFAULT 1,
                    compactScoreboard INTEGER DEFAULT 0,
                    raceProgressBar INTEGER DEFAULT 1,
                    music INTEGER DEFAULT 1,
                    animation INTEGER DEFAULT 1,
                    horn INTEGER DEFAULT 1,
                    hat INTEGER DEFAULT 1,
                    boots INTEGER DEFAULT 1,
                    lastKnownTrackz TEXT,
                    lonelyMode INTEGER DEFAULT 0,
                    selectedEvent TEXT DEFAULT NULL,
                    selectedHeat INTEGER DEFAULT NULL,
                    lang TEXT DEFAULT NULL
                )"""
            );

            // 6. Others
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_holograms (trackNameWS TEXT PRIMARY KEY, world TEXT, x REAL, y REAL, z REAL, java_enabled INTEGER DEFAULT 1, bedrock_enabled INTEGER DEFAULT 1, bedrock_world TEXT, bedrock_x REAL, bedrock_y REAL, bedrock_z REAL)"
            );
            // Migration: add bedrock columns if missing (older databases)
            migrateHologramTable(stmt);
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_duel_elo (" +
                "uuid TEXT PRIMARY KEY, elo INTEGER DEFAULT 1200, wins INTEGER DEFAULT 0, losses INTEGER DEFAULT 0)"
            );
            // Migration for existing databases that lack toggle columns
            try {
                stmt.executeUpdate("ALTER TABLE fr_holograms ADD COLUMN java_enabled INTEGER DEFAULT 1");
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate("ALTER TABLE fr_holograms ADD COLUMN bedrock_enabled INTEGER DEFAULT 1");
            } catch (SQLException ignored) {}
            stmt.executeUpdate(
                "CREATE TABLE IF NOT EXISTS fr_party (id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL UNIQUE, members TEXT NOT NULL)"
            );
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_grid_positions (
                    id INTEGER NOT NULL,
                    trackNameWS TEXT DEFAULT NULL,
                    positionIndex INTEGER NOT NULL,
                    x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL,
                    yaw REAL NOT NULL, pitch REAL NOT NULL, world TEXT,
                    PRIMARY KEY (id, trackNameWS),
                    UNIQUE (positionIndex, trackNameWS)
                )"""
            );
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_qualigrid_positions (
                    id INTEGER NOT NULL,
                    trackNameWS TEXT DEFAULT NULL,
                    positionIndex INTEGER NOT NULL,
                    x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL,
                    yaw REAL NOT NULL, pitch REAL NOT NULL, world TEXT,
                    PRIMARY KEY (id, trackNameWS),
                    UNIQUE (positionIndex, trackNameWS)
                )"""
            );
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_pit_lanes (
                    trackNameWS TEXT NOT NULL,
                    pitId INTEGER NOT NULL,
                    minX REAL NOT NULL, minY REAL NOT NULL, minZ REAL NOT NULL,
                    maxX REAL NOT NULL, maxY REAL NOT NULL, maxZ REAL NOT NULL,
                    world TEXT NOT NULL,
                    PRIMARY KEY (trackNameWS, pitId)
                )"""
            );
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_pit_stops (
                    trackNameWS TEXT NOT NULL PRIMARY KEY,
                    entryMinX REAL, entryMinY REAL, entryMinZ REAL,
                    entryMaxX REAL, entryMaxY REAL, entryMaxZ REAL,
                    exitMinX REAL, exitMinY REAL, exitMinZ REAL,
                    exitMaxX REAL, exitMaxY REAL, exitMaxZ REAL,
                    world TEXT NOT NULL
                )"""
            );

            // Gimmicks: definition lives per track, the schedule links it to a heat.
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_gimmicks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    trackNameWS TEXT NOT NULL,
                    worldName TEXT NOT NULL,
                    x REAL NOT NULL, y REAL NOT NULL, z REAL NOT NULL,
                    pasteWithAir BOOLEAN NOT NULL DEFAULT 0,
                    announceMessage TEXT DEFAULT NULL,
                    enabled BOOLEAN NOT NULL DEFAULT 1,
                    createdBy TEXT DEFAULT NULL,
                    createdAt BIGINT DEFAULT 0
                )"""
            );
            stmt.executeUpdate(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_fr_gimmicks_track_name ON fr_gimmicks (trackNameWS, name)"
            );
            stmt.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS fr_heat_gimmicks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    heatId INTEGER NOT NULL,
                    gimmickId INTEGER NOT NULL,
                    triggerLap INTEGER NOT NULL
                )"""
            );
            stmt.executeUpdate(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_fr_heat_gimmicks ON fr_heat_gimmicks (heatId, gimmickId)"
            );

            // MIGRATION: ensures all new columns exist (in case the table is old)
            String[] newColumns = {
                "entryMinX",
                "entryMinY",
                "entryMinZ",
                "entryMaxX",
                "entryMaxY",
                "entryMaxZ",
                "exitMinX",
                "exitMinY",
                "exitMinZ",
                "exitMaxX",
                "exitMaxY",
                "exitMaxZ",
            };
            for (String col : newColumns) {
                try {
                    stmt.executeUpdate(
                        "ALTER TABLE fr_pit_stops ADD COLUMN " + col + " REAL"
                    );
                } catch (SQLException ignored) {
                    // Column already exists – ignore
                }
            }

            // [NEW] Adds columns for the "Pit Area"
            String[] areaColumns = {
                "areaMinX",
                "areaMinY",
                "areaMinZ",
                "areaMaxX",
                "areaMaxY",
                "areaMaxZ",
            };
            for (String col : areaColumns) {
                try {
                    stmt.executeUpdate(
                        "ALTER TABLE fr_pit_stops ADD COLUMN " + col + " REAL"
                    );
                } catch (SQLException ignored) {
                    // Column already exists – ignore
                }
            }

            // Adds game_time column to the fr_tracks table
            try {
                stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN game_time INTEGER DEFAULT NULL");
            } catch (SQLException ignored) {}

            ensureTrackTagsColumn(conn);
            ensureTrackContributorsColumn(conn);
            ensureTrackDifficultyColumn(conn);

            // Adds icon_amount and icon_meta columns to fr_tracks
            try {
                stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN icon_amount INTEGER DEFAULT 1");
            } catch (SQLException ignored) {}
            try {
                stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN icon_meta TEXT DEFAULT NULL");
            } catch (SQLException ignored) {}

            // [NEW] Adds columns for "Start Region" to the fr_pit_stops table
            String[] startColumns = {
                "startMinX",
                "startMinY",
                "startMinZ",
                "startMaxX",
                "startMaxY",
                "startMaxZ",
            };
            for (String col : startColumns) {
                try {
                    stmt.executeUpdate(
                        "ALTER TABLE fr_pit_stops ADD COLUMN " + col + " REAL"
                    );
                } catch (SQLException ignored) {
                    // Column already exists – ignore
                }
            }

            // [NEW] Adds columns for "finishAll" to the fr_tracks table
            String[] finishAllColumns = {
                "finishAll_x",
                "finishAll_y",
                "finishAll_z",
                "finishAll_yaw",
                "finishAll_pitch",
            };
            for (String col : finishAllColumns) {
                try {
                    stmt.executeUpdate(
                        "ALTER TABLE fr_tracks ADD COLUMN " +
                            col +
                            " REAL DEFAULT NULL"
                    );
                } catch (SQLException ignored) {}
            }

            // Normalizes all boatutils to lowercase (removes duplicates with uppercase)
            stmt.executeUpdate("DELETE FROM fr_boatutils WHERE trackNameWS != LOWER(trackNameWS)");

            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Tabelas do banco de dados verificadas com sucesso."
                );
            }
            conn.commit();
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Erro crítico ao criar tabelas: " +
                        e.getMessage()
                );
            try {
                conn.rollback();
            } catch (SQLException ignored) {}
        } finally {
            try {
                conn.setAutoCommit(true);
            } catch (SQLException ignored) {}
        }
    }

   private synchronized void ensureTrackSchema(Connection conn) throws SQLException {
       if (this.trackSchemaReady) {
           return;
       }
       ensureTrackMinVersionColumn(conn);
       ensureTrackGridsPerRowColumn(conn);
       this.trackSchemaReady = true;
   }

   private synchronized void ensurePlayerTimeSchema(Connection conn) throws SQLException {
       if (this.playerTimeSchemaReady) {
           return;
       }
       try (Statement stmt = conn.createStatement()) {
           ensurePlayerTimeColumns(stmt);
           migratePlayerTimes(stmt);
       }
       this.playerTimeSchemaReady = true;
   }

   /** Idempotently adds the official-time columns to fr_player_times. */
   private void ensurePlayerTimeColumns(Statement stmt) {
       String[] columns = {
           "ALTER TABLE fr_player_times ADD COLUMN official_ticks INTEGER DEFAULT NULL",
           "ALTER TABLE fr_player_times ADD COLUMN display_millis INTEGER DEFAULT NULL",
           "ALTER TABLE fr_player_times ADD COLUMN timing_source TEXT DEFAULT 'LEGACY'",
           "ALTER TABLE fr_player_times ADD COLUMN run_id TEXT"
       };
       for (String sql : columns) {
           try {
               stmt.executeUpdate(sql);
           } catch (SQLException ignored) {
               // The column already exists.
           }
       }

       try {
           stmt.executeUpdate(
               "CREATE INDEX IF NOT EXISTS idx_fr_player_times_official " +
               "ON fr_player_times(trackNameWS, finished, official_ticks, display_millis, bestTime)"
           );
       } catch (SQLException ignored) {
           // Some MySQL installations do not support IF NOT EXISTS for indexes.
           try {
               stmt.executeUpdate(
                   "CREATE INDEX idx_fr_player_times_official " +
                   "ON fr_player_times(trackNameWS, finished, official_ticks, display_millis, bestTime)"
               );
           } catch (SQLException ignoredAgain) {
               // An equivalent index may already exist.
           }
       }

       try {
           stmt.executeUpdate(
               "CREATE UNIQUE INDEX IF NOT EXISTS idx_fr_player_times_run_id " +
               "ON fr_player_times(run_id)"
           );
       } catch (SQLException ignored) {
           // MySQL and SQLite both allow multiple NULL values in a UNIQUE index.
           try {
               stmt.executeUpdate(
                   "CREATE UNIQUE INDEX idx_fr_player_times_run_id " +
                   "ON fr_player_times(run_id)"
               );
           } catch (SQLException ignoredAgain) {
               // An equivalent index may already exist.
           }
       }
   }

   /** Backfills derived values for pre-official-time rows without changing bestTime. */
   private void migratePlayerTimes(Statement stmt) {
       try {
           stmt.executeUpdate(
               "UPDATE fr_player_times SET " +
                   "official_ticks = COALESCE(official_ticks, ROUND(bestTime * 20)), " +
                   "display_millis = COALESCE(display_millis, ROUND(bestTime * 1000)), " +
                   "timing_source = COALESCE(timing_source, 'LEGACY') " +
               "WHERE bestTime > 0 AND " +
                   "(official_ticks IS NULL OR display_millis IS NULL OR timing_source IS NULL) AND " +
                   "(timing_source IS NULL OR timing_source = 'LEGACY')"
           );
       } catch (SQLException ignored) {
           // A missing/unsupported cast or older schema must not block startup.
       }
   }

   /** SQL expressions that provide the official tick/display values or their legacy fallback. */
   private static String officialTicksExpression(String prefix) {
       return "COALESCE(" + prefix + "official_ticks, ROUND(" + prefix + "bestTime * 20))";
   }

   private static String displayMillisExpression(String prefix) {
       return "COALESCE(" + prefix + "display_millis, ROUND(" + prefix + "bestTime * 1000))";
   }

   /** SQL ordering that keeps official ticks first and legacy bestTime as fallback. */
   private static String officialOrderBy(String prefix) {
       return officialTicksExpression(prefix) + " ASC, " +
           displayMillisExpression(prefix) + " ASC, " +
           prefix + "bestTime ASC, " +
           prefix + "id ASC";
   }

   private static OfficialTime officialTimeFromResultSet(
       ResultSet rs,
       String ticksColumn,
       String displayColumn,
       String sourceColumn,
       String runIdColumn
   ) throws SQLException {
       double bestTime = rs.getDouble("bestTime");
       if (rs.wasNull()) bestTime = 0.0;

       Integer officialTicks = rs.getInt(ticksColumn);
       if (rs.wasNull()) {
           officialTicks = (int) Math.max(0L, Math.round(bestTime * 20.0));
       }
       Integer displayMillis = rs.getInt(displayColumn);
       if (rs.wasNull()) {
           displayMillis = (int) Math.max(0L, Math.round(bestTime * 1000.0));
       }
       String source = rs.getString(sourceColumn);
       if (source == null || source.isBlank()) source = "LEGACY";

       UUID runId = null;
       String runIdValue = rs.getString(runIdColumn);
       if (runIdValue != null && !runIdValue.isBlank()) {
           try {
               runId = UUID.fromString(runIdValue);
           } catch (IllegalArgumentException ignored) {
               // Keep a malformed legacy run id from breaking a best-time query.
           }
       }
       return new OfficialTime(officialTicks, displayMillis, source, runId);
   }

   /* =======================================================
      DRS REGIONS
======================================================= */
    public synchronized boolean deleteDRSRegionByID(int id) {
        String sql = "DELETE FROM fr_drs WHERE id = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, id);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return false;
    }


    /* =======================================================
       LEADERBOARD JAVA
 ======================================================= */
    public synchronized List<PlayerTime> getLeaderboardJava(String trackName) {
        List<PlayerTime> leaderboard = new ArrayList<>();
        String trackWS = trackName.replaceAll("\\s+", "");

        try {
            int totalCheckpoints = getCheckpointCount(trackWS);

            String sql = """
            SELECT player_uuid, player_name, bestTime, checkpointsReached, finished
            FROM (
                SELECT *, ROW_NUMBER() OVER (
                    PARTITION BY player_uuid
                    ORDER BY
                        finished DESC,
                        CASE WHEN finished = 1 THEN bestTime ELSE 999999 END ASC,
                        checkpointsReached DESC,
                        bestTime ASC
                ) as rn
                FROM fr_player_times
                WHERE LOWER(trackNameWS) = LOWER(?) AND plataforma = 'JAVA'
            ) t
            WHERE rn = 1
            ORDER BY
                finished DESC,
                CASE WHEN finished = 1 THEN bestTime ELSE 999999 END ASC,
                checkpointsReached DESC,
                bestTime ASC
            """;

            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String uuidString = rs.getString("player_uuid");
                        UUID playerUuid = (uuidString != null) ? UUID.fromString(uuidString) : null;

                        leaderboard.add(new PlayerTime(
                                playerUuid,
                                rs.getString("player_name"),
                                rs.getDouble("bestTime"),
                                rs.getInt("checkpointsReached"),
                                totalCheckpoints,
                                rs.getBoolean("finished")
                        ));
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return leaderboard;
    }

    /* =======================================================
          LEADERBOARD BEDROCK
    ======================================================= */
    public synchronized List<PlayerTime> getLeaderboardBedrock(String trackName) {
        List<PlayerTime> leaderboard = new ArrayList<>();
        String trackWS = trackName.replaceAll("\\s+", "");

        try {
            int totalCheckpoints = getCheckpointCount(trackWS);

            String sql = """
            SELECT player_uuid, player_name, bestTime, checkpointsReached, finished
            FROM (
                SELECT *, ROW_NUMBER() OVER (
                    PARTITION BY player_uuid
                    ORDER BY
                        finished DESC,
                        CASE WHEN finished = 1 THEN bestTime ELSE 999999 END ASC,
                        checkpointsReached DESC,
                        bestTime ASC
                ) as rn
                FROM fr_player_times
                WHERE LOWER(trackNameWS) = LOWER(?) AND plataforma = 'BEDROCK'
            ) t
            WHERE rn = 1
            ORDER BY
                finished DESC,
                CASE WHEN finished = 1 THEN bestTime ELSE 999999 END ASC,
                checkpointsReached DESC,
                bestTime ASC
            """;

            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String uuidString = rs.getString("player_uuid");
                        UUID playerUuid = (uuidString != null) ? UUID.fromString(uuidString) : null;

                        leaderboard.add(new PlayerTime(
                                playerUuid,
                                rs.getString("player_name"),
                                rs.getDouble("bestTime"),
                                rs.getInt("checkpointsReached"),
                                totalCheckpoints,
                                rs.getBoolean("finished")
                        ));
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return leaderboard;
    }


    /**
     * ✅ MIGRAÇÃO: Normaliza todos os trackNameWS no banco de dados
     * Converte para lowercase e remove espaços
     * Atualiza TODAS as tabelas que referenciam trackNameWS
     */
    public synchronized void normalizeAllTrackNames() {
        plugin
            .getDebugManager()
            .logDatabaseOperation("========================================");
        plugin
            .getDebugManager()
            .logDatabaseOperation(
                "[MIGRAÇÃO] Iniciando normalização de trackNameWS..."
            );
        plugin
            .getDebugManager()
            .logDatabaseOperation("========================================");

        try {
            Connection conn = getOrConnect();

            // ========== STEP 1: Map all old and new trackNameWS ==========
            Map<String, String> trackNameMapping = new HashMap<>(); // old -> new

            String sqlSelect = "SELECT trackName, trackNameWS FROM fr_tracks";
            try (
                PreparedStatement ps = conn.prepareStatement(sqlSelect);
                ResultSet rs = ps.executeQuery()
            ) {
                while (rs.next()) {
                    String trackName = rs.getString("trackName");
                    String oldTrackNameWS = rs.getString("trackNameWS");
                    String newTrackNameWS = oldTrackNameWS
                        .replaceAll("\\s+", "")
                        .toLowerCase();

                    if (!oldTrackNameWS.equals(newTrackNameWS)) {
                        trackNameMapping.put(oldTrackNameWS, newTrackNameWS);
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO] Mapeado: '" +
                                    oldTrackNameWS +
                                    "' -> '" +
                                    newTrackNameWS +
                                    "'"
                            );
                    }
                }
            }

            if (trackNameMapping.isEmpty()) {
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "[MIGRAÇÃO] Nenhuma pista precisa ser normalizada. Tudo OK!"
                    );
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "========================================"
                    );
                return;
            }

            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Encontradas " +
                        trackNameMapping.size() +
                        " pistas para normalizar"
                );
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_tracks"
                );
            String sqlUpdateTracks =
                "UPDATE fr_tracks SET trackNameWS = ? WHERE trackNameWS = ?";
            try (
                PreparedStatement ps = conn.prepareStatement(sqlUpdateTracks)
            ) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue()); // novo
                    ps.setString(2, entry.getKey()); // antigo
                    ps.executeUpdate();
                }
            }

            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_player_times"
                );
            String sqlUpdatePlayerTimes =
                "UPDATE fr_player_times SET trackNameWS = ? WHERE trackNameWS = ?";
            try (
                PreparedStatement ps = conn.prepareStatement(
                    sqlUpdatePlayerTimes
                )
            ) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_player_times: " +
                                    updated +
                                    " registros atualizados para '" +
                                    entry.getValue() +
                                    "'"
                            );
                    }
                }
            }

            // ========== STEP 4: Update fr_checkpoint ==========
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_checkpoint"
                );
            String sqlUpdateCheckpoint =
                "UPDATE fr_checkpoint SET trackNameWS = ? WHERE trackNameWS = ?";
            try (
                PreparedStatement ps = conn.prepareStatement(
                    sqlUpdateCheckpoint
                )
            ) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_checkpoint: " +
                                    updated +
                                    " checkpoints atualizados"
                            );
                    }
                }
            }

            // ========== STEP 5: Update fr_checkpoint_times ==========
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_checkpoint_times"
                );
            String sqlUpdateCheckpointTimes =
                "UPDATE fr_checkpoint_times SET trackNameWS = ? WHERE trackNameWS = ?";
            try (
                PreparedStatement ps = conn.prepareStatement(
                    sqlUpdateCheckpointTimes
                )
            ) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_checkpoint_times: " +
                                    updated +
                                    " tempos de checkpoint atualizados"
                            );
                    }
                }
            }

            // ========== STEP 6: Update fr_boatutils ==========
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_boatutils"
                );
            String sqlUpdateBoatUtils =
                "UPDATE fr_boatutils SET trackNameWS = ? WHERE trackNameWS = ?";
            try (
                PreparedStatement ps = conn.prepareStatement(sqlUpdateBoatUtils)
            ) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_boatutils: " +
                                    updated +
                                    " configurações atualizadas"
                            );
                    }
                }
            }

            // ========== STEP 7: Update fr_grid_positions ==========
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_grid_positions"
                );
            String sqlUpdateGrid =
                "UPDATE fr_grid_positions SET trackNameWS = ? WHERE trackNameWS = ?";
            try (PreparedStatement ps = conn.prepareStatement(sqlUpdateGrid)) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_grid_positions: " +
                                    updated +
                                    " posições de grid atualizadas"
                            );
                    }
                }
            }

            // ========== STEP 8: Update fr_cameras ==========
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_cameras"
                );
            String sqlUpdateCameras =
                "UPDATE fr_cameras SET trackNameWS = ? WHERE trackNameWS = ?";
            try (
                PreparedStatement ps = conn.prepareStatement(sqlUpdateCameras)
            ) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_cameras: " +
                                    updated +
                                    " câmeras atualizadas"
                            );
                    }
                }
            }

            // ========== STEP 8.5: Update fr_track_finish_positions ==========
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_track_finish_positions"
                );
            String sqlUpdateFinishPos =
                "UPDATE fr_track_finish_positions SET trackNameWS = ? WHERE trackNameWS = ?";
            try (
                PreparedStatement ps = conn.prepareStatement(sqlUpdateFinishPos)
            ) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_track_finish_positions: " +
                                    updated +
                                    " posições atualizadas"
                            );
                    }
                }
            }

            // ========== STEP 9: Update fr_timetrial_duels ==========
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Atualizando tabela: fr_timetrial_duels"
                );
            String sqlUpdateDuels =
                "UPDATE fr_timetrial_duels SET trackNameWS = ? WHERE trackNameWS = ?";
            try (PreparedStatement ps = conn.prepareStatement(sqlUpdateDuels)) {
                for (Map.Entry<
                    String,
                    String
                > entry : trackNameMapping.entrySet()) {
                    ps.setString(1, entry.getValue());
                    ps.setString(2, entry.getKey());
                    int updated = ps.executeUpdate();
                    if (updated > 0) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[MIGRAÇÃO]   ✅ fr_timetrial_duels: " +
                                    updated +
                                    " duelos atualizados"
                            );
                    }
                }
            }

            // ========== STEP 10: Update fr_events (if trackNameWS column exists) ==========
            try {
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "[MIGRAÇÃO] Atualizando tabela: fr_events"
                    );
                String sqlUpdateEvents =
                    "UPDATE fr_events SET trackNameWS = ? WHERE trackNameWS = ?";
                try (
                    PreparedStatement ps = conn.prepareStatement(
                        sqlUpdateEvents
                    )
                ) {
                    for (Map.Entry<
                        String,
                        String
                    > entry : trackNameMapping.entrySet()) {
                        ps.setString(1, entry.getValue());
                        ps.setString(2, entry.getKey());
                        int updated = ps.executeUpdate();
                        if (updated > 0) {
                            plugin
                                .getDebugManager()
                                .logDatabaseOperation(
                                    "[MIGRAÇÃO]   ✅ fr_events: " +
                                        updated +
                                        " eventos atualizados"
                                );
                        }
                    }
                }
            } catch (SQLException e) {
                // Column trackNameWS may not exist in fr_events
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "[MIGRAÇÃO]   ⚠️ fr_events: tabela não tem trackNameWS (OK)"
                    );
            }

            // ========== STEPS 11-16: tabelas extra que também referenciam a pista ==========
            normalizeTrackColumn(conn, "fr_track_medals", "trackNameWS", trackNameMapping, "fr_track_medals");
            normalizeTrackColumn(conn, "fr_player_medals", "trackNameWS", trackNameMapping, "fr_player_medals");
            normalizeTrackColumn(conn, "fr_qualigrid_positions", "trackNameWS", trackNameMapping, "fr_qualigrid_positions");
            normalizeTrackColumn(conn, "fr_pit_lanes", "trackNameWS", trackNameMapping, "fr_pit_lanes");
            normalizeTrackColumn(conn, "fr_gimmicks", "trackNameWS", trackNameMapping, "fr_gimmicks");
            normalizeTrackColumn(conn, "fr_timetrial_duels_checkpoint_times", "trackNameWS", trackNameMapping, "fr_timetrial_duels_checkpoint_times");

            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "========================================"
                );
            plugin
                .getDebugManager()
                .logDatabaseOperation("[MIGRAÇÃO] ✅ CONCLUÍDA COM SUCESSO!");
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Total de pistas normalizadas: " +
                        trackNameMapping.size()
                );
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] Todas as tabelas foram atualizadas!"
                );
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "========================================"
                );
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRAÇÃO] ❌ ERRO CRÍTICO: " + e.getMessage()
                );
            handleSqlError(e);
        }
    }

    /**
     * Normaliza uma coluna de pista ({@code trackNameWS}) numa tabela durante a
     * migração de arranque. Ignora tabelas inexistentes.
     */
    private int normalizeTrackColumn(
            Connection conn,
            String table,
            String column,
            Map<String, String> mapping,
            String label) {
        int total = 0;
        String sql =
            "UPDATE " + table + " SET " + column + " = ? WHERE LOWER(" + column + ") = LOWER(?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (Map.Entry<String, String> entry : mapping.entrySet()) {
                ps.setString(1, entry.getValue());
                ps.setString(2, entry.getKey());
                total += ps.executeUpdate();
            }
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation(
                "[MIGRAÇÃO]   ⚠️ " + label + ": " + e.getMessage()
            );
            return 0;
        }
        if (total > 0) {
            plugin.getDebugManager().logDatabaseOperation(
                "[MIGRAÇÃO]   ✅ " + label + ": " + total + " registos atualizados"
            );
        }
        return total;
    }

    /**
     * Busca o nome da pista vinculada a um Duelo específico
     */
    public String getTrackNameFromDuelId(int duelId) {
        String sql = "SELECT trackNameWS FROM fr_timetrial_duels WHERE id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, duelId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("trackNameWS");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[DB] Erro ao buscar track do duelo " +
                        duelId +
                        ": " +
                        e.getMessage()
                );
        }
        return null;
    }

    /**
     * Renomeia uma pista em TODAS as tabelas do banco de dados (comparação
     * case-insensitive, já que o trackNameWS é sempre guardado em minúsculas).
     * Atualiza fr_tracks, fr_player_times, fr_checkpoint, fr_checkpoint_times,
     * fr_boatutils, fr_grid_positions, fr_cameras, fr_track_finish_positions,
     * fr_timetrial_duels, fr_events, fr_regions, fr_drs, fr_pit_stops,
     * fr_holograms, fr_laps, fr_track_medals, fr_player_medals,
     * fr_qualigrid_positions, fr_pit_lanes, fr_gimmicks e
     * fr_timetrial_duels_checkpoint_times.
     *
     * <p>Ficheiros em disco (ghosts, medalhas, gimmicks, linhas de IA), configs,
     * hologramas e caches são tratados por
     * {@code TrackEditorCommand#renameExternalReferences}.
     *
     * @param oldName Nome antigo da pista (trackName original com espaços)
     * @param newName Novo nome da pista (trackName original com espaços)
     * @return true se a renomeação foi bem-sucedida
     */
    public synchronized boolean renameTrack(String oldName, String newName) {
        if (oldName == null || newName == null || oldName.equals(newName)) return false;

        // trackNameWS is always stored lowercased (see createTrack), so normalise
        // the new value the same way and match case-insensitively everywhere.
        String oldNameWS = oldName.replaceAll("\\s+", "");
        String newNameWS = newName.replaceAll("\\s+", "").toLowerCase();

        plugin.getDebugManager().logDatabaseOperation(
                "[RENAME] Renomeando pista '" + oldName + "' -> '" + newName + "'");

        Connection conn = null;
        try {
            conn = getOrConnect();
            conn.setAutoCommit(false);

            int totalUpdated = 0;

            // 0. Desduplica as variantes de caixa do trackNameWS desta pista.
            // As PRIMARY KEY que incluem trackNameWS comparam TEXT de forma case-sensitive,
            // mas o trackNameWS nem sempre é gravado em minúsculas (createTrack grava em
            // minúsculas, saveCheckpointTimes gravava como vinha do jogador). Assim
            // "PoraoDoGaber" e "poraodogaber" coexistiam em linhas distintas, que colidiam
            // assim que os UPDATEs abaixo normalizavam ambas para minúsculas.
            dedupeTrackCaseVariants(conn, oldNameWS);

            // 1. fr_tracks
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_tracks SET trackName = ?, trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newName);
                ps.setString(2, newNameWS);
                ps.setString(3, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) {
                    plugin.getDebugManager().logDatabaseOperation("  ✅ fr_tracks: " + r + " registo(s)");
                    totalUpdated += r;
                }
            }

            // 2. fr_player_times
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_player_times SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_player_times: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 3. fr_checkpoint
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_checkpoint SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_checkpoint: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 4. fr_checkpoint_times
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_checkpoint_times SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_checkpoint_times: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 5. fr_boatutils
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_boatutils SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_boatutils: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 6. fr_grid_positions
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_grid_positions SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_grid_positions: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 7. fr_cameras
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_cameras SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_cameras: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 8. fr_track_finish_positions
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_track_finish_positions SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_track_finish_positions: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 9. fr_timetrial_duels
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_timetrial_duels SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_timetrial_duels: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 10. fr_events
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_events SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_events: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                // fr_events may not have trackNameWS column in older schemas
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_events: coluna trackNameWS não encontrada");
            }

            // 11. fr_regions
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_regions SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_regions: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 12. fr_drs
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_drs SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_drs: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 13. fr_pit_stops
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_pit_stops SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_pit_stops: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 14. fr_holograms
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_holograms SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_holograms: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                // fr_holograms may not exist
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_holograms: tabela não encontrada");
            }

            // 15. fr_laps
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_laps SET tracknameWS = ? WHERE LOWER(tracknameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_laps: " + r + " registo(s)");
                totalUpdated += r;
            }

            // 16. fr_track_medals (metas de medalha da pista)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_track_medals SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_track_medals: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_track_medals: tabela não encontrada");
            }

            // 17. fr_player_medals (medalhas conquistadas pelos jogadores)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_player_medals SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_player_medals: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_player_medals: tabela não encontrada");
            }

            // 18. fr_qualigrid_positions (grid de qualificação)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_qualigrid_positions SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_qualigrid_positions: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_qualigrid_positions: tabela não encontrada");
            }

            // 19. fr_pit_lanes (faixas de pit lane)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_pit_lanes SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_pit_lanes: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_pit_lanes: tabela não encontrada");
            }

            // 20. fr_gimmicks (definições de gimmick gravadas na DB)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_gimmicks SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_gimmicks: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_gimmicks: tabela não encontrada");
            }

            // 21. fr_timetrial_duels_checkpoint_times (checkpoints de duelo)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE fr_timetrial_duels_checkpoint_times SET trackNameWS = ? WHERE LOWER(trackNameWS) = LOWER(?)")) {
                ps.setString(1, newNameWS);
                ps.setString(2, oldNameWS);
                int r = ps.executeUpdate();
                if (r > 0) plugin.getDebugManager().logDatabaseOperation("  ✅ fr_timetrial_duels_checkpoint_times: " + r + " registo(s)");
                totalUpdated += r;
            } catch (SQLException e) {
                plugin.getDebugManager().logDatabaseOperation("  ⚠️ fr_timetrial_duels_checkpoint_times: tabela não encontrada");
            }

            conn.commit();

            plugin.getDebugManager().logDatabaseOperation(
                    "[RENAME] ✅ Renomeação concluída! Total de registos atualizados: " + totalUpdated);

            // Os ficheiros em disco (ghosts, medalhas, gimmicks, linhas de IA), os
            // ficheiros de config, os hologramas e as caches em memória são tratados
            // pelo TrackEditorCommand.renameExternalReferences. Aqui só mexemos no banco.
            return true;

        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation(
                    "[RENAME] ❌ Erro: " + e.getMessage());
            if (conn != null) {
                try {
                    conn.rollback();
                    plugin.getDebugManager().logDatabaseOperation("[RENAME] ↻ Transaction rolled back.");
                } catch (SQLException rollbackEx) {
                    plugin.getDebugManager().logDatabaseOperation(
                            "[RENAME] ❌ Rollback failed: " + rollbackEx.getMessage());
                }
            }
            handleSqlError(e);
            return false;
        } finally {
            if (conn != null) {
                try {
                    conn.setAutoCommit(true);
                } catch (SQLException ignored) {}
            }
        }
    }

    /**
     * Colapsa as variantes de caixa do trackNameWS de uma pista numa só, antes de o
     * renomeTrack normalizar o nome para minúsculas em todas as tabelas.
     *
     * <p>As PRIMARY KEY e UNIQUE que incluem {@code trackNameWS} comparam TEXT de forma
     * case-sensitive, enquanto o resto do plugin trata o nome de forma case-insensitive.
     * Guardar "PoraoDoGaber" e "poraodogaber" em linhas distintas é legal no SQLite, mas
     * as duas colidem assim que o mesmo UPDATE as normaliza para minúsculas.
     *
     * <p>A ordem importa: primeiro são apagadas as linhas duplicadas (um DELETE nunca
     * viola a própria constraint), só depois o trackNameWS é posto em minúsculas. Entre
     * as duplicatas sobrevive a que tem o nome ainda por normalizar, por ser a que
     * corresponde à pista tal como foi configurada; havendo várias, a mais antiga. Uma
     * falha por tabela é ignorada para não abortar a renomeação.
     */
    private void dedupeTrackCaseVariants(Connection conn, String trackNameWS) {
        if (trackNameWS == null || trackNameWS.isBlank()) return;

        // Tabelas onde o trackNameWS é a única chave.
        String[] singleKeyTables = {
            "fr_boatutils", "fr_pit_stops", "fr_holograms"
        };
        // Tabelas com chave composta, mapeadas às restantes colunas da constraint.
        String[][] compositeKeyTables = {
            {"fr_checkpoint_times", "player_uuid, checkpointId"},
            {"fr_timetrial_duels_checkpoint_times", "player_uuid, checkpointId"},
            {"fr_track_finish_positions", "position"},
            {"fr_track_medals", "medal"},
            {"fr_player_medals", "player_uuid, medal"},
            {"fr_pit_lanes", "pitId"},
            {"fr_grid_positions", "id, positionIndex"},
            {"fr_qualigrid_positions", "id, positionIndex"},
            {"fr_gimmicks", "name"},
        };

        for (String table : singleKeyTables) {
            dedupeAndNormaliseTable(conn, table, new String[0], trackNameWS);
        }
        for (String[] spec : compositeKeyTables) {
            dedupeAndNormaliseTable(conn, spec[0], spec[1].split(","), trackNameWS);
        }
    }

    /**
     * Apaga de {@code table} as linhas duplicadas que só diferem na caixa do
     * trackNameWS e depois normaliza o nome da pista para minúsculas.
     *
     * @param otherKeyColumns restantes colunas da constraint; vazio quando a chave é
     *                        apenas o trackNameWS
     */
    private void dedupeAndNormaliseTable(
            Connection conn, String table, String[] otherKeyColumns, String trackNameWS) {
        StringBuilder sameKey = new StringBuilder();
        for (String column : otherKeyColumns) {
            sameKey.append(" AND t2.").append(column.trim()).append(" IS t.").append(column.trim());
        }

        // Para cada linha, remove-a se não for a que sobrevive dentro do seu próprio
        // grupo: o nome por normalizar tem prioridade, depois a linha mais antiga.
        String deleteSql =
            "DELETE FROM " + table + " AS t "
            + "WHERE LOWER(t.trackNameWS) = LOWER(?) AND t.rowid NOT IN ("
            + "  SELECT t2.rowid FROM " + table + " AS t2 "
            + "  WHERE LOWER(t2.trackNameWS) = LOWER(?)" + sameKey + " "
            + "  ORDER BY (t2.trackNameWS <> LOWER(t2.trackNameWS)) DESC, t2.rowid ASC LIMIT 1)";
        try (PreparedStatement ps = conn.prepareStatement(deleteSql)) {
            ps.setString(1, trackNameWS);
            ps.setString(2, trackNameWS);
            logRenameFix(table, "duplicata(s) removida(s)", ps.executeUpdate());
        } catch (SQLException e) {
            logRenameSkip(table, e);
            return;
        }

        // Já não há duplicados, por isso normalizar é seguro.
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE " + table + " SET trackNameWS = LOWER(trackNameWS) WHERE LOWER(trackNameWS) = LOWER(?)")) {
            ps.setString(1, trackNameWS);
            logRenameFix(table, "variante(s) normalizada(s)", ps.executeUpdate());
        } catch (SQLException e) {
            logRenameSkip(table, e);
        }
    }

    private void logRenameFix(String table, String what, int affected) {
        if (affected > 0) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("  🔧 " + table + ": " + affected + " " + what);
        }
    }

    private void logRenameSkip(String table, SQLException e) {
        plugin
            .getDebugManager()
            .logDatabaseOperation("  ⚠️ " + table + ": " + e.getMessage());
    }

    /**
     * Busca o idioma do jogador diretamente do banco de dados.
     * @param uuid UUID do jogador.
     * @return Código da língua ou o padrão definido na config.
     */
    public synchronized String getPlayerLanguage(UUID uuid) {
        if (languageCache.containsKey(uuid)) {
            return languageCache.get(uuid);
        }

        String sql = "SELECT lang FROM fr_players WHERE uuid = ?";
        String lang = "en_US";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String dbLang = rs.getString("lang");
                        if (dbLang != null && !dbLang.isEmpty()) {
                            lang = dbLang;
                        }
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }

        languageCache.put(uuid, lang);
        return lang;
    }

    public synchronized void setPlayerLanguage(UUID uuid, String lang) {
        String sql = "UPDATE fr_players SET lang = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, lang);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
                languageCache.put(uuid, lang);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized String getPlayerColor1(UUID uuid) {
        return playerColor1Cache.computeIfAbsent(uuid, id -> {
            String sql = "SELECT color1 FROM fr_players WHERE uuid = ?";
            try {
                Connection conn = getOrConnect();
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, id.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String color = rs.getString("color1");
                            return (color != null && !color.isEmpty())
                                ? color
                                : "#7bf200";
                        }
                    }
                }
            } catch (SQLException e) {
                handleSqlError(e);
            }
            return "#7bf200";
        });
    }

    public synchronized void setPlayerColor1(UUID uuid, String hex) {
        String sql = "UPDATE fr_players SET color1 = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, hex);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
                playerColor1Cache.put(uuid, hex);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized String getPlayerColor2(UUID uuid) {
        return playerColor2Cache.computeIfAbsent(uuid, id -> {
            String sql = "SELECT color2 FROM fr_players WHERE uuid = ?";
            try {
                Connection conn = getOrConnect();
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, id.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String color = rs.getString("color2");
                            return (color != null && !color.isEmpty())
                                ? color
                                : "#FFFFFF";
                        }
                    }
                }
            } catch (SQLException e) {
                handleSqlError(e);
            }
            return "#FFFFFF";
        });
    }

    public synchronized void migrateNullPlayerColors() {
        String sql =
            "UPDATE fr_players SET color1 = '#7bf200' WHERE color1 IS NULL OR color1 = ''";
        String sql2 =
            "UPDATE fr_players SET color2 = '#FFFFFF' WHERE color2 IS NULL OR color2 = ''";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps1 = conn.prepareStatement(sql)) {
                int updated1 = ps1.executeUpdate();
                if (updated1 > 0) {
                    plugin
                        .getDebugManager()
                        .logDatabaseOperation(
                            "[MIGRATION] Set default color1 for " +
                                updated1 +
                                " players"
                        );
                }
            }
            try (PreparedStatement ps2 = conn.prepareStatement(sql2)) {
                int updated2 = ps2.executeUpdate();
                if (updated2 > 0) {
                    plugin
                        .getDebugManager()
                        .logDatabaseOperation(
                            "[MIGRATION] Set default color2 for " +
                                updated2 +
                                " players"
                        );
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[MIGRATION] Color migration failed: " + e.getMessage()
                );
        }
    }

    public synchronized void setPlayerColor2(UUID uuid, String hex) {
        String sql = "UPDATE fr_players SET color2 = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, hex);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
                playerColor2Cache.put(uuid, hex);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    /* =======================================================
           MÉTODOS DE DUELOS, BOAT TYPE E PLACAR
======================================================= */

    public synchronized void setPlayerBoatType(UUID uuid, int boatId) {
        String sqlInsert =
            "INSERT INTO fr_players (uuid, displayName, baseBoat) VALUES (?, ?, ?) " +
            "ON CONFLICT(uuid) DO UPDATE SET baseBoat = excluded.baseBoat";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sqlInsert)) {
                ps.setString(1, uuid.toString());
                String name =
                    Bukkit.getPlayer(uuid) != null
                        ? Bukkit.getPlayer(uuid).getName()
                        : "Unknown";
                ps.setString(2, name);
                ps.setInt(3, boatId);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized Map<UUID, Long> getBestTimesForDuel(int duelId) {
        Map<UUID, Long> times = new HashMap<>();
        String sql =
            "SELECT playerName as player_uuid, MIN(time) as best_time FROM fr_timetrial_dueltimes WHERE duel_id = ? GROUP BY playerName";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setInt(1, duelId);
                try (ResultSet rs = pstmt.executeQuery()) {
                    while (rs.next()) {
                        times.put(
                            UUID.fromString(rs.getString("player_uuid")),
                            rs.getLong("best_time")
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return times;
    }

    public int getplayerpositiononduel(int duelId, Player player) {
        // Note: getBestTimesForDuel is already synchronized, no extra lock needed here
        Map<UUID, Long> duelTimes = getBestTimesForDuel(duelId);
        if (duelTimes == null || duelTimes.isEmpty()) return 1;

        Long playerTime = duelTimes.get(player.getUniqueId());
        if (playerTime == null || playerTime == 0) return duelTimes.size();

        int position = 1;
        for (long time : duelTimes.values()) {
            if (time > 0 && time < playerTime) position++;
        }
        return position;
    }

    public synchronized boolean playerExists(UUID uuid) {
        // Initial debug

        String sql = "SELECT 1 FROM fr_players WHERE uuid = ?";

        try {
            Connection conn = getOrConnect();

            // Connection debug
            if (conn == null || conn.isClosed()) {
                return false;
            }

            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());

                try (ResultSet rs = ps.executeQuery()) {
                    boolean exists = rs.next();
                    return exists;
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return false;
    }

    /**
     * Define o heat selecionado por um jogador.
     * @param uuid UUID do jogador.
     * @param heatId ID do heat (null para deselecionar).
     */
    public synchronized void setSelectedHeat(UUID uuid, Integer heatId) {
        String sql = "UPDATE fr_players SET selectedHeat = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (heatId == null) {
                    ps.setNull(1, Types.INTEGER);
                } else {
                    ps.setInt(1, heatId);
                }
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            handleSqlError(e);
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao definir heat selecionado para " +
                        uuid +
                        ": " +
                        e.getMessage()
                );
        }
    }

    /**
     * Retorna o ID do heat selecionado pelo jogador.
     * @param uuid UUID do jogador.
     * @return Optional com o ID do heat, ou vazio se nenhum selecionado.
     */
    public synchronized Optional<Integer> getPlayerSelectedHeat(UUID uuid) {
        String sql = "SELECT selectedHeat FROM fr_players WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int id = rs.getInt("selectedHeat");
                        if (!rs.wasNull()) {
                            return Optional.of(id);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return Optional.empty();
    }

    public synchronized int getPlayerBoatType(UUID playerUUID) {
        String sql = "SELECT baseBoat FROM fr_players WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUUID.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getInt("baseBoat");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return 1; // Oak Boat default
    }

    public boolean getTimeTrialScoreboard(UUID playerUUID) {
        if (playerUUID == null) return true;
        if (ttScoreboardCache.containsKey(playerUUID)) {
            return ttScoreboardCache.get(playerUUID);
        }

        synchronized (this) {
            // Double check
            if (ttScoreboardCache.containsKey(playerUUID)) {
                return ttScoreboardCache.get(playerUUID);
            }

            String sql =
                "SELECT timetrialScoreboard FROM fr_players WHERE uuid = ?";
            try {
                Connection conn = getOrConnect();
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, playerUUID.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            boolean value =
                                rs.getInt("timetrialScoreboard") == 1;
                            ttScoreboardCache.put(playerUUID, value);
                            return value;
                        }
                    }
                }
            } catch (SQLException e) {
                handleSqlError(e);
            }
        }
        return true; // Enabled by default
    }

    /* =======================================================
           MÉTODOS DE JOGADORES E CHECKPOINTS
======================================================= */

    public synchronized boolean setTimeTrialScoreboard(
        UUID playerUUID,
        boolean value
    ) {
        String sql =
            "UPDATE fr_players SET timetrialScoreboard = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, value ? 1 : 0);
                ps.setString(2, playerUUID.toString());
                boolean success = ps.executeUpdate() > 0;
                if (success) {
                    ttScoreboardCache.put(playerUUID, value);
                }
                return success;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean insertPlayer(UUID uuid, String displayName) {
        String sql = """
            INSERT INTO fr_players (
                uuid, displayName, color1, color2, baseBoat, timetrial, timetrialScoreboard,
                announceCheckpoint, announceLap, compactScoreboard, music,
                animation, horn, hat, boots, lastKnownTrackz, lonelyMode
            ) VALUES (?, ?, '#7bf200', '#FFFFFF', 1, 1, 1, 1, 1, 0, 1, 1, 1, 1, 1, NULL, 0)
            ON CONFLICT(uuid) DO UPDATE SET displayName = excluded.displayName
            """;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, displayName);
                ps.executeUpdate();
                return true;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Busca o UUID de um jogador pelo nome (case-insensitive)
     * Útil para comandos que aceitam jogadores offline
     * @param playerName Nome do jogador
     * @return UUID do jogador ou null se não encontrado
     */
    public synchronized UUID getPlayerUUIDByName(String playerName) {
        String sql =
            "SELECT uuid FROM fr_players WHERE LOWER(displayName) = LOWER(?) LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerName);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String uuidString = rs.getString("uuid");
                        return UUID.fromString(uuidString);
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized List<Integer> getCheckpointIds(String trackNameWS) {
        List<Integer> ids = new ArrayList<>();
        String sql =
            "SELECT checkpointId FROM fr_checkpoint WHERE LOWER(trackNameWS) = LOWER(?) ORDER BY checkpointId ASC";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, trackNameWS);
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) ids.add(rs.getInt("checkpointId"));
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return ids;
    }

    public synchronized boolean getTimeTrialEnabled(UUID playerUUID) {
        if (ttEnabledCache.containsKey(playerUUID)) {
            return ttEnabledCache.get(playerUUID);
        }

        String sql = "SELECT timetrial FROM fr_players WHERE uuid = ?";
        boolean enabled = true; // default

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUUID.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        enabled = rs.getInt("timetrial") == 1;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }

        ttEnabledCache.put(playerUUID, enabled);
        return enabled;
    }

    /**
     * Desliga o time trial de um jogador temporariamente (duelo, practice de
     * corrida) guardando o valor anterior, para que restoreTimeTrialFlag()
     * devolva a preferência real dele em vez de deixar o flag persistido em 0.
     * Chamar de novo enquanto já está suspenso não sobrescreve o valor salvo.
     */
    public synchronized void suspendTimeTrialFlag(UUID playerUUID) {
        if (this.suspendedTimeTrialFlag.containsKey(playerUUID)) {
            return;
        }
        this.suspendedTimeTrialFlag.put(playerUUID, this.getTimeTrialEnabled(playerUUID));
        this.setTimeTrialEnabled(playerUUID, false);
    }

    /**
     * Devolve o flag de time trial ao valor que o jogador tinha antes de
     * suspendTimeTrialFlag(). Não faz nada se o jogador não estiver suspenso.
     */
    public synchronized void restoreTimeTrialFlag(UUID playerUUID) {
        Boolean previous = this.suspendedTimeTrialFlag.remove(playerUUID);
        if (previous == null) {
            return;
        }
        this.setTimeTrialEnabled(playerUUID, previous);
    }

    public synchronized boolean isTimeTrialFlagSuspended(UUID playerUUID) {
        return this.suspendedTimeTrialFlag.containsKey(playerUUID);
    }

    public synchronized void setTimeTrialEnabled(
        UUID playerUUID,
        boolean enabled
    ) {
        String sql = "UPDATE fr_players SET timetrial = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, enabled ? 1 : 0);
                ps.setString(2, playerUUID.toString());
                ps.executeUpdate();
                ttEnabledCache.put(playerUUID, enabled);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized boolean getPlayerCompactMode(UUID uuid) {
        if (compactScoreboardCache.containsKey(uuid)) {
            return compactScoreboardCache.get(uuid);
        }

        String sql = "SELECT compactScoreboard FROM fr_players WHERE uuid = ?";
        boolean compact = false;

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        compact = rs.getInt("compactScoreboard") == 1;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }

        compactScoreboardCache.put(uuid, compact);
        return compact;
    }

    public synchronized void setPlayerCompactMode(UUID uuid, boolean compact) {
        String sql =
            "UPDATE fr_players SET compactScoreboard = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, compact ? 1 : 0);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
                compactScoreboardCache.put(uuid, compact);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized boolean getRaceProgressBar(UUID uuid) {
        if (uuid == null) return true;
        if (raceProgressBarCache.containsKey(uuid)) {
            return raceProgressBarCache.get(uuid);
        }

        String sql = "SELECT raceProgressBar FROM fr_players WHERE uuid = ?";
        boolean value = true;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        value = rs.getInt("raceProgressBar") == 1;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }

        raceProgressBarCache.put(uuid, value);
        return value;
    }

    public synchronized void setRaceProgressBar(UUID uuid, boolean value) {
        String sql =
            "UPDATE fr_players SET raceProgressBar = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, value ? 1 : 0);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
                raceProgressBarCache.put(uuid, value);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public List<RegionData> getCheckpoints(String trackNameWS) {
        if (trackNameWS == null) return new ArrayList<>();
        String cleanTrack = trackNameWS.toLowerCase();

        if (checkpointsCache.containsKey(cleanTrack)) {
            return new ArrayList<>(checkpointsCache.get(cleanTrack));
        }

        List<RegionData> checkpoints = new ArrayList<>();
        String sql =
            "SELECT checkpointId, worldName, shape, points, min_x, min_y, min_z, max_x, max_y, max_z " +
            "FROM fr_checkpoint WHERE LOWER(trackNameWS) = LOWER(?) ORDER BY checkpointId ASC";

        String trackNameDisplay = trackNameWS;
        TrackData td = getTrackData(trackNameWS);
        if (td != null) {
            trackNameDisplay = td.getTrackName();
        }

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, cleanTrack);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String worldName = rs.getString("worldName");
                        if (Bukkit.getWorld(worldName) == null) continue;

                        String shape = rs.getString("shape");
                        if (shape == null) shape = "AABB";
                        String points = rs.getString("points");

                        checkpoints.add(
                            new RegionData(
                                rs.getInt("checkpointId"),
                                trackNameDisplay,
                                trackNameWS,
                                "CHECKPOINT",
                                shape,
                                points,
                                rs.getDouble("min_x"),
                                rs.getDouble("min_y"),
                                rs.getDouble("min_z"),
                                rs.getDouble("max_x"),
                                rs.getDouble("max_y"),
                                rs.getDouble("max_z"),
                                worldName
                            )
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }

        checkpointsCache.put(cleanTrack, new ArrayList<>(checkpoints));
        return checkpoints;
    }

    public synchronized void clearCheckpointsCache(String trackNameWS) {
        if (trackNameWS == null) {
            checkpointsCache.clear();
            checkpointCountCache.clear();
        } else {
            String cleanTrack = trackNameWS.toLowerCase();
            checkpointsCache.remove(cleanTrack);
            checkpointCountCache.remove(cleanTrack);
        }
    }

    public int getCheckpointCount(String trackNameWS) {
        if (trackNameWS == null) return 0;
        String normalized = trackNameWS.toLowerCase();

        if (checkpointCountCache.containsKey(normalized)) {
            return checkpointCountCache.get(normalized);
        }

        synchronized (this) {
            // Double check
            if (checkpointCountCache.containsKey(normalized)) {
                return checkpointCountCache.get(normalized);
            }

            String sql =
                "SELECT COUNT(*) AS total FROM fr_checkpoint WHERE LOWER(trackNameWS) = LOWER(?)";
            try {
                Connection conn = getOrConnect();
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, trackNameWS);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            int count = rs.getInt("total");
                            checkpointCountCache.put(normalized, count);
                            return count;
                        }
                    }
                }
            } catch (SQLException e) {
                handleSqlError(e);
            }
        }
        return 0;
    }

    public void clearCheckpointCountCache(String trackNameWS) {
        if (trackNameWS == null) {
            checkpointCountCache.clear();
        } else {
            checkpointCountCache.remove(trackNameWS.toLowerCase());
        }
    }

    /**
     * Remove os caches por jogador (idioma, cores e preferências de scoreboard).
     * Chamado no quit para evitar que o mapa cresça indefinidamente conforme
     * jogadores únicos entram e saem do servidor.
     */
    public void clearPlayerCaches(UUID playerUUID) {
        if (playerUUID == null) return;
        languageCache.remove(playerUUID);
        playerColor1Cache.remove(playerUUID);
        playerColor2Cache.remove(playerUUID);
        ttScoreboardCache.remove(playerUUID);
        ttEnabledCache.remove(playerUUID);
        compactScoreboardCache.remove(playerUUID);
        raceProgressBarCache.remove(playerUUID);
    }

    public synchronized boolean addCheckpoint(
        int checkpointId,
        String trackNameWS,
        Player player
    ) {
        if (!WorldEditSelect.hasSelection(player)) return false;

        // Polygonal WorldEdit selection -> POLY checkpoint (points in XZ).
        WorldEditSelect.SelectionData sel = WorldEditSelect.getSelectionData(player);
        if (sel != null && "POLY".equals(sel.getShape()) && sel.getPoints() != null && sel.getPoints().size() >= 3) {
            String polyPoints = WorldEditSelect.getPointsString(sel.getPoints());
            return addCheckpointPoly(checkpointId, trackNameWS, player, polyPoints);
        }

        Location selMin = WorldEditSelect.getMin(player);
        Location selMax = WorldEditSelect.getMax(player);
        String world = selMin.getWorld().getName();

        double minX = Math.min(selMin.getX(), selMax.getX()),
            minY = Math.min(selMin.getY(), selMax.getY()),
            minZ = Math.min(selMin.getZ(), selMax.getZ());
        double maxX = Math.max(selMin.getX(), selMax.getX()),
            maxY = Math.max(selMin.getY(), selMax.getY()),
            maxZ = Math.max(selMin.getZ(), selMax.getZ());

        try {
            Connection conn = getOrConnect();
            conn.setAutoCommit(false); // Atomic: prevents skipped or duplicate IDs

            try {
                int finalId = checkpointId;
                if (finalId <= 0) {
                    try (
                        PreparedStatement ps = conn.prepareStatement(
                            "SELECT MAX(checkpointId) FROM fr_checkpoint WHERE LOWER(trackNameWS) = LOWER(?)"
                        )
                    ) {
                        ps.setString(1, trackNameWS);
                        try (ResultSet rs = ps.executeQuery()) {
                            finalId = rs.next() ? rs.getInt(1) + 1 : 1;
                        }
                    }
                }

                String sqlInsert =
                    "INSERT INTO fr_checkpoint (checkpointId, trackNameWS, worldName, min_x, min_y, min_z, max_x, max_y, max_z) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
                try (PreparedStatement ps = conn.prepareStatement(sqlInsert)) {
                    ps.setInt(1, finalId);
                    ps.setString(2, trackNameWS);
                    ps.setString(3, world);
                    ps.setDouble(4, minX);
                    ps.setDouble(5, minY);
                    ps.setDouble(6, minZ);
                    ps.setDouble(7, maxX);
                    ps.setDouble(8, maxY);
                    ps.setDouble(9, maxZ);
                    ps.executeUpdate();
                }

                conn.commit();
                clearCheckpointsCache(trackNameWS);
                clearCheckpointTimesForTrack(trackNameWS);
                return true;
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean addCheckpointPoly(
        int checkpointId,
        String trackNameWS,
        Player player,
        String points
    ) {
        if (!WorldEditSelect.hasSelection(player)) return false;

        Location selMin = WorldEditSelect.getMin(player);
        Location selMax = WorldEditSelect.getMax(player);
        String world = selMin.getWorld().getName();

        double minX = Math.min(selMin.getX(), selMax.getX());
        double minY = Math.min(selMin.getY(), selMax.getY());
        double minZ = Math.min(selMin.getZ(), selMax.getZ());
        double maxX = Math.max(selMin.getX(), selMax.getX());
        double maxY = Math.max(selMin.getY(), selMax.getY());
        double maxZ = Math.max(selMin.getZ(), selMax.getZ());

        try {
            Connection conn = getOrConnect();
            conn.setAutoCommit(false);

            try {
                int finalId = checkpointId;
                if (finalId <= 0) {
                    try (
                        PreparedStatement ps = conn.prepareStatement(
                            "SELECT MAX(checkpointId) FROM fr_checkpoint WHERE LOWER(trackNameWS) = LOWER(?)"
                        )
                    ) {
                        ps.setString(1, trackNameWS);
                        try (ResultSet rs = ps.executeQuery()) {
                            finalId = rs.next() ? rs.getInt(1) + 1 : 1;
                        }
                    }
                }

                String sqlInsert =
                    "INSERT INTO fr_checkpoint (checkpointId, trackNameWS, worldName, shape, points, min_x, min_y, min_z, max_x, max_y, max_z) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                try (PreparedStatement ps = conn.prepareStatement(sqlInsert)) {
                    ps.setInt(1, finalId);
                    ps.setString(2, trackNameWS);
                    ps.setString(3, world);
                    ps.setString(4, "POLY");
                    ps.setString(5, points);
                    ps.setDouble(6, minX);
                    ps.setDouble(7, minY);
                    ps.setDouble(8, minZ);
                    ps.setDouble(9, maxX);
                    ps.setDouble(10, maxY);
                    ps.setDouble(11, maxZ);
                    ps.executeUpdate();
                }

                conn.commit();
                clearCheckpointsCache(trackNameWS);
                clearCheckpointTimesForTrack(trackNameWS);
                return true;
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /* =======================================================
          MÉTODOS DE REGIÕES, CHECKPOINTS E CRIAÇÃO
     ======================================================= */

    public synchronized List<RegionData> getAllRegions() {
        List<RegionData> list = new ArrayList<>();
        String sql =
            "SELECT r.id, r.trackNameWS, r.regionType, r.regionShape, r.worldName, " +
            "r.min_x, r.min_y, r.min_z, r.max_x, r.max_y, r.max_z, r.points, " +
            "COALESCE(t.trackName, r.trackNameWS) as displayName " +
            "FROM fr_regions r " +
            "LEFT JOIN fr_tracks t ON LOWER(r.trackNameWS) = LOWER(t.trackNameWS)";
        try {
            Connection conn = getOrConnect();
            try (
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()
            ) {
                while (rs.next()) {
                    list.add(
                        new RegionData(
                            rs.getInt("id"),
                            rs.getString("displayName"),
                            rs.getString("trackNameWS"),
                            rs.getString("regionType"),
                            rs.getString("regionShape"),
                            rs.getString("points"),
                            rs.getDouble("min_x"),
                            rs.getDouble("min_y"),
                            rs.getDouble("min_z"),
                            rs.getDouble("max_x"),
                            rs.getDouble("max_y"),
                            rs.getDouble("max_z"),
                            rs.getString("worldName")
                        )
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return list;
    }

    public synchronized List<double[]> getItemBoxes(String trackName) {
        List<double[]> boxes = new ArrayList<>();
        String trackWS = trackName.replaceAll("\\s+", "");
        String sql = """
            SELECT id, min_x, min_y, min_z, max_x, max_y, max_z
            FROM fr_regions
            WHERE LOWER(trackNameWS) = LOWER(?) AND regionType = 'ITEMBOX'
            """;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        double x = (rs.getDouble("min_x") + rs.getDouble("max_x")) / 2.0;
                        double y = (rs.getDouble("min_y") + rs.getDouble("max_y")) / 2.0;
                        double z = (rs.getDouble("min_z") + rs.getDouble("max_z")) / 2.0;
                        double radius = Math.max(
                            Math.abs(rs.getDouble("max_x") - rs.getDouble("min_x")),
                            Math.abs(rs.getDouble("max_z") - rs.getDouble("min_z"))
                        ) / 2.0;
                        boxes.add(new double[]{x, y, z, radius, rs.getInt("id")});
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return boxes;
    }

    /**
     * Verifica se uma pista é um CIRCUITO FECHADO.
     * Retorna FALSE se for POINT-TO-POINT (Sprint, Parkour, etc), ou seja,
     * se START e END forem regiões distintas em locais diferentes.
     */
    public boolean isCircuit(String trackNameWS) {
        if (trackNameWS == null || trackNameWS.isEmpty()) return true;

        List<RegionData> trackRegions = getAllRegions()
            .stream()
            .filter(r -> r.getTrackNameWS().equalsIgnoreCase(trackNameWS))
            .toList();

        RegionData start = null;
        RegionData end = null;

        for (RegionData r : trackRegions) {
            if ("START".equalsIgnoreCase(r.getType())) {
                start = r;
            } else if ("END".equalsIgnoreCase(r.getType())) {
                end = r;
            }
        }

        // If there's no END, we assume it's a circuit (or incomplete, but we treat it as circuit for safety)
        if (end == null) return true;
        // If there's no START, same thing
        if (start == null) return true;

        // If START and END are the SAME region (same ID or technically overlapping), it's a circuit
        // But the convention is: if a separate END exists that is not the START, it's sprint.
        // In Heats.java, generally if the region is type START it counts as a lap.
        // If it's Sprint, the lap only closes at END.

        // Let's compare the distance between the centers
        double startX = (start.getMinX() + start.getMaxX()) / 2.0;
        double startZ = (start.getMinZ() + start.getMaxZ()) / 2.0;
        double endX = (end.getMinX() + end.getMaxX()) / 2.0;
        double endZ = (end.getMinZ() + end.getMaxZ()) / 2.0;

        double distSq = Math.pow(startX - endX, 2) + Math.pow(startZ - endZ, 2);

        // If the distance is significant (> 20 blocks), we consider Point-to-Point
        // 400 = 20^2
        return distSq < 400;
    }

    public synchronized boolean deleteRegionById(int regionId) {
        String trackOfRegion = getTrackNameWSForRegion(regionId);
        String sql = "DELETE FROM fr_regions WHERE id = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setInt(1, regionId);
                boolean deleted = stmt.executeUpdate() > 0;
                if (deleted && trackOfRegion != null) {
                    clearCheckpointTimesForTrack(trackOfRegion);
                }
                return deleted;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /** Resolves the track that owns a region so geometry changes can drop stale deltas. */
    private String getTrackNameWSForRegion(int regionId) {
        try (Connection conn = getOrConnect();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT trackNameWS FROM fr_regions WHERE id = ?"
             )) {
            ps.setInt(1, regionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("trackNameWS");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    /** Resolves the track that owns a checkpoint so geometry changes can drop stale deltas. */
    private String getTrackNameWSForCheckpoint(int checkpointRowId) {
        try (Connection conn = getOrConnect();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT trackNameWS FROM fr_checkpoint WHERE id = ?"
             )) {
            ps.setInt(1, checkpointRowId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("trackNameWS");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized boolean removeCheckpoint(
        String trackName,
        int checkpointId
    ) {
        String sql =
            "DELETE FROM fr_checkpoint WHERE LOWER(trackNameWS) = LOWER(?) AND checkpointId = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, trackName.replaceAll("\\s+", ""));
                stmt.setInt(2, checkpointId);
                boolean deleted = stmt.executeUpdate() > 0;
                if (deleted) {
                    clearCheckpointTimesForTrack(trackName);
                    clearCheckpointsCache(trackName.replaceAll("\\s+", ""));
                }
                return deleted;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean removeCheckpointById(int id) {
        String trackOfCheckpoint = getTrackNameWSForCheckpoint(id);
        String sql = "DELETE FROM fr_checkpoint WHERE id = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setInt(1, id);
                boolean deleted = stmt.executeUpdate() > 0;
                if (deleted && trackOfCheckpoint != null) {
                    clearCheckpointTimesForTrack(trackOfCheckpoint);
                    clearCheckpointsCache(trackOfCheckpoint);
                }
                return deleted;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean updateRegionBounds(
        int regionId,
        double minX,
        double minY,
        double minZ,
        double maxX,
        double maxY,
        double maxZ
    ) {
        String trackOfRegion = getTrackNameWSForRegion(regionId);
        String sql =
            "UPDATE fr_regions SET min_x=?, min_y=?, min_z=?, max_x=?, max_y=?, max_z=? WHERE id=?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setDouble(1, minX);
                stmt.setDouble(2, minY);
                stmt.setDouble(3, minZ);
                stmt.setDouble(4, maxX);
                stmt.setDouble(5, maxY);
                stmt.setDouble(6, maxZ);
                stmt.setInt(7, regionId);
                boolean updated = stmt.executeUpdate() > 0;
                if (updated && trackOfRegion != null) {
                    clearCheckpointTimesForTrack(trackOfRegion);
                }
                return updated;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean createTrack(
        String trackName,
        Location spawnLocation,
        String ownerName,
        String ownerUuid
    ) {
        String trackNameWS = trackName.replaceAll("\\s+", "").toLowerCase();
        String sqlTrack =
            "INSERT INTO fr_tracks (trackName, trackNameWS, uuid, creatorName, creatorUUID, " +
            "spawnPoint_x, spawnPoint_y, spawnPoint_z, spawnPoint_yaw, spawnPoint_pitch, worldName, open) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

        String sqlBoatUtils =
            "INSERT INTO fr_boatutils (trackNameWS, stepHeight, defaultSlipperiness, fallDamage, " +
            "waterElevation, airControl, jumpForce, gravity, yawAcceleration, forwardAcceleration, " +
            "backwardAcceleration, turningForwardAcceleration, allowAccelerationStacking, underwaterControl, " +
            "surfaceWaterControl, coyoteTime, waterJumping, swimForce, collisionMode, " +
            "airStepping, tenStepInterpolation, collisionResolution, walltapMultiplier, jumps, scale, " +
            "stepUpSlipperiness, fixDoubleWaterElevation, lateralSlipperiness, brakeSlipperiness, " +
            "multiStepping, maxSpeed, maxSpeedResistance, honeyCompatibility) " +
            "VALUES (?, 0.0, 0.6, 1, 0, 0, 0.0, -0.03999999910593033, 1.0, 0.04, 0.005, 0.005, 1, 0, 0, 0, 0, 0.0, 0, 0, 0, 5, " +
            "0.0, 1, 1.0, 1.0, 0, 1.0, 1.0, 0, -1.0, 0.0, 0) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET " +
            "stepHeight = excluded.stepHeight, " +
            "defaultSlipperiness = excluded.defaultSlipperiness, " +
            "fallDamage = excluded.fallDamage, " +
            "waterElevation = excluded.waterElevation, " +
            "airControl = excluded.airControl, " +
            "jumpForce = excluded.jumpForce, " +
            "gravity = excluded.gravity, " +
            "yawAcceleration = excluded.yawAcceleration, " +
            "forwardAcceleration = excluded.forwardAcceleration, " +
            "backwardAcceleration = excluded.backwardAcceleration, " +
            "turningForwardAcceleration = excluded.turningForwardAcceleration, " +
            "allowAccelerationStacking = excluded.allowAccelerationStacking, " +
            "underwaterControl = excluded.underwaterControl, " +
            "surfaceWaterControl = excluded.surfaceWaterControl, " +
            "coyoteTime = excluded.coyoteTime, " +
            "waterJumping = excluded.waterJumping, " +
            "swimForce = excluded.swimForce, " +
            "collisionMode = excluded.collisionMode, " +
            "airStepping = excluded.airStepping, " +
            "tenStepInterpolation = excluded.tenStepInterpolation, " +
            "collisionResolution = excluded.collisionResolution, " +
            "walltapMultiplier = excluded.walltapMultiplier, " +
            "jumps = excluded.jumps, " +
            "scale = excluded.scale, " +
            "stepUpSlipperiness = excluded.stepUpSlipperiness, " +
            "fixDoubleWaterElevation = excluded.fixDoubleWaterElevation, " +
            "lateralSlipperiness = excluded.lateralSlipperiness, " +
            "brakeSlipperiness = excluded.brakeSlipperiness, " +
            "multiStepping = excluded.multiStepping, " +
            "maxSpeed = excluded.maxSpeed, " +
            "maxSpeedResistance = excluded.maxSpeedResistance, " +
            "honeyCompatibility = excluded.honeyCompatibility";

        try {
            Connection conn = getOrConnect();
            conn.setAutoCommit(false); // Start transaction to ensure integrity

            try {
                try (PreparedStatement ps = conn.prepareStatement(sqlTrack)) {
                    ps.setString(1, trackName);
                    ps.setString(2, trackNameWS);
                    ps.setString(3, UUID.randomUUID().toString());
                    ps.setString(4, ownerName);
                    ps.setString(5, ownerUuid);
                    ps.setDouble(6, spawnLocation.getX());
                    ps.setDouble(7, spawnLocation.getY());
                    ps.setDouble(8, spawnLocation.getZ());
                    ps.setFloat(9, spawnLocation.getYaw());
                    ps.setFloat(10, spawnLocation.getPitch());
                    ps.setString(11, spawnLocation.getWorld().getName());
                    ps.setBoolean(12, false);
                    ps.executeUpdate();
                }

                try (
                    PreparedStatement ps2 = conn.prepareStatement(sqlBoatUtils)
                ) {
                    ps2.setString(1, trackNameWS);
                    ps2.executeUpdate();
                }

                conn.commit();
                return true;
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized Map<Integer, Double> getCheckpointTimes(
        UUID playerUUID,
        String trackName
    ) {
        Map<Integer, Double> checkpointTimes = new HashMap<>();
        // ✅ Remove only spaces, without toLowerCase
        String trackNameWS = trackName.replaceAll("\\s+", "");

        // ✅ CORRECT LOGIC: Fetch checkpoints from the fastest time THAT HAS saved checkpoints
        // Does not fetch absolute PB, because it may not have checkpoints (done before the system)
        // This ensures the delta always compares with a valid lap that has saved data
        String sql =
            "SELECT ct.checkpointId, ct.time " +
            "FROM fr_checkpoint_times ct " +
            "INNER JOIN fr_player_times pt ON ct.timetrial_id = pt.id " +
            "WHERE ct.player_uuid = ? AND LOWER(ct.trackNameWS) = LOWER(?) " +
            "AND pt.finished = TRUE " +
            "AND pt.id = (" +
            "    SELECT pt2.id FROM fr_player_times pt2 " +
            "    WHERE pt2.player_uuid = ? AND LOWER(pt2.trackNameWS) = LOWER(?) " +
            "    AND pt2.finished = TRUE " +
            "    AND EXISTS (" + // ✅ CRITICAL: Only considers times that HAVE checkpoints
            "        SELECT 1 FROM fr_checkpoint_times ct3 " +
            "        WHERE ct3.timetrial_id = pt2.id LIMIT 1" +
            "    ) " +
            "    ORDER BY pt2.bestTime ASC LIMIT 1" + // The fastest THAT HAS checkpoints
            ")";

        try {
            Connection conn = getOrConnect();

            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUUID.toString());
                ps.setString(2, trackNameWS);
                ps.setString(3, playerUUID.toString());
                ps.setString(4, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        checkpointTimes.put(
                            rs.getInt("checkpointId"),
                            rs.getDouble("time")
                        );
                    }
                }
            }

            // 🔍 DEBUG: Detailed log
            if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
                if (checkpointTimes.isEmpty()) {
                    // Checks if there is a PB WITHOUT checkpoints
                    String debugSql =
                        "SELECT bestTime FROM fr_player_times " +
                        "WHERE player_uuid = ? AND LOWER(trackNameWS) = LOWER(?) " +
                        "AND finished = TRUE ORDER BY bestTime ASC LIMIT 1";
                    try (
                        PreparedStatement psDebug = conn.prepareStatement(
                            debugSql
                        )
                    ) {
                        psDebug.setString(1, playerUUID.toString());
                        psDebug.setString(2, trackNameWS);
                        try (ResultSet rsDebug = psDebug.executeQuery()) {
                            if (rsDebug.next()) {
                                double pbTime = rsDebug.getDouble("bestTime");
                                plugin
                                    .getDebugManager()
                                    .logTimeTrialSystem(
                                        "§e[DB] PB de " +
                                            String.format("%.3f", pbTime) +
                                            "s existe mas SEM checkpoints - " +
                                            "delta só aparecerá após nova volta com checkpoints"
                                    );
                            } else {
                                plugin
                                    .getDebugManager()
                                    .logTimeTrialSystem(
                                        "§e[DB] Nenhum PB registrado - primeira volta"
                                    );
                            }
                        }
                    }
                } else {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "§a[DB] Carregados " +
                                checkpointTimes.size() +
                                " checkpoints para comparação"
                        );
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Erro ao buscar checkpoints: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return checkpointTimes;
    }

    /* =======================================================
          MÉTODOS DE DELEÇÃO, REGIÕES E CONSULTAS
======================================================= */

    public synchronized Location deleteTrack(String trackName) {
        Location hologramLocation = null;
        String trackNameWS = trackName.replaceAll("\\s+", "");

        // Organized deletion queries
        String selectHologramSql =
            "SELECT world, x, y, z FROM fr_holograms WHERE LOWER(trackNameWS) = LOWER(?)";
        String[] deleteSqls = {
            "DELETE FROM fr_heats WHERE roundId IN (SELECT id FROM fr_rounds WHERE eventId IN (SELECT id FROM fr_events WHERE LOWER(trackNameWS) = LOWER(?)))",
            "DELETE FROM fr_rounds WHERE eventId IN (SELECT id FROM fr_events WHERE LOWER(trackNameWS) = LOWER(?))",
            "DELETE FROM fr_regions WHERE LOWER(trackNameWS) = LOWER(?)",
            "DELETE FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?)",
            "DELETE FROM fr_checkpoint WHERE LOWER(trackNameWS) = LOWER(?)",
            "DELETE FROM fr_checkpoint_times WHERE LOWER(trackNameWS) = LOWER(?)",
            "DELETE FROM fr_holograms WHERE LOWER(trackNameWS) = LOWER(?)",
            "DELETE FROM fr_events WHERE LOWER(trackNameWS) = LOWER(?)",
            "DELETE FROM fr_boatutils WHERE LOWER(trackNameWS) = LOWER(?)",
            "DELETE FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?)",
        };

        try {
            Connection conn = getOrConnect();
            conn.setAutoCommit(false); // Start atomic transaction

            // 1. Fetch hologram before deleting
            try (
                PreparedStatement ps = conn.prepareStatement(selectHologramSql)
            ) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        World world = Bukkit.getWorld(rs.getString("world"));
                        if (world != null) {
                            hologramLocation = new Location(
                                world,
                                rs.getDouble("x"),
                                rs.getDouble("y"),
                                rs.getDouble("z")
                            );
                        }
                    }
                }
            }

            // 2. Execute cascade deletions
            for (String sql : deleteSqls) {
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, trackNameWS);
                    ps.executeUpdate();
                }
            }

            conn.commit();
            clearCheckpointsCache(trackNameWS); // Added
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Pista '" + trackName + "' deletada completamente."
                );
        } catch (SQLException e) {
            try {
                if (connection != null) connection.rollback();
            } catch (SQLException ex) {}
            handleSqlError(e);
        } finally {
            try {
                if (connection != null) connection.setAutoCommit(true);
            } catch (SQLException ex) {}
        }
        return hologramLocation;
    }

    public synchronized int saveRegion(
        String track,
        Location min,
        Location max,
        String type
    ) {
        return saveRegion(track, min, max, type, "AABB", null);
    }
    
    public synchronized int saveRegion(
        String track,
        Location min,
        Location max,
        String type,
        String shape,
        List<Location> points
    ) {
        if (
            track == null || min == null || max == null || type == null
        ) return -1;
        String trackWS = track.replace(" ", "").toLowerCase();
        String normalizedType = type.toUpperCase();
        String regionShape = shape != null ? shape.toUpperCase() : "AABB";
        String pointsStr = WorldEditSelect.getPointsString(points);

        double minX = Math.min(min.getX(), max.getX()),
            minY = Math.min(min.getY(), max.getY()),
            minZ = Math.min(min.getZ(), max.getZ());
        double maxX = Math.max(min.getX(), max.getX()),
            maxY = Math.max(min.getY(), max.getY()),
            maxZ = Math.max(min.getZ(), max.getZ());

        try {
            Connection conn = getOrConnect();
            // Remove previous of the same type (except RESET, which can have multiple)
            int deletedCount = 0;
            if (!normalizedType.equals("RESET")) {
                try (
                    PreparedStatement psDel = conn.prepareStatement(
                        "DELETE FROM fr_regions WHERE trackNameWS=? AND regionType=?"
                    )
                ) {
                    psDel.setString(1, trackWS);
                    psDel.setString(2, normalizedType);
                    deletedCount = psDel.executeUpdate();
                }
            }

            if (deletedCount > 0) {
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        String.format(
                            "§e[REGION] Deletadas %d região(ões) %s anterior(es) da pista '%s' (normalizado: '%s')",
                            deletedCount,
                            normalizedType,
                            track,
                            trackWS
                        )
                    );
            }

            String insertSql =
                "INSERT INTO fr_regions (trackNameWS, regionType, regionShape, worldName, min_x, min_y, min_z, max_x, max_y, max_z, points) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            try (
                PreparedStatement psIns = conn.prepareStatement(
                    insertSql,
                    Statement.RETURN_GENERATED_KEYS
                )
            ) {
                psIns.setString(1, trackWS);
                psIns.setString(2, normalizedType);
                psIns.setString(3, regionShape);
                psIns.setString(4, min.getWorld().getName());
                psIns.setDouble(5, minX);
                psIns.setDouble(6, minY);
                psIns.setDouble(7, minZ);
                psIns.setDouble(8, maxX);
                psIns.setDouble(9, maxY);
                psIns.setDouble(10, maxZ);
                psIns.setString(11, pointsStr);
                psIns.executeUpdate();
                try (ResultSet keys = psIns.getGeneratedKeys()) {
                    if (keys.next()) {
                        clearCheckpointTimesForTrack(trackWS);
                        return keys.getInt(1);
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return -1;
    }

    public synchronized List<Map<String, Object>> getAllTimesOnTrackByPlayer(
        String trackName,
        String playerName,
        int page
    ) {
        List<Map<String, Object>> results = new ArrayList<>();
        int limit = 15;
        int offset = (page - 1) * limit;

        String sql =
            "SELECT bestTime, checkpointsReached, finished, created_at FROM fr_player_times " +
            "WHERE LOWER(trackNameWS) = LOWER(?) AND player_name = ? ORDER BY finished DESC, " +
            "CASE WHEN finished = 0 THEN checkpointsReached END DESC, " +
            "CASE WHEN finished = 1 THEN bestTime END ASC, created_at ASC LIMIT ? OFFSET ?";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                ps.setString(2, playerName);
                ps.setInt(3, limit);
                ps.setInt(4, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    int pos = offset + 1;
                    while (rs.next()) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("pos", pos++);
                        entry.put("player", playerName);
                        entry.put("time", rs.getDouble("bestTime"));
                        entry.put(
                            "checkpoints",
                            rs.getInt("checkpointsReached")
                        );
                        entry.put("finished", rs.getBoolean("finished"));
                        entry.put("date", rs.getString("created_at"));
                        results.add(entry);
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return results;
    }

    /**
     * Normalized track names this player has ANY record on in fr_player_times:
     * a finished time, an incomplete run, or even a 0-checkpoint entry. Used by
     * /ttrn to only offer tracks the player has never touched.
     */
    public synchronized java.util.Set<String> getTracksPlayedByPlayer(UUID playerUUID) {
        java.util.Set<String> tracks = new java.util.HashSet<>();
        if (playerUUID == null) {
            return tracks;
        }
        String sql = "SELECT DISTINCT LOWER(trackNameWS) AS t FROM fr_player_times WHERE player_uuid = ?";
        try (PreparedStatement ps = getOrConnect().prepareStatement(sql)) {
            ps.setString(1, playerUUID.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String t = rs.getString("t");
                    if (t != null) {
                        tracks.add(t.replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT));
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return tracks;
    }

    public synchronized List<Map<String, Object>> getAllTimesOnTrack(
        String trackName,
        int page
    ) {
        List<Map<String, Object>> results = new ArrayList<>();
        int limit = 15;
        int offset = (page - 1) * limit;

        String sql =
            "SELECT ranked.player_name, ranked.bestTime, ranked.checkpointsReached, ranked.finished, ranked.created_at " +
            "FROM (SELECT t.*, ROW_NUMBER() OVER (PARTITION BY t.player_name ORDER BY t.finished DESC, " +
            "CASE WHEN t.finished = 0 THEN t.checkpointsReached END DESC, " +
            "CASE WHEN t.finished = 1 THEN t.bestTime END ASC) AS rn " +
            "FROM fr_player_times t WHERE LOWER(t.trackNameWS) = LOWER(?)) ranked WHERE ranked.rn = 1 " +
            "ORDER BY finished DESC, CASE WHEN finished = 0 THEN checkpointsReached END DESC, " +
            "CASE WHEN finished = 1 THEN bestTime END ASC LIMIT ? OFFSET ?";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                ps.setInt(2, limit);
                ps.setInt(3, offset);
                try (ResultSet rs = ps.executeQuery()) {
                    int pos = offset + 1;
                    while (rs.next()) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("pos", pos++);
                        entry.put("player", rs.getString("player_name"));
                        entry.put("time", rs.getDouble("bestTime"));
                        entry.put(
                            "checkpoints",
                            rs.getInt("checkpointsReached")
                        );
                        entry.put("finished", rs.getBoolean("finished"));
                        entry.put("created_at", rs.getTimestamp("created_at"));
                        results.add(entry);
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return results;
    }

    public synchronized List<String> getAllTracks() {
        List<String> tracks = new ArrayList<>();
        try {
            Connection conn = getOrConnect();
            // ✅ Fetch ORIGINAL trackName instead of trackNameWS
            try (
                PreparedStatement ps = conn.prepareStatement(
                    "SELECT trackName FROM fr_tracks"
                );
                ResultSet rs = ps.executeQuery()
            ) {
                while (rs.next()) tracks.add(rs.getString("trackName"));
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return tracks;
    }

    private void ensureTrackContributorsColumn(Connection conn) throws SQLException {
        try (
            PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(fr_tracks)");
            ResultSet rs = ps.executeQuery()
        ) {
            while (rs.next()) {
                if ("contributors".equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN contributors TEXT DEFAULT ''");
        }
    }

    private void ensureTrackTagsColumn(Connection conn) throws SQLException {
        try (
            PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(fr_tracks)");
            ResultSet rs = ps.executeQuery()
        ) {
            while (rs.next()) {
                if ("TAGS".equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN TAGS TEXT DEFAULT ''");
        }
    }

    public synchronized boolean setTrackTags(String trackName, List<String> tags) {
        String sql = "UPDATE fr_tracks SET TAGS = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            ensureTrackTagsColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, String.join("\n", tags));
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                boolean updated = ps.executeUpdate() > 0;
                if (updated && trackTagsCache != null) {
                    trackTagsCache.put(
                        trackName.replaceAll("\\s+", "").toLowerCase(),
                        new ArrayList<>(tags)
                    );
                }
                return updated;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized List<String> getTrackTags(String trackName) {
        // Parity with TimingSystem PR #207: read all tags once instead of one
        // query per track. Unknown keys trigger a single bulk refresh.
        String key = trackName.replaceAll("\\s+", "").toLowerCase();
        if (trackTagsCache == null || !trackTagsCache.containsKey(key)) {
            getAllTrackTags();
        }
        return new ArrayList<>(trackTagsCache.getOrDefault(key, Collections.emptyList()));
    }

    public synchronized Map<String, List<String>> getAllTrackTags() {
        Map<String, List<String>> trackTags = new LinkedHashMap<>();
        String sql = "SELECT trackNameWS, TAGS FROM fr_tracks";
        try {
            Connection conn = getOrConnect();
            ensureTrackTagsColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String storedTags = rs.getString("TAGS");
                    List<String> tags = new ArrayList<>();
                    if (storedTags != null && !storedTags.isBlank()) {
                        tags.addAll(Arrays.stream(storedTags.split("\\R"))
                            .map(String::trim)
                            .filter(tag -> !tag.isEmpty())
                            .toList());
                    }
                    trackTags.put(rs.getString("trackNameWS").toLowerCase(), tags);
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        trackTagsCache = new LinkedHashMap<>(trackTags);
        return trackTags;
    }

    public synchronized boolean addTrackTag(String trackName, String tag) {
        List<String> tags = getTrackTags(trackName);
        String normalizedTag = tag.trim();
        if (normalizedTag.isEmpty()) {
            return false;
        }
        for (String existingTag : tags) {
            if (existingTag.equalsIgnoreCase(normalizedTag)) {
                return false;
            }
        }
        tags.add(normalizedTag);
        return setTrackTags(trackName, tags);
    }

    public synchronized boolean removeTrackTag(String trackName, String tag) {
        List<String> tags = getTrackTags(trackName);
        String normalizedTag = tag.trim();
        boolean removed = tags.removeIf(existingTag -> existingTag.equalsIgnoreCase(normalizedTag));
        return removed && setTrackTags(trackName, tags);
    }

    public synchronized boolean resetTrackTags(String trackName) {
        return setTrackTags(trackName, Collections.emptyList());
    }

    public synchronized List<String> getTrackContributors(String trackName) {
        String sql = "SELECT contributors FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1";
        try {
            Connection conn = getOrConnect();
            ensureTrackContributorsColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return new ArrayList<>();
                    }
                    String stored = rs.getString("contributors");
                    if (stored == null || stored.isBlank()) {
                        return new ArrayList<>();
                    }
                    return new ArrayList<>(Arrays.stream(stored.split("\\R"))
                            .map(String::trim)
                            .filter(s -> !s.isEmpty())
                            .toList());
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return new ArrayList<>();
        }
    }

    public synchronized boolean setTrackContributors(String trackName, List<String> contributors) {
        String sql = "UPDATE fr_tracks SET contributors = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            ensureTrackContributorsColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, String.join("\n", contributors));
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean addTrackContributor(String trackName, String uuid) {
        List<String> contributors = getTrackContributors(trackName);
        String normalized = uuid.trim();
        if (normalized.isEmpty()) {
            return false;
        }
        for (String existing : contributors) {
            if (existing.equalsIgnoreCase(normalized)) {
                return false;
            }
        }
        contributors.add(normalized);
        return setTrackContributors(trackName, contributors);
    }

    public synchronized boolean removeTrackContributor(String trackName, String uuid) {
        List<String> contributors = getTrackContributors(trackName);
        String normalized = uuid.trim();
        boolean removed = contributors.removeIf(existing -> existing.equalsIgnoreCase(normalized));
        return removed && setTrackContributors(trackName, contributors);
    }

    public synchronized boolean resetTrackContributors(String trackName) {
        return setTrackContributors(trackName, Collections.emptyList());
    }

    private void ensureTrackMinVersionColumn(Connection conn) throws SQLException {
        try (
            PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(fr_tracks)");
            ResultSet rs = ps.executeQuery()
        ) {
            while (rs.next()) {
                if ("minVersion".equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN minVersion TEXT DEFAULT NULL");
        }
    }

    public synchronized boolean setTrackMinVersion(String trackName, String minVersion) {
        String sql = "UPDATE fr_tracks SET minVersion = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            ensureTrackMinVersionColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (minVersion == null) {
                    ps.setNull(1, java.sql.Types.VARCHAR);
                } else {
                    ps.setString(1, minVersion);
                }
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized String getTrackMinVersion(String trackName) {
        String sql = "SELECT minVersion FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1";
        try {
            Connection conn = getOrConnect();
            ensureTrackMinVersionColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getString("minVersion");
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    private void ensureTrackGridsPerRowColumn(Connection conn) throws SQLException {
        try (
            PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(fr_tracks)");
            ResultSet rs = ps.executeQuery()
        ) {
            while (rs.next()) {
                if ("gridsPerRow".equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN gridsPerRow INTEGER DEFAULT 0");
        }
    }

    public synchronized boolean setTrackGridsPerRow(String trackName, int gridsPerRow) {
        String sql = "UPDATE fr_tracks SET gridsPerRow = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            ensureTrackGridsPerRowColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, Math.max(0, gridsPerRow));
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized int getTrackGridsPerRow(String trackName) {
        String sql = "SELECT gridsPerRow FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1";
        try {
            Connection conn = getOrConnect();
            ensureTrackGridsPerRowColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt("gridsPerRow");
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return 0;
    }

    private void ensureTrackDifficultyColumn(Connection conn) throws SQLException {
        try (
            PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(fr_tracks)");
            ResultSet rs = ps.executeQuery()
        ) {
            while (rs.next()) {
                if ("DIFFICULTY".equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("ALTER TABLE fr_tracks ADD COLUMN DIFFICULTY TEXT DEFAULT ''");
        }
    }

    public synchronized boolean setTrackDifficulty(String trackName, String difficulty) {
        String sql = "UPDATE fr_tracks SET DIFFICULTY = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            ensureTrackDifficultyColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, difficulty.trim());
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized String getTrackDifficulty(String trackName) {
        String sql = "SELECT DIFFICULTY FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1";
        try {
            Connection conn = getOrConnect();
            ensureTrackDifficultyColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String difficulty = rs.getString("DIFFICULTY");
                        return difficulty == null ? "" : difficulty;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return "";
    }

    public synchronized Map<String, String> getAllTrackDifficulties() {
        Map<String, String> difficulties = new LinkedHashMap<>();
        String sql = "SELECT trackNameWS, DIFFICULTY FROM fr_tracks";
        try {
            Connection conn = getOrConnect();
            ensureTrackDifficultyColumn(conn);
            try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    difficulties.put(
                        rs.getString("trackNameWS").toLowerCase(),
                        rs.getString("DIFFICULTY")
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return difficulties;
    }

    public synchronized Map<String, TrackIconData> getAllTrackIconData() {
        Map<String, TrackIconData> iconData = new LinkedHashMap<>();
        String sql = "SELECT trackNameWS, icon_name, icon_amount, icon_meta FROM fr_tracks";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String trackKey = rs.getString("trackNameWS");
                    String iconName = rs.getString("icon_name");
                    int amount = rs.getInt("icon_amount");
                    String meta = rs.getString("icon_meta");
                    iconData.put(
                        trackKey.toLowerCase(),
                        new TrackIconData(iconName != null ? iconName : "PAPER", amount < 1 ? 1 : amount, meta)
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return iconData;
    }

    public synchronized Map<String, Integer> getAllTrackTimeCounts() {
        Map<String, Integer> timeCounts = new LinkedHashMap<>();
        String sql =
            "SELECT LOWER(trackNameWS) AS trackKey, COUNT(*) AS totalTimes " +
            "FROM fr_player_times GROUP BY LOWER(trackNameWS)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    timeCounts.put(rs.getString("trackKey"), rs.getInt("totalTimes"));
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return timeCounts;
    }

    /**
     * Verifica se uma pista existe no banco de dados (normalizado).
     * @param trackName Nome da pista (com ou sem espaços)
     * @return true se a pista existir
     */
    public synchronized boolean isTrackExists(String trackName) {
        if (trackName == null || trackName.isBlank()) return false;
        String sql =
            "SELECT 1 FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return false;
    }

    /**
     * Obtém o tempo recorde (menor tempo) de uma pista.
     * Usado para validar tempo limite mínimo em duelos.
     *
     * @param trackName Nome da pista
     * @return O menor tempo registrado na pista, ou null se não houver tempos
     */
    public synchronized Double getTrackRecord(String trackName) {
        String trackWS = trackName.replaceAll("\\s+", "");
        String sql =
            "SELECT MIN(bestTime) AS record FROM fr_player_times " +
            "WHERE LOWER(trackNameWS) = LOWER(?) AND finished = 1";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        double record = rs.getDouble("record");
                        // Returns null if there's no record (0.0 value from MIN in SQL when there's no data)
                        return record > 0 ? record : null;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Map<String, String> getTrackRankTimes(String trackName) {
        Map<String, String> ranks = new LinkedHashMap<>();
        String trackWS = trackName.replaceAll("\\s+", "");
        String sql = """
            SELECT player_name, bestTime
            FROM (
                SELECT player_name, bestTime, ROW_NUMBER() OVER (PARTITION BY player_uuid ORDER BY finished DESC, bestTime ASC) as rn
                FROM fr_player_times
                WHERE LOWER(trackNameWS) = LOWER(?) AND finished = TRUE
            ) t
            WHERE rn = 1
            ORDER BY bestTime ASC
            LIMIT 3
            """;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    String[] medals = { "gold", "silver", "bronze" };
                    int i = 0;
                    while (rs.next() && i < medals.length) {
                        ranks.put(medals[i++], String.valueOf(rs.getDouble("bestTime")));
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return ranks;
    }

    /* =======================================================
          TRACK MEDALS (fr_track_medals)
====================================================== */

    /**
     * Define o tempo de uma medalha de uma pista (upsert).
     *
     * @param trackNameWS nome da pista normalizado (sem espaços, lowercase recomendado)
     * @param medalType   tipo da medalha (saphira/netherite/diamond/gold/silver/bronze)
     * @param timeSeconds tempo em segundos
     * @return true se salvou com sucesso
     */
    public synchronized boolean setTrackMedalTime(String trackNameWS, String medalType, double timeSeconds) {
        String sql = "INSERT INTO fr_track_medals (trackNameWS, medal, time_seconds) VALUES (?, ?, ?) " +
                "ON CONFLICT(trackNameWS, medal) DO UPDATE SET time_seconds = excluded.time_seconds";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS.toLowerCase());
                ps.setString(2, medalType.toLowerCase());
                ps.setDouble(3, timeSeconds);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Busca todos os tempos de medalha de uma pista.
     *
     * @return mapa medalha -> tempo em segundos (vazio se não houver)
     */
    public synchronized Map<String, Double> getAllTrackMedalTimes(String trackNameWS) {
        Map<String, Double> times = new LinkedHashMap<>();
        String sql = "SELECT medal, time_seconds FROM fr_track_medals WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        times.put(rs.getString("medal"), rs.getDouble("time_seconds"));
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return times;
    }

    /* =======================================================
       PLAYER MEDALS (fr_player_medals)
    ====================================================== */

    /**
     * Verifica se um jogador já possui uma medalha específica em uma pista.
     *
     * @param uuid      UUID do jogador
     * @param trackNameWS pista normalizada
     * @param medalType tipo da medalha (saphira/netherite/diamond/gold/silver/bronze)
     * @return true se o jogador já tem a medalha
     */
    public synchronized boolean playerHasMedal(UUID uuid, String trackNameWS, String medalType) {
        String sql = "SELECT 1 FROM fr_player_medals WHERE player_uuid = ? AND LOWER(trackNameWS) = LOWER(?) AND LOWER(medal) = LOWER(?) LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, trackNameWS);
                ps.setString(3, medalType);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Concede uma medalha a um jogador (upsert).
     *
     * @param uuid      UUID do jogador
     * @param trackNameWS pista normalizada
     * @param medalType tipo da medalha
     * @param timeSeconds tempo que conquistou a medalha
     * @return true se salvou com sucesso
     */
    public synchronized boolean grantMedal(UUID uuid, String trackNameWS, String medalType, double timeSeconds) {
        String sql = "INSERT INTO fr_player_medals (player_uuid, trackNameWS, medal, time_seconds, achieved_at) " +
                "VALUES (?, ?, ?, ?, ?) " +
                "ON CONFLICT(player_uuid, trackNameWS, medal) DO UPDATE SET " +
                "time_seconds = excluded.time_seconds, " +
                "achieved_at = excluded.achieved_at";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, trackNameWS.toLowerCase());
                ps.setString(3, medalType.toLowerCase());
                ps.setDouble(4, timeSeconds);
                ps.setLong(5, System.currentTimeMillis());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Busca todas as medalhas de um jogador em uma pista.
     *
     * @param uuid      UUID do jogador
     * @param trackNameWS pista normalizada
     * @return mapa medalha -> tempo em segundos
     */
    public synchronized Map<String, Double> getPlayerMedals(UUID uuid, String trackNameWS) {
        Map<String, Double> medals = new LinkedHashMap<>();
        String sql = "SELECT medal, time_seconds FROM fr_player_medals WHERE player_uuid = ? AND LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        medals.put(rs.getString("medal"), rs.getDouble("time_seconds"));
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return medals;
    }

    /* =======================================================
       LEADERBOARD, GRIDS, CÃMERAS E CONFIGS
    ====================================================== */
    public synchronized List<PlayerTime> getLeaderboard(String trackName) {
        List<PlayerTime> leaderboard = new ArrayList<>();
        String trackWS = trackName.replaceAll("\\s+", "");

        try {
            int totalCheckpoints = getCheckpointCount(trackWS);

            // SQL Refactored to ensure correct ordering:
            // 1. Those who finished (finished = 1) come before those who did not finish (finished = 0).
            // 2. Among those who finished: Lowest time wins.
            // 3. Among those who did NOT finish: Most checkpoints wins.
            // 4. If tied on checkpoints: Lowest time wins.
            String sql = """
                SELECT player_uuid, player_name, bestTime, checkpointsReached, finished
                FROM (
                    SELECT *, ROW_NUMBER() OVER (
                        PARTITION BY player_uuid
                        ORDER BY
                            finished DESC,
                            CASE WHEN finished = 1 THEN bestTime ELSE 999999 END ASC,
                            checkpointsReached DESC,
                            bestTime ASC
                    ) as rn
                    FROM fr_player_times
                    WHERE LOWER(trackNameWS) = LOWER(?)
                ) t
                WHERE rn = 1
                ORDER BY
                    finished DESC,
                    CASE WHEN finished = 1 THEN bestTime ELSE 999999 END ASC,
                    checkpointsReached DESC,
                    bestTime ASC
                """;

            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String uuidString = rs.getString("player_uuid");
                        UUID playerUuid = (uuidString != null)
                            ? UUID.fromString(uuidString)
                            : null;

                        leaderboard.add(
                            new PlayerTime(
                                playerUuid,
                                rs.getString("player_name"),
                                rs.getDouble("bestTime"),
                                rs.getInt("checkpointsReached"),
                                totalCheckpoints,
                                rs.getBoolean("finished")
                            )
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return leaderboard;
    }

    public synchronized void setLonelyModePlayer(
        UUID uuid,
        boolean lonelyMode
    ) {
        String sql = "UPDATE fr_players SET lonelyMode = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setBoolean(1, lonelyMode);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized boolean getLonelyModePlayer(UUID uuid) {
        String sql = "SELECT lonelyMode FROM fr_players WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("lonelyMode");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return false;
    }

    public synchronized boolean setTrackIcon(
        String trackName,
        String iconName
    ) {
        return setTrackIcon(trackName, iconName, 1, null);
    }

    public synchronized boolean setTrackIcon(
        String trackName,
        String iconName,
        int amount,
        String iconMeta
    ) {
        String sql =
            "UPDATE fr_tracks SET icon_name = ?, icon_amount = ?, icon_meta = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, iconName);
                ps.setInt(2, Math.max(1, amount));
                if (iconMeta != null && !iconMeta.isEmpty()) {
                    ps.setString(3, iconMeta);
                } else {
                    ps.setNull(3, java.sql.Types.VARCHAR);
                }
                ps.setString(4, trackName.replaceAll("\\s+", ""));
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean setTrackSpawn(
        String trackName,
        Location location
    ) {
        if (trackName == null || location == null) return false;
        String sql =
            "UPDATE fr_tracks SET worldName = ?, spawnPoint_x = ?, spawnPoint_y = ?, spawnPoint_z = ?, " +
            "spawnPoint_yaw = ?, spawnPoint_pitch = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, location.getWorld().getName());
                ps.setDouble(2, location.getX());
                ps.setDouble(3, location.getY());
                ps.setDouble(4, location.getZ());
                ps.setFloat(5, location.getYaw());
                ps.setFloat(6, location.getPitch());
                ps.setString(7, trackName.replaceAll("\\s+", "").toLowerCase());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean addGridPosition(
        String trackName,
        int gridId,
        Location location
    ) {
        String sql =
            "INSERT INTO fr_grid_positions (id, trackNameWS, positionIndex, x, y, z, yaw, pitch, world) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(trackNameWS, positionIndex) DO UPDATE SET " +
            "x = excluded.x, y = excluded.y, z = excluded.z, yaw = excluded.yaw, pitch = excluded.pitch, world = excluded.world";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, gridId);
                ps.setString(2, trackName.replaceAll("\\s+", "").toLowerCase());
                ps.setInt(3, gridId);
                ps.setDouble(4, location.getX());
                ps.setDouble(5, location.getY());
                ps.setDouble(6, location.getZ());
                ps.setDouble(7, location.getYaw());
                ps.setDouble(8, location.getPitch());
                ps.setString(9, location.getWorld().getName());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean removeGridPosition(
        String trackName,
        int gridNumber
    ) {
        String sql =
            "DELETE FROM fr_grid_positions WHERE LOWER(trackNameWS) = LOWER(?) AND positionIndex = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                ps.setInt(2, gridNumber);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized List<GridPosition> getGridPositions(String trackName) {
        List<GridPosition> positions = new ArrayList<>();
        String sql =
            "SELECT positionIndex, x, y, z, yaw, pitch, world FROM fr_grid_positions WHERE LOWER(trackNameWS) = LOWER(?) ORDER BY positionIndex ASC";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String worldName = rs.getString("world");
                        World world = Bukkit.getWorld(worldName);
                        if (world == null) continue;

                        positions.add(
                            new GridPosition(
                                rs.getInt("positionIndex"),
                                rs.getDouble("x"),
                                rs.getDouble("y"),
                                rs.getDouble("z"),
                                rs.getDouble("yaw"),
                                rs.getDouble("pitch"),
                                worldName
                            )
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return positions;
    }

    public synchronized boolean clearGridPositions(String trackName) {
        String sql =
            "DELETE FROM fr_grid_positions WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                ps.executeUpdate();
                return true;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean addQualiGridPosition(
        String trackName,
        int id,
        Location location
    ) {
        String sql =
            "INSERT INTO fr_qualigrid_positions (id, trackNameWS, positionIndex, x, y, z, yaw, pitch, world) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(trackNameWS, positionIndex) DO UPDATE SET " +
            "x = excluded.x, y = excluded.y, z = excluded.z, yaw = excluded.yaw, pitch = excluded.pitch, world = excluded.world";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, id);
                ps.setString(2, trackName.replaceAll("\\s+", "").toLowerCase());
                ps.setInt(3, id);
                ps.setDouble(4, location.getX());
                ps.setDouble(5, location.getY());
                ps.setDouble(6, location.getZ());
                ps.setDouble(7, location.getYaw());
                ps.setDouble(8, location.getPitch());
                ps.setString(9, location.getWorld().getName());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean removeQualiGridPosition(
        String trackName,
        int id
    ) {
        String sql =
            "DELETE FROM fr_qualigrid_positions WHERE LOWER(trackNameWS) = LOWER(?) AND positionIndex = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                ps.setInt(2, id);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized List<GridPosition> getQualiGridPositions(String trackName) {
        List<GridPosition> positions = new ArrayList<>();
        String sql =
            "SELECT positionIndex, x, y, z, yaw, pitch, world FROM fr_qualigrid_positions WHERE LOWER(trackNameWS) = LOWER(?) ORDER BY positionIndex ASC";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String worldName = rs.getString("world");
                        World world = Bukkit.getWorld(worldName);
                        if (world == null) continue;

                        positions.add(
                            new GridPosition(
                                rs.getInt("positionIndex"),
                                rs.getDouble("x"),
                                rs.getDouble("y"),
                                rs.getDouble("z"),
                                rs.getDouble("yaw"),
                                rs.getDouble("pitch"),
                                worldName
                            )
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return positions;
    }

    public synchronized boolean clearQualiGridPositions(String trackName) {
        String sql =
            "DELETE FROM fr_qualigrid_positions WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                ps.executeUpdate();
                return true;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized List<Integer> getCamerasForTrack(String trackName) {
        List<Integer> cameraIds = new ArrayList<>();
        String sql =
            "SELECT id FROM fr_cameras WHERE LOWER(trackNameWS) = LOWER(?) ORDER BY id ASC";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) cameraIds.add(rs.getInt("id"));
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return cameraIds;
    }

    public synchronized List<Location> getAllCameras() {
        List<Location> cameras = new ArrayList<>();
        String sql = "SELECT x, y, z, yaw, pitch FROM fr_cameras";
        try {
            Connection conn = getOrConnect();
            try (
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()
            ) {
                while (rs.next()) {
                    cameras.add(
                        new Location(
                            Bukkit.getWorld("world"),
                            rs.getDouble("x"),
                            rs.getDouble("y"),
                            rs.getDouble("z"),
                            rs.getFloat("yaw"),
                            rs.getFloat("pitch")
                        )
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return cameras;
    }

    /* =======================================================
           MÉTODOS DE GRID, DONO, STATUS E DUELOS
======================================================= */

    public synchronized Location getGridLocation(String trackName, int gridId) {
        String sql =
            "SELECT x, y, z, yaw, pitch, world FROM fr_grid_positions WHERE LOWER(trackNameWS) = LOWER(?) AND positionIndex = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                ps.setInt(2, gridId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String worldName = rs.getString("world");
                        World world = Bukkit.getWorld(worldName);
                        if (world == null) return null;

                        return new Location(
                            world,
                            rs.getDouble("x"),
                            rs.getDouble("y"),
                            rs.getDouble("z"),
                            rs.getFloat("yaw"),
                            rs.getFloat("pitch")
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized String getTrackOwner(String trackNameWS) {
        String sql =
            "SELECT creatorName FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getString("creatorName");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized boolean setTrackOwner(
        String trackNameWS,
        String newOwnerName
    ) {
        // We use REPLACE to remove spaces and LOWER to ignore case
        // The first argument of REPLACE is the column, the second is the ' ' character and the third is empty ''
        String sql =
            "UPDATE fr_tracks SET creatorName = ? WHERE REPLACE(LOWER(trackNameWS), ' ', '') = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, newOwnerName);

                // We also remove spaces from the argument the player typed
                String cleanedTrackName = trackNameWS
                    .replace(" ", "")
                    .toLowerCase(Locale.ROOT);
                ps.setString(2, cleanedTrackName);

                int affectedRows = ps.executeUpdate();

                if (affectedRows > 0) {
                    return true;
                } else {
                    plugin
                        .getLogger()
                        .warning(
                            "[SQLite] Pista '" +
                                trackNameWS +
                                "' não encontrada (mesmo ignorando espaços/letras)."
                        );
                    return false;
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized Map<String, TrackData> getAllTracksWithData() {
        Map<String, TrackData> trackDataMap = new HashMap<>();
        String sql =
            "SELECT trackName, trackNameWS, worldName, spawnPoint_x, spawnPoint_y, spawnPoint_z, " +
            "spawnPoint_yaw, spawnPoint_pitch, creatorName, icon_name, game_time, open, minVersion FROM fr_tracks";
        try {
            Connection conn = getOrConnect();
            ensureTrackMinVersionColumn(conn);
            try (
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()
            ) {
                while (rs.next()) {
                    String trackName = rs.getString("trackName"); // ORIGINAL name with formatting
                    String trackNameWS = rs.getString("trackNameWS");
                    String worldName = rs.getString("worldName");

                    World world = Bukkit.getWorld(worldName);
                    if (world == null) {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[getAllTracksWithData] Mundo '" +
                                    worldName +
                                    "' não encontrado para pista: " +
                                    trackName
                            );
                        continue;
                    }

                    Location spawnLocation = new Location(
                        world,
                        rs.getDouble("spawnPoint_x"),
                        rs.getDouble("spawnPoint_y"),
                        rs.getDouble("spawnPoint_z"),
                        rs.getFloat("spawnPoint_yaw"),
                        rs.getFloat("spawnPoint_pitch")
                    );

                    // ✅ Uses ORIGINAL trackName as key (to display in menu)
                    trackDataMap.put(
                        trackName,
                        new TrackData(
                            trackName,
                            spawnLocation,
                            worldName,
                            rs.getString("creatorName"),
                            rs.getString("icon_name") != null
                                ? rs.getString("icon_name")
                                : "N/A",
                            getCheckpointCount(
                                trackNameWS.replaceAll("\\s+", "").toLowerCase()
                            ),
                            getGameTimeFromResultSet(rs),
                            getOpenFromResultSet(rs),
                            rs.getString("minVersion")
                        )
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }

        plugin
            .getDebugManager()
            .logDatabaseOperation(
                "[getAllTracksWithData] Carregou " +
                    trackDataMap.size() +
                    " pistas"
            );
        return trackDataMap;
    }

    public synchronized int getOpenTracksCount() {
        String sql = "SELECT COUNT(*) FROM fr_tracks WHERE open = 1";

        try {
            Connection conn = getOrConnect();
            try (
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()
            ) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }

        return 0;
    }

    public synchronized void setTrackOpen(String trackName, boolean open) {
        String sql =
            "UPDATE fr_tracks SET open = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setBoolean(1, open);
                ps.setString(2, trackName.replaceAll("\\s+", "").toLowerCase());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized Set<String> getOpenTracks() {
        Set<String> openTracks = new HashSet<>();
        String sql = "SELECT trackName FROM fr_tracks WHERE open = 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    openTracks.add(rs.getString("trackName"));
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return openTracks;
    }

    public synchronized List<String> getAllTrackNames() {
        List<String> tracks = new ArrayList<>();
        String sql = "SELECT trackNameWS FROM fr_tracks";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tracks.add(rs.getString("trackNameWS"));
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return tracks;
    }

    /**
     * Salva os tempos de checkpoint com mecanismo de recuperação em caso de erro de Constraint.
     */
    public void saveCheckpointTimes(
        Connection conn,
        UUID playerUUID,
        String trackName,
        Integer newTimetrialId,
        double newTime,
        int newCheckpointsCount,
        boolean newFinished
    ) throws SQLException {
        try {
            // O trackNameWS é sempre guardado em minúsculas (ver createTrack). Gravar
            // aqui a forma como veio do jogador criava linhas duplicadas que só diferiam
            // em caixa, e que colidiam na PRIMARY KEY (player_uuid, trackNameWS, checkpointId)
            // assim que o nome era normalizado.
            String trackNameWS = trackName.replaceAll("\\s+", "").toLowerCase();
            double roundedNewTime = Math.round(newTime * 1000.0) / 1000.0;

            List<TimerUtils.CheckpointData> newCheckpoints = plugin
                .getTimerUtils()
                .getTempCheckpoints(playerUUID);

            // DEBUG: Detailed log
            if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
                if (newCheckpoints == null) {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "§c[DB] getTempCheckpoints retornou NULL para " +
                                trackNameWS
                        );
                } else if (newCheckpoints.isEmpty()) {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "§c[DB] getTempCheckpoints retornou VAZIO para " +
                                trackNameWS
                        );
                } else {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "§e[DB] Total de checkpoints temporários: " +
                                newCheckpoints.size()
                        );
                }
            }

            if (newCheckpoints == null || newCheckpoints.isEmpty()) {
                return;
            }

            // 🔹 CRITICAL FIX: Filter only the checkpoints of the current track!
            // This prevents saving checkpoints from other tracks when the player changes track
            List<TimerUtils.CheckpointData> filteredCheckpoints =
                new ArrayList<>();
            for (TimerUtils.CheckpointData cp : newCheckpoints) {
                if (
                    cp.getTrack().replace(" ", "").equalsIgnoreCase(trackNameWS)
                ) {
                    filteredCheckpoints.add(cp);
                }
            }

            // DEBUG: Log after filter
            if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
                plugin
                    .getDebugManager()
                    .logTimeTrialSystem(
                        "§a[DB] Após filtro: " +
                            filteredCheckpoints.size() +
                            " checkpoints para " +
                            trackNameWS +
                            " (timetrial_id=" +
                            newTimetrialId +
                            ")"
                    );
                for (TimerUtils.CheckpointData cp : filteredCheckpoints) {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "  → CP " +
                                cp.getId() +
                                " @ " +
                                String.format("%.3f", cp.getTime()) +
                                "s"
                        );
                }
            }

            if (filteredCheckpoints.isEmpty()) {
                plugin
                    .getDebugManager()
                    .logTimeTrialSystem(
                        "§c[DB] Nenhum checkpoint da pista " +
                            trackNameWS +
                            " encontrado! Checkpoints são de outras pistas."
                    );
                return;
            }

            // Use the filtered list instead of the original
            newCheckpoints = filteredCheckpoints;

            // --- COMPARISON LOGIC ---
            // 🔹 CRITICAL FIX: Fetch the best COMPLETE time (finished=1) THAT HAS SAVED CHECKPOINTS
            // Ignores orphan records (times without checkpoints)
            Integer oldTimetrialId = null;
            double oldTime = Double.MAX_VALUE;
            int oldCheckpoints = 0;
            boolean oldFinished = false;

            String sqlQueryOld =
                "SELECT pt.id, pt.bestTime, pt.checkpointsReached, pt.finished " +
                "FROM fr_player_times pt " +
                "INNER JOIN fr_checkpoint_times ct ON ct.timetrial_id = pt.id " +
                "WHERE pt.player_uuid = ? AND pt.trackNameWS = ? AND pt.finished = 1 " +
                "GROUP BY pt.id " +
                "ORDER BY pt.bestTime ASC LIMIT 1";

            try (PreparedStatement ps = conn.prepareStatement(sqlQueryOld)) {
                ps.setString(1, playerUUID.toString());
                ps.setString(2, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        oldTimetrialId = rs.getInt("id");
                        oldTime = rs.getDouble("bestTime");
                        oldCheckpoints = rs.getInt("checkpointsReached");
                        oldFinished = rs.getBoolean("finished");

                        if (
                            plugin.getDebugManager().isTimeTrialSystemEnabled()
                        ) {
                            plugin
                                .getDebugManager()
                                .logTimeTrialSystem(
                                    "§e[DB] Tempo anterior COM checkpoints: id=" +
                                        oldTimetrialId +
                                        ", tempo=" +
                                        oldTime +
                                        "s"
                                );
                        }
                    } else {
                        if (
                            plugin.getDebugManager().isTimeTrialSystemEnabled()
                        ) {
                            plugin
                                .getDebugManager()
                                .logTimeTrialSystem(
                                    "§a[DB] Nenhum tempo anterior COM checkpoints → Salvando PRIMEIRO tempo válido!"
                                );
                        }
                    }
                }
            }

            boolean newIsBetter =
                (oldTimetrialId == null) ||
                (!oldFinished && newFinished) ||
                (oldFinished && newFinished && roundedNewTime <= oldTime) ||
                (!oldFinished &&
                    !newFinished &&
                    (newCheckpointsCount > oldCheckpoints ||
                        (newCheckpointsCount == oldCheckpoints &&
                            roundedNewTime <= oldTime)));

            if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
                if (newIsBetter) {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "§a[DB] Novo tempo É MELHOR → Salvando checkpoints!"
                        );
                } else {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "§c[DB] Novo tempo NÃO é melhor → Descartando checkpoints (old=" +
                                oldTime +
                                "s, new=" +
                                roundedNewTime +
                                "s)"
                        );
                }
            }

            if (!newIsBetter) {
                return;
            }

            // 🔹 NEW: Delete checkpoints from the PREVIOUS time (old record) before saving the new one
            if (oldTimetrialId != null) {
                String sqlDeleteOld =
                    "DELETE FROM fr_checkpoint_times WHERE timetrial_id = ?";
                try (
                    PreparedStatement psDel = conn.prepareStatement(
                        sqlDeleteOld
                    )
                ) {
                    psDel.setInt(1, oldTimetrialId);
                    int deleted = psDel.executeUpdate();

                    if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
                        plugin
                            .getDebugManager()
                            .logTimeTrialSystem(
                                "§c[DB] Checkpoints antigos deletados (timetrial_id=" +
                                    oldTimetrialId +
                                    ", total=" +
                                    deleted +
                                    ")"
                            );
                    }
                } catch (SQLException e) {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "⚠️ Falha ao deletar checkpoints antigos (id=" +
                                oldTimetrialId +
                                "): " +
                                e.getMessage()
                        );
                }
            }

            String sqlInsert =
                "INSERT OR REPLACE INTO fr_checkpoint_times (timetrial_id, player_uuid, checkpointId, time, trackNameWS) VALUES (?, ?, ?, ?, ?)";

            try {
                executeCheckpointBatch(
                    conn,
                    sqlInsert,
                    newCheckpoints,
                    playerUUID,
                    trackNameWS,
                    newTimetrialId
                );

                if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "§a[DB] ✅ Checkpoints SALVOS com sucesso! (timetrial_id=" +
                                newTimetrialId +
                                ", total=" +
                                newCheckpoints.size() +
                                ")"
                        );
                }
                clearCheckpointsCache(trackNameWS); // Added
            } catch (SQLException e) {
                if (
                    e.getMessage().contains("CONSTRAINT") ||
                    e.getMessage().contains("UNIQUE")
                ) {
                    plugin
                        .getDebugManager()
                        .logDatabaseOperation(
                            "[FormulaRacing] Conflito de PK detectado para " +
                                playerUUID +
                                ". Tentando recuperação forçada..."
                        );

                    String sqlForceDelete =
                        "DELETE FROM fr_checkpoint_times WHERE player_uuid = ? AND LOWER(trackNameWS) = LOWER(?)";
                    try (
                        PreparedStatement psDel = conn.prepareStatement(
                            sqlForceDelete
                        )
                    ) {
                        psDel.setString(1, playerUUID.toString());
                        psDel.setString(2, trackNameWS);
                        psDel.executeUpdate();
                    }

                    // Try to insert again after forced delete
                    executeCheckpointBatch(
                        conn,
                        sqlInsert,
                        newCheckpoints,
                        playerUUID,
                        trackNameWS,
                        newTimetrialId
                    );
                    clearCheckpointsCache(trackNameWS); // Added
                    plugin
                        .getDebugManager()
                        .logDatabaseOperation(
                            "[FormulaRacing] Recuperação concluída com sucesso."
                        );
                } else {
                    // If it's another error that is not a constraint, forward to log
                    throw e;
                }
            }
        } finally {
            plugin.getTimerUtils().clearTempCheckpoints(playerUUID);
        }
    }

    private void executeCheckpointBatch(
        Connection conn,
        String sql,
        List<TimerUtils.CheckpointData> checkpoints,
        UUID uuid,
        String track,
        int tid
    ) throws SQLException {
        if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
            plugin
                .getDebugManager()
                .logTimeTrialSystem(
                    "§e[DB BATCH] Inserindo " +
                        checkpoints.size() +
                        " checkpoints para timetrial_id=" +
                        tid
                );
        }

        try (PreparedStatement psIns = conn.prepareStatement(sql)) {
            int count = 0;
            for (TimerUtils.CheckpointData cp : checkpoints) {
                psIns.setInt(1, tid);
                psIns.setString(2, uuid.toString());
                psIns.setInt(3, cp.getId());
                psIns.setDouble(4, Math.round(cp.getTime() * 1000.0) / 1000.0);
                psIns.setString(5, track);
                psIns.addBatch();
                count++;
            }

            int[] results = psIns.executeBatch();

            if (plugin.getDebugManager().isTimeTrialSystemEnabled()) {
                int successCount = 0;
                for (int result : results) {
                    if (result >= 0) successCount++;
                }
                plugin
                    .getDebugManager()
                    .logTimeTrialSystem(
                        "§a[DB BATCH] Batch executado: " +
                            successCount +
                            "/" +
                            count +
                            " inserções bem-sucedidas"
                    );
            }
        }
    }

    /**
     * 🧹 Remove checkpoints órfãos (timetrial_id não existe mais em fr_player_times)
     * Garante integridade referencial no banco de dados
     */
    public synchronized void cleanOrphanedCheckpoints() {
        String sql =
            "DELETE FROM fr_checkpoint_times WHERE timetrial_id NOT IN (SELECT id FROM fr_player_times)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int deleted = ps.executeUpdate();

                if (deleted > 0) {
                    plugin
                        .getDebugManager()
                        .logDatabaseOperation(
                            "[FormulaRacing] 🧹 Limpeza de checkpoints órfãos: " +
                                deleted +
                                " registros removidos."
                        );
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "⚠️ Erro ao limpar checkpoints órfãos: " + e.getMessage()
                );
            handleSqlError(e);
        }
    }

    public void setDuelState(int duelId, String newState) {
        String sql = newState.equalsIgnoreCase("FINISHED")
            ? "UPDATE fr_timetrial_duels SET state = ?, finished_in = CURRENT_TIMESTAMP WHERE id = ?"
            : "UPDATE fr_timetrial_duels SET state = ? WHERE id = ?";

        SchedulerHelper.runAsync(plugin, () -> {
            synchronized (this) {
                // Synchronization even in async task
                try {
                    Connection conn = getOrConnect();
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, newState.toUpperCase());
                        ps.setInt(2, duelId);
                        ps.executeUpdate();
                    }
                } catch (SQLException e) {
                    handleSqlError(e);
                }
            }
        });
    }

    public synchronized boolean isPlayerInActiveDuel(UUID playerUUID) {
        String sql =
            "SELECT d.id FROM fr_timetrial_duel_players p " +
            "JOIN fr_timetrial_duels d ON p.duel_id = d.id " +
            "WHERE p.players LIKE ? AND d.state != 'FINISHED' LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, "%" + playerUUID.toString() + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized void saveFullTime(
        UUID playerUUID,
        String playerName,
        String trackName,
        double time,
        int checkpointsReached
    ) {
        saveSoloFullTime(
            playerUUID,
            playerName,
            trackName,
            legacyOfficialTime(time),
            checkpointsReached
        );
    }

    private OfficialTime legacyOfficialTime(double seconds) {
        long roundedMs = Math.round(seconds * 1000.0);
        roundedMs = (roundedMs + 25L) / 50L * 50L;
        long safeMs = Math.max(0L, roundedMs);
        int officialTicks = (int) Math.min(Integer.MAX_VALUE, safeMs / 50L);
        int displayMillis = (int) Math.min(Integer.MAX_VALUE, safeMs);
        return new OfficialTime(officialTicks, displayMillis, "LEGACY", null);
    }

    /**
     * Persists a solo result using the official tick time and a separate display time.
     * The legacy bestTime column remains the official time expressed in seconds.
     */
    public synchronized void saveSoloFullTime(
        UUID playerUUID,
        String playerName,
        String trackName,
        OfficialTime officialTime,
        int checkpointsReached
    ) {
        if (officialTime == null || playerUUID == null || trackName == null) return;

        String trackNameWS = trackName.replaceAll("\\s+", "");
        double officialSeconds = officialTime.officialTicks() / 20.0;

        try {
            Connection conn = getOrConnect();

            if (officialTime.runId() != null) {
                String existingRunSql =
                    "SELECT 1 FROM fr_player_times WHERE run_id = ? LIMIT 1";
                try (PreparedStatement psExisting = conn.prepareStatement(existingRunSql)) {
                    psExisting.setString(1, officialTime.runId().toString());
                    try (ResultSet rsExisting = psExisting.executeQuery()) {
                        if (rsExisting.next()) return;
                    }
                }
            }

            // --- RECORD LOGIC (DISCORD) ---
            String prevBestPlayer = null;
            double prevBestTime = Double.MAX_VALUE;
            double playerOwnBestTime = Double.MAX_VALUE;
            double playerBestTimeWithCheckpoints = Double.MAX_VALUE;
            boolean isNewGlobalRecord = false;

            plugin
                .getDebugManager()
                .logTimeTrialSystem(
                    "[saveFullTime] Verificando recorde para " +
                        playerName +
                        " na pista " +
                        trackName +
                        " com tempo " +
                        officialSeconds
                );

            // FIRST: Fetch the player's OWN best time (ONLY COMPLETE laps)
            String ownBestSql =
                "SELECT bestTime FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?) AND player_uuid = ? AND finished = TRUE ORDER BY " +
                officialOrderBy("") +
                " LIMIT 1";
            try (PreparedStatement psOwn = conn.prepareStatement(ownBestSql)) {
                psOwn.setString(1, trackNameWS);
                psOwn.setString(2, playerUUID.toString());
                try (ResultSet rsOwn = psOwn.executeQuery()) {
                    if (rsOwn.next()) {
                        playerOwnBestTime = rsOwn.getDouble("bestTime");
                        plugin
                            .getDebugManager()
                            .logTimeTrialSystem(
                                "[saveFullTime] Melhor tempo anterior do jogador: " +
                                    playerOwnBestTime
                            );
                    }
                }
            }

            // NEW: Fetch the player's best time THAT HAS SAVED CHECKPOINTS
            String ownBestWithCheckpointsSql =
                "SELECT pt.bestTime " +
                "FROM fr_player_times pt " +
                "INNER JOIN fr_checkpoint_times ct ON ct.timetrial_id = pt.id " +
                "WHERE pt.player_uuid = ? AND pt.trackNameWS = ? AND pt.finished = TRUE " +
                "GROUP BY pt.id " +
                "ORDER BY " +
                officialOrderBy("pt.") +
                " LIMIT 1";
            try (
                PreparedStatement psCheckpoints = conn.prepareStatement(
                    ownBestWithCheckpointsSql
                )
            ) {
                psCheckpoints.setString(1, playerUUID.toString());
                psCheckpoints.setString(2, trackNameWS);
                try (ResultSet rsCheckpoints = psCheckpoints.executeQuery()) {
                    if (rsCheckpoints.next()) {
                        playerBestTimeWithCheckpoints = rsCheckpoints.getDouble(
                            "bestTime"
                        );
                        plugin
                            .getDebugManager()
                            .logTimeTrialSystem(
                                "[saveFullTime] Melhor tempo COM checkpoints do jogador: " +
                                    playerBestTimeWithCheckpoints
                            );
                    }
                }
            }

            // IF THE TIME IS NOT BETTER THAN THE PLAYER'S OWN TIME, DO NOT SAVE THE TIME
            // BUT CAN STILL SAVE CHECKPOINTS IF IT IS BETTER THAN THE CHECKPOINT TIME
            OfficialTime previousOfficialTime = this.getPlayerBestOfficialTime(
                playerUUID,
                trackNameWS
            );
            boolean shouldSaveTime = officialTime.isBetterThan(previousOfficialTime);
            boolean shouldSaveCheckpoints = officialSeconds < playerBestTimeWithCheckpoints;

            if (!shouldSaveTime && !shouldSaveCheckpoints) {
                plugin
                    .getDebugManager()
                    .logTimeTrialSystem(
                        "[saveFullTime] ⏭️ Tempo não é melhor que o recorde (" +
                            playerOwnBestTime +
                            ") nem que o melhor com checkpoints (" +
                            playerBestTimeWithCheckpoints +
                            "). Não salvando."
                    );
                return;
            }

            if (!shouldSaveTime && shouldSaveCheckpoints) {
                plugin
                    .getDebugManager()
                    .logTimeTrialSystem(
                        "[saveFullTime] ✅ Tempo não é recorde, mas é melhor que o melhor com checkpoints. Salvando APENAS checkpoints para delta."
                    );
            }

            // SECOND: Fetch the GLOBAL best time (from any player, ONLY COMPLETE laps) - ONLY IF SAVING TIME
            if (shouldSaveTime) {
                String globalRecordSql =
                    "SELECT player_name, bestTime FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?) AND finished = TRUE ORDER BY " +
                    officialOrderBy("") +
                    " LIMIT 1";
                try (
                    PreparedStatement psCheck = conn.prepareStatement(
                        globalRecordSql
                    )
                ) {
                    psCheck.setString(1, trackNameWS);
                    try (ResultSet rs = psCheck.executeQuery()) {
                        if (rs.next()) {
                            prevBestTime = rs.getDouble("bestTime");
                            prevBestPlayer = rs.getString("player_name");
                            plugin
                                .getDebugManager()
                                .logTimeTrialSystem(
                                    "[saveFullTime] Melhor tempo GLOBAL da pista: " +
                                        prevBestPlayer +
                                        " = " +
                                        prevBestTime
                                );

                            // It's a record ONLY if:
                            // 1. New time < current global record time
                            // 2. And the global record is NOT by the player themselves (or it is, but improved)
                            if (officialSeconds < (prevBestTime - 0.001)) {
                                // Beat the global record
                                if (prevBestPlayer.equals(playerName)) {
                                    // It's the player themselves, improving their own record
                                    plugin
                                        .getDebugManager()
                                        .logTimeTrialSystem(
                                            "[saveFullTime] ✅ Jogador melhorou seu PRÓPRIO recorde!"
                                        );
                                } else {
                                    // Beat another player's record
                                    plugin
                                        .getDebugManager()
                                        .logTimeTrialSystem(
                                            "[saveFullTime] ✅ NOVO RECORDE! " +
                                                playerName +
                                                " bateu o tempo de " +
                                                prevBestPlayer
                                        );
                                }
                                isNewGlobalRecord = true;
                            } else {
                                plugin
                                    .getDebugManager()
                                    .logTimeTrialSystem(
                                        "[saveFullTime] ❌ Não é recorde global. Tempo atual: " +
                                            officialSeconds +
                                            " vs melhor: " +
                                            prevBestTime
                                    );
                            }
                        } else {
                            // No time on the track yet = first record!
                            plugin
                                .getDebugManager()
                                .logTimeTrialSystem(
                                    "[saveFullTime] ✅ PRIMEIRO RECORDE da pista!"
                                );
                            isNewGlobalRecord = true;
                        }
                    }
                }

                if (isNewGlobalRecord) {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "[saveFullTime] 📢 Enviando mensagem de recorde para o Discord!"
                        );

                    // ✅ FIX: Fetch the track's display name for Discord
                    String displayTrackName = trackName;
                    try (
                        PreparedStatement psName = conn.prepareStatement(
                            "SELECT trackName FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1"
                        )
                    ) {
                        psName.setString(1, trackNameWS);
                        try (ResultSet rsName = psName.executeQuery()) {
                            if (rsName.next()) {
                                displayTrackName = rsName.getString(
                                    "trackName"
                                );
                            }
                        }
                    } catch (SQLException ignored) {
                        // If the name SELECT fails, use what we already have (fail-safe)
                    }

                    DiscordUtils.sendRecordMessage(
                        plugin,
                        playerName,
                        officialSeconds,
                        prevBestPlayer,
                        (prevBestTime == Double.MAX_VALUE ? 0 : prevBestTime),
                        displayTrackName
                    );

                    if (prevBestPlayer != null && !prevBestPlayer.isEmpty() && prevBestTime > 0 && !playerName.equalsIgnoreCase(prevBestPlayer)) {
                        Bukkit.broadcastMessage("§e" + playerName + " fez o recorde da pista " + displayTrackName);
                    }
                } else {
                    plugin
                        .getDebugManager()
                        .logTimeTrialSystem(
                            "[saveFullTime] Não enviando para Discord (não é recorde global)"
                        );
                }
            }

// --- WRITE TRANSACTION ---
            try {
                conn.setAutoCommit(false);

                Integer generatedId = null;

                // Determines the platform via Floodgate (falls back to name prefix)
                String platform = resolvePlatform(playerUUID, playerName);

                if (shouldSaveTime || shouldSaveCheckpoints) {
                    generatedId = insertSoloTime(
                        conn,
                        trackNameWS,
                        playerUUID,
                        playerName,
                        officialSeconds,
                        checkpointsReached,
                        platform,
                        officialTime
                    );
                }

                if (!shouldSaveTime && shouldSaveCheckpoints) {
                    plugin.getDebugManager().logTimeTrialSystem(
                            "[saveFullTime] ✅ Registro criado para checkpoints (não é PB, mas tem checkpoints melhores)"
                    );
                }

                if (generatedId != null) {
                    saveCheckpointTimes(
                        conn,
                        playerUUID,
                        trackNameWS,
                        generatedId,
                        officialSeconds,
                        checkpointsReached,
                        true
                    );
                }

                conn.commit();
            } catch (Exception e) {
                if (conn != null) conn.rollback();
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "❌ Erro na transação de FullTime: " + e.getMessage()
                    );
            } finally {
                if (conn != null && !conn.isClosed()) conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    private Integer insertSoloTime(
        Connection conn,
        String trackNameWS,
        UUID playerUUID,
        String playerName,
        double officialSeconds,
        int checkpointsReached,
        String platform,
        OfficialTime officialTime
    ) throws SQLException {
        String insertSql =
            "INSERT INTO fr_player_times (trackNameWS, player_uuid, player_name, bestTime, checkpointsReached, finished, plataforma, official_ticks, display_millis, timing_source, run_id) " +
            "VALUES (?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?, ?)";
        try (
            PreparedStatement ps = conn.prepareStatement(
                insertSql,
                Statement.RETURN_GENERATED_KEYS
            )
        ) {
            ps.setString(1, trackNameWS);
            ps.setString(2, playerUUID.toString());
            ps.setString(3, playerName);
            ps.setDouble(4, officialSeconds);
            ps.setInt(5, checkpointsReached);
            ps.setString(6, platform);
            ps.setInt(7, officialTime.officialTicks());
            ps.setInt(8, officialTime.displayMillis());
            ps.setString(9, officialTime.source());
            ps.setString(10, officialTime.runId() == null ? null : officialTime.runId().toString());
            ps.executeUpdate();

            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) return rs.getInt(1);
            }
        }
        return null;
    }

    public synchronized void savePartialTime(
        UUID playerUUID,
        String playerName,
        String trackName,
        double time,
        int lastCheckpoint
    ) {
        if (lastCheckpoint <= 0) return;
        String trackNameWS = trackName.replaceAll("\\s+", "").toLowerCase();
        // Round to nearest tick (50ms) for clean display on Folia
        long roundedMs = Math.round(time * 1000.0);
        roundedMs = (roundedMs + 25L) / 50L * 50L;
        double roundedTime = roundedMs / 1000.0;

        try {
            Connection conn = getOrConnect();

            try {
                conn.setAutoCommit(false);

                // Sempre salva a parcial, mesmo sem ser recorde na contagem.
                Integer generatedId = null;

                // Determines the platform via Floodgate (falls back to name prefix)
                String platform = resolvePlatform(playerUUID, playerName);

                String insertSql =
                        "INSERT INTO fr_player_times (trackNameWS, player_uuid, player_name, bestTime, checkpointsReached, finished, plataforma) VALUES (?, ?, ?, ?, ?, FALSE, ?)";

                try (
                        PreparedStatement ps = conn.prepareStatement(
                                insertSql,
                                Statement.RETURN_GENERATED_KEYS
                        )
                ) {
                    ps.setString(1, trackNameWS);
                    ps.setString(2, playerUUID.toString());
                    ps.setString(3, playerName);
                    ps.setDouble(4, roundedTime);
                    ps.setInt(5, lastCheckpoint);
                    ps.setString(6, platform); // salva a plataforma
                    ps.executeUpdate();

                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        if (keys.next()) generatedId = keys.getInt(1);
                    }
                }

                if (generatedId != null) {
                    saveCheckpointTimes(
                        conn,
                        playerUUID,
                        trackNameWS,
                        generatedId,
                        roundedTime,
                        lastCheckpoint,
                        false
                    );
                }
                conn.commit();
            } catch (SQLException e) {
                if (conn != null) conn.rollback();
                throw e;
            } finally {
                if (conn != null && !conn.isClosed()) conn.setAutoCommit(true);
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "❌ Erro ao salvar tempo parcial: " + e.getMessage()
                );
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized boolean isTrackOpen(String trackName) {
        if (trackName == null || trackName.isBlank()) return false;
        String sql =
            "SELECT open FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("open");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return false;
    }

    public synchronized void addCamera(int id, String trackName, Location loc) {
        String sql =
            "INSERT INTO fr_cameras(id, trackNameWS, x, y, z, yaw, pitch) " +
            "VALUES(?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(id) DO UPDATE SET " +
            "trackNameWS = excluded.trackNameWS, x = excluded.x, y = excluded.y, z = excluded.z, " +
            "yaw = excluded.yaw, pitch = excluded.pitch";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, id);
                ps.setString(2, trackName);
                ps.setDouble(3, loc.getX());
                ps.setDouble(4, loc.getY());
                ps.setDouble(5, loc.getZ());
                ps.setFloat(6, loc.getYaw());
                ps.setFloat(7, loc.getPitch());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized boolean removeCamera(String trackName, int cameraId) {
        if (trackName == null || trackName.isBlank()) return false;
        String sql = "DELETE FROM fr_cameras WHERE id = ? AND trackNameWS = ?";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, cameraId);
                ps.setString(2, trackName.replaceAll("\\s+", "").toLowerCase());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized List<Location> getCameras(String trackName) {
        List<Location> cameras = new ArrayList<>();
        if (trackName == null || trackName.isBlank()) return cameras;

        // ✅ Remove only spaces, without toLowerCase
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String sql =
            "SELECT x, y, z FROM fr_cameras WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        double x = rs.getDouble("x");
                        double y = rs.getDouble("y");
                        double z = rs.getDouble("z");
                        // Try to get the default world safely
                        World defaultWorld = plugin
                            .getServer()
                            .getWorlds()
                            .get(0);
                        cameras.add(new Location(defaultWorld, x, y, z));
                    }
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao listar câmeras: " + e.getMessage()
                );
            handleSqlError(e);
        }
        return cameras;
    }

    public synchronized void setSelectedEvent(UUID uuid, String eventName) {
        String sql = "UPDATE fr_players SET selectedEvent = ? WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, eventName);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Erro ao definir selectedEvent: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
    }

    public synchronized Object[] getPlayerBestTime(
        String playerName,
        String trackName
    ) {
        String sql =
            "SELECT pt.bestTime, pt.checkpointsReached, pt.finished, pt.created_at " +
            "FROM fr_player_times pt " +
            "WHERE pt.player_name = ? " +
            "AND LOWER(pt.trackNameWS) = LOWER(?) " +
            "AND pt.finished = TRUE " +
            "ORDER BY " + officialOrderBy("pt.") + " " +
            "LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerName);
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return new Object[] {
                            rs.getDouble("bestTime"),
                            rs.getInt("checkpointsReached"),
                            rs.getBoolean("finished"),
                            rs.getTimestamp("created_at"),
                        };
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    /**
     * Returns the official/display time for a player's best completed run.
     * The legacy getPlayerBestTime() array shape is intentionally unchanged.
     */
    public synchronized OfficialTime getPlayerBestOfficialTime(
        String playerName,
        String trackName
    ) {
        String sql =
            "SELECT bestTime, official_ticks, display_millis, timing_source, run_id " +
            "FROM fr_player_times " +
            "WHERE player_name = ? " +
            "AND LOWER(trackNameWS) = LOWER(?) " +
            "AND finished = TRUE " +
            "ORDER BY " + officialOrderBy("") + " " +
            "LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerName);
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return officialTimeFromResultSet(
                            rs,
                            "official_ticks",
                            "display_millis",
                            "timing_source",
                            "run_id"
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    /** UUID variant for callers that do not want to resolve the current player name. */
    public synchronized OfficialTime getPlayerBestOfficialTime(
        UUID playerUUID,
        String trackName
    ) {
        if (playerUUID == null) return null;
        String sql =
            "SELECT bestTime, official_ticks, display_millis, timing_source, run_id " +
            "FROM fr_player_times " +
            "WHERE player_uuid = ? " +
            "AND LOWER(trackNameWS) = LOWER(?) " +
            "AND finished = TRUE " +
            "ORDER BY " + officialOrderBy("") + " " +
            "LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUUID.toString());
                ps.setString(2, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return officialTimeFromResultSet(
                            rs,
                            "official_ticks",
                            "display_millis",
                            "timing_source",
                            "run_id"
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    /** Compares official ticks first, then display milliseconds, with null-last semantics. */
    public static int compareOfficialTimes(OfficialTime left, OfficialTime right) {
        if (left == right) return 0;
        if (left == null) return -1;
        if (right == null) return 1;
        int ticks = Integer.compare(left.officialTicks(), right.officialTicks());
        if (ticks != 0) return ticks;
        return Integer.compare(left.displayMillis(), right.displayMillis());
    }

    public synchronized Double getPlayerBestFinishedTime(UUID uuid, String trackName) {
        String trackWS = trackName.replaceAll("\\s+", "");
        String sql = """
            SELECT MIN(bestTime) as bestTime
            FROM fr_player_times
            WHERE player_uuid = ? AND LOWER(trackNameWS) = LOWER(?) AND finished = TRUE
            """;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        double time = rs.getDouble("bestTime");
                        if (rs.wasNull()) return null;
                        return time;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    /**
     * Returns the player's position on the track's time-trial board, or {@code 0}
     * when they have no recorded time on it at all.
     *
     * <p>Unfinished runs are included: a player who reset mid-lap still has a
     * partial time, and excluding them left the position blank. Ordering mirrors
     * {@link #getTopTimes(String)} exactly — finished runs first (by official
     * ticks, then display millis), then unfinished ones ranked by how many
     * checkpoints they reached — so the number shown next to a player always
     * matches their actual row on the board.
     *
     * <p>Each player is reduced to their single best run first
     * ({@code player_rn = 1}), then {@code DENSE_RANK} assigns the position,
     * preserving the legacy tie semantics (equal times share a position).
     */
    public synchronized int getPlayerRank(UUID playerUUID, String trackNameWS) {
        if (playerUUID == null) return 0;
        String cleanTrack = trackNameWS.replaceAll("\\s+", "");

        // Finished runs are ordered by their official time; unfinished ones have
        // no meaningful total time, so they fall to the end of the board sorted
        // by checkpoints reached. The CASE guards keep a finished run's time from
        // being compared against a NULL for an unfinished one.
        String boardOrder =
            " finished DESC," +
            " CASE WHEN finished = 0 THEN checkpointsReached END DESC," +
            " CASE WHEN finished = 1 THEN " + officialTicksExpression("") + " END ASC," +
            " CASE WHEN finished = 1 THEN " + displayMillisExpression("") + " END ASC," +
            " bestTime ASC, created_at ASC, id ASC";

        String sql =
            "WITH player_bests AS (" +
            " SELECT t.*, ROW_NUMBER() OVER (PARTITION BY t.player_uuid ORDER BY" + boardOrder + ") AS player_rn" +
            " FROM fr_player_times t" +
            " WHERE LOWER(t.trackNameWS) = LOWER(?)" +
            "), ranked_bests AS (" +
            " SELECT player_uuid, DENSE_RANK() OVER (ORDER BY" + boardOrder + ") AS rank" +
            " FROM player_bests WHERE player_rn = 1" +
            ") SELECT rank FROM ranked_bests WHERE player_uuid = ? LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, cleanTrack);
                ps.setString(2, playerUUID.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int rank = rs.getInt("rank");
                        return rs.wasNull() ? 0 : rank;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return 0;
    }

    public synchronized List<TrackRecord> getTopTimes(String trackName) {
        List<TrackRecord> topTimes = new ArrayList<>();
        String trackWS = trackName.replaceAll("\\s+", "");
        String sql = """
            SELECT player_name, bestTime, checkpointsReached, finished, created_at,
                   official_ticks, display_millis, timing_source, run_id
            FROM (
                SELECT
                    t.player_name, t.bestTime, t.checkpointsReached, t.finished, t.created_at,
                    t.official_ticks, t.display_millis, t.timing_source, t.run_id,
                    ROW_NUMBER() OVER (
                        PARTITION BY t.player_uuid
                        ORDER BY
                            t.finished DESC,
                            CASE WHEN t.finished = 0 THEN t.checkpointsReached END DESC,
                            CASE WHEN t.finished = 1 THEN
                                COALESCE(t.official_ticks, ROUND(t.bestTime * 20)) END ASC,
                            CASE WHEN t.finished = 1 THEN
                                COALESCE(t.display_millis, ROUND(t.bestTime * 1000)) END ASC,
                            t.bestTime ASC,
                            t.created_at ASC,
                            t.id ASC
                    ) AS rn
                FROM fr_player_times t
                WHERE LOWER(t.trackNameWS) = LOWER(?)
            ) ranked
            WHERE rn = 1
            ORDER BY
                finished DESC,
                CASE WHEN finished = 0 THEN checkpointsReached END DESC,
                CASE WHEN finished = 1 THEN
                    COALESCE(official_ticks, ROUND(bestTime * 20)) END ASC,
                CASE WHEN finished = 1 THEN
                    COALESCE(display_millis, ROUND(bestTime * 1000)) END ASC,
                bestTime ASC,
                created_at ASC
            """;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        OfficialTime officialTime = officialTimeFromResultSet(
                            rs,
                            "official_ticks",
                            "display_millis",
                            "timing_source",
                            "run_id"
                        );
                        topTimes.add(
                            new TrackRecord(
                                rs.getString("player_name"),
                                officialTime.getDisplaySeconds(),
                                rs.getInt("checkpointsReached"),
                                rs.getBoolean("finished"),
                                rs.getTimestamp("created_at") != null
                                    ? rs.getTimestamp("created_at").getTime()
                                    : 0L,
                                officialTime
                            )
                        );
                    }
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao carregar top times: " + e.getMessage()
                );
            handleSqlError(e);
        }
        return topTimes;
    }

    public synchronized Double getBestTime(String trackName) {
        String sql =
            "SELECT bestTime FROM fr_player_times " +
            "WHERE LOWER(trackNameWS) = LOWER(?) AND finished = TRUE ORDER BY " +
            officialOrderBy("") + " LIMIT 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, trackName.replaceAll("\\s+", ""));
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) return rs.getDouble("bestTime");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    /**
     * Returns a map of trackNameWS -> bestTime (WR) for ALL tracks in a single query.
     * The selected bestTime remains the legacy official time in seconds.
     */
    public synchronized Map<String, Double> getAllBestTimes() {
        Map<String, Double> bestTimes = new HashMap<>();
        String sql =
            "SELECT t.trackNameWS, " +
            "COALESCE(ranked.display_millis / 1000.0, ranked.bestTime) AS wr " +
            "FROM fr_tracks t " +
            "LEFT JOIN ( " +
            "SELECT p.trackNameWS, p.bestTime, p.display_millis, " +
            "ROW_NUMBER() OVER ( " +
            "PARTITION BY p.trackNameWS " +
            "ORDER BY " + officialOrderBy("p.") + " " +
            ") AS rn " +
            "FROM fr_player_times p " +
            "WHERE p.finished = TRUE " +
            ") ranked " +
            "ON LOWER(t.trackNameWS) = LOWER(ranked.trackNameWS) " +
            "AND ranked.rn = 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        String trackNameWS = rs.getString("trackNameWS");
                        double wr = rs.getDouble("wr");
                        if (!rs.wasNull()) {
                            bestTimes.put(trackNameWS.toLowerCase(), wr);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return bestTimes;
    }

    /**
     * Returns a map of trackNameWS -> PB for a single player across ALL tracks in one query.
     * The selected PB remains the legacy official time in seconds.
     */
    public synchronized Map<String, Double> getPlayerAllBestTimes(String playerName) {
        Map<String, Double> pbTimes = new HashMap<>();
        String sql =
            "SELECT ranked.trackNameWS, " +
            "COALESCE(ranked.display_millis / 1000.0, ranked.bestTime) AS pb " +
            "FROM ( " +
            "SELECT p.trackNameWS, p.bestTime, p.display_millis, " +
            "ROW_NUMBER() OVER ( " +
            "PARTITION BY p.trackNameWS " +
            "ORDER BY " + officialOrderBy("p.") + " " +
            ") AS rn " +
            "FROM fr_player_times p " +
            "WHERE p.player_name = ? AND p.finished = TRUE " +
            ") ranked " +
            "WHERE ranked.rn = 1";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, playerName);
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        String trackNameWS = rs.getString("trackNameWS");
                        double pb = rs.getDouble("pb");
                        if (!rs.wasNull()) {
                            pbTimes.put(trackNameWS.toLowerCase(), pb);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return pbTimes;
    }

    public synchronized TrackData getTrackData(String trackName) {
        // ✅ Uses LOWER() in the query
        String sql =
            "SELECT trackName, worldName, spawnPoint_x, spawnPoint_y, spawnPoint_z, " +
            "spawnPoint_pitch, spawnPoint_yaw, creatorName, creatorUUID, icon_name, game_time, minVersion " +
            "FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            ensureTrackMinVersionColumn(conn);

            // 1. Try to fetch by exact name (display name) first - Resolves conflicts like "Floor is Lava" vs "floorislava"
            String sqlExact =
                "SELECT trackName, worldName, spawnPoint_x, spawnPoint_y, spawnPoint_z, " +
                "spawnPoint_pitch, spawnPoint_yaw, creatorName, creatorUUID, icon_name, trackNameWS, game_time, minVersion " +
                "FROM fr_tracks WHERE LOWER(trackName) = LOWER(?)";

            try (PreparedStatement ps = conn.prepareStatement(sqlExact)) {
                ps.setString(1, trackName);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return createTrackDataFromResultSet(
                            rs,
                            rs.getString("trackNameWS")
                        );
                    }
                }
            }

            // 2. Fallback: Fetch by trackNameWS (old logic)
            // ✅ Remove only spaces, without toLowerCase to build the search criteria (but the query uses LOWER)
            String trackNameWS = trackName.replaceAll("\\s+", "");
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String trackNameOriginal = rs.getString("trackName"); // Original track name
                        String worldName = rs.getString("worldName");
                        World world = Bukkit.getWorld(worldName);
                        if (world == null) return null;

                        Location spawnLocation = new Location(
                            world,
                            rs.getDouble("spawnPoint_x"),
                            rs.getDouble("spawnPoint_y"),
                            rs.getDouble("spawnPoint_z"),
                            rs.getFloat("spawnPoint_yaw"),
                            rs.getFloat("spawnPoint_pitch")
                        );

                        return new TrackData(
                            trackNameOriginal,
                            spawnLocation,
                            worldName,
                            rs.getString("creatorName"),
                            rs.getString("icon_name"),
                            getCheckpointCount(trackNameWS),
                            getGameTimeFromResultSet(rs),
                            getOpenFromResultSet(rs),
                            rs.getString("minVersion")
                        );
                    }
                }
            } catch (SQLException e) {
                handleSqlError(e);
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Location getTrackSpawn(String trackName) {
        if (trackName == null || trackName.isEmpty()) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[getTrackSpawn] trackName é null ou vazio!"
                );
            return null;
        }

        // ✅ Remove only spaces, keep the original case
        String trackNameWS = trackName.replaceAll("\\s+", "");

        // ✅ Uses LOWER() in the query for case-insensitive comparison
        String sql =
            "SELECT spawnPoint_x, spawnPoint_y, spawnPoint_z, spawnPoint_yaw, spawnPoint_pitch, worldName " +
            "FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?) LIMIT 1";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String worldName = rs.getString("worldName");

                        World world = Bukkit.getWorld(worldName);
                        if (world == null) {
                            plugin
                                .getDebugManager()
                                .logDatabaseOperation(
                                    "[getTrackSpawn] Mundo '" +
                                        worldName +
                                        "' não encontrado no servidor!"
                                );
                            return null;
                        }

                        Location loc = new Location(
                            world,
                            rs.getDouble("spawnPoint_x"),
                            rs.getDouble("spawnPoint_y"),
                            rs.getDouble("spawnPoint_z"),
                            rs.getFloat("spawnPoint_yaw"),
                            rs.getFloat("spawnPoint_pitch")
                        );

                        return loc;
                    } else {
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[getTrackSpawn] Nenhuma pista encontrada com trackNameWS = '" +
                                    trackNameWS +
                                    "'"
                            );
                    }
                }
            } catch (SQLException e) {
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "[getTrackSpawn] Erro ao buscar spawn: " +
                            e.getMessage()
                    );
                handleSqlError(e);
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[getTrackSpawn] Erro na conexão: " + e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    /* =======================================================
          MÉTODOS DE GAME TIME (dia/noite)
======================================================= */

    public synchronized long getTrackGameTime(String trackName) {
        if (trackName == null || trackName.isEmpty()) return -1;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String sql = "SELECT game_time FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long gameTime = rs.getLong("game_time");
                        if (rs.wasNull()) return -1;
                        return gameTime;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return -1;
    }

    public synchronized boolean setTrackGameTime(String trackName, long gameTime) {
        if (trackName == null) return false;
        String trackNameWS = trackName.replaceAll("\\s+", "").toLowerCase();
        String sql = "UPDATE fr_tracks SET game_time = ? WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, gameTime);
                ps.setString(2, trackNameWS);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /* =======================================================
          MÉTODOS DE RESET E EXCLUSÃO DE TEMPOS
======================================================= */

    public synchronized void resetPlayerTimes(
        String playerUUID,
        String trackNameWS
    ) {
        String trackNormalized = trackNameWS.replaceAll("\\s+", "");
        String sqlPlayerTimes =
            "DELETE FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?) AND player_uuid = ?";
        String sqlCheckpointTimes =
            "DELETE FROM fr_checkpoint_times WHERE LOWER(trackNameWS) = LOWER(?) AND player_uuid = ?";

        try {
            Connection conn = getOrConnect();
            try (
                PreparedStatement psPlayer = conn.prepareStatement(
                    sqlPlayerTimes
                )
            ) {
                psPlayer.setString(1, trackNormalized);
                psPlayer.setString(2, playerUUID);
                psPlayer.executeUpdate();
            }
            try (
                PreparedStatement psCheckpoint = conn.prepareStatement(
                    sqlCheckpointTimes
                )
            ) {
                psCheckpoint.setString(1, trackNormalized);
                psCheckpoint.setString(2, playerUUID);
                psCheckpoint.executeUpdate();
            }
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Tempos do jogador '" +
                        playerUUID +
                        "' na pista '" +
                        trackNormalized +
                        "' resetados."
                );
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Erro ao resetar tempos: " + e.getMessage()
                );
            handleSqlError(e);
        }
    }

    public synchronized void clearCheckpointTimesForTrack(String trackName) {
        String trackWS = trackName.replaceAll("\\s+", "");
        String sql =
            "DELETE FROM fr_checkpoint_times WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackWS);
                int removed = ps.executeUpdate();
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "[FormulaRacing] Tempos-de-checkpoint (delta) da pista '" +
                            trackWS +
                            "' limpos (" +
                            removed +
                            " registros)."
                    );
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Erro ao limpar checkpoint_times: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
    }

    public synchronized boolean deletePlayerBestTimeOnTrack(
        String trackName,
        String playerName
    ) {
        String trackWS = trackName.replaceAll("\\s+", "").toLowerCase();

        // We use rowid (SQLite-specific) to delete exactly the best entry
        String deleteSql = """
                DELETE FROM fr_player_times
                WHERE rowid IN (
                    SELECT rowid
                    FROM fr_player_times
                    WHERE trackNameWS = ? AND player_name = ?
                    ORDER BY finished DESC, checkpointsReached DESC, bestTime ASC
                    LIMIT 1
                )
            """;

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(deleteSql)) {
                ps.setString(1, trackWS);
                ps.setString(2, playerName);
                int rows = ps.executeUpdate();
                return rows > 0;
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "[FormulaRacing] Erro ao deletar melhor tempo: " +
                        e.getMessage()
                );
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean deletePlayerAllTimes(String playerName) {
        String sql = "DELETE FROM fr_player_times WHERE player_name = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerName);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean deleteAllTimes(
        String trackName,
        String player
    ) {
        boolean hasPlayer = (player != null && !player.isEmpty());
        String sql = hasPlayer
            ? "DELETE FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?) AND player_name = ?"
            : "DELETE FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackName.replaceAll("\\s+", ""));
                if (hasPlayer) ps.setString(2, player);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    public synchronized boolean resetAllTrackTimes(String trackNameWS) {
        String trackNormalized = trackNameWS.replaceAll("\\s+", "");
        String deletePlayerTimesSql =
            "DELETE FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?)";
        String sqlCheckpointTimes =
            "DELETE FROM fr_checkpoint_times WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (
                PreparedStatement psPlayer = conn.prepareStatement(
                    deletePlayerTimesSql
                )
            ) {
                psPlayer.setString(1, trackNormalized);
                psPlayer.executeUpdate();
            }
            try (
                PreparedStatement psCheckpoint = conn.prepareStatement(
                    sqlCheckpointTimes
                )
            ) {
                psCheckpoint.setString(1, trackNormalized);
                psCheckpoint.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /* =======================================================
           MÉTODOS DE HOLOGRAMAS, ÍCONES E BOAT UTILS
======================================================= */

    public synchronized boolean saveHologramLocation(
        String trackName,
        Location location
    ) {
        return saveHologramLocation(trackName, "java", location);
    }

    public synchronized boolean saveHologramLocation(
        String trackName,
        String type,
        Location location
    ) {
        if (trackName == null || location == null) return false;
        if (location.getWorld() == null) return false;

        String trackNameWS = trackName.replaceAll("\\s+", "");
        boolean isBedrock = "bedrock".equalsIgnoreCase(type);

        // Use separate columns for Java and Bedrock locations
        String worldCol = isBedrock ? "bedrock_world" : "world";
        String xCol = isBedrock ? "bedrock_x" : "x";
        String yCol = isBedrock ? "bedrock_y" : "y";
        String zCol = isBedrock ? "bedrock_z" : "z";

        String sqlSelect = "SELECT " + xCol + ", " + yCol + ", " + zCol + ", " + worldCol + " FROM fr_holograms WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            boolean needsUpdate = true;

            try (
                PreparedStatement psSelect = conn.prepareStatement(sqlSelect)
            ) {
                psSelect.setString(1, trackNameWS);
                try (ResultSet rs = psSelect.executeQuery()) {
                    if (rs.next()) {
                        double oldX = rs.getDouble(xCol);
                        double oldY = rs.getDouble(yCol);
                        double oldZ = rs.getDouble(zCol);
                        String oldWorld = rs.getString(worldCol);

                        if (
                            oldX == location.getX() &&
                            oldY == location.getY() &&
                            oldZ == location.getZ() &&
                            location.getWorld().getName().equals(oldWorld)
                        ) {
                            needsUpdate = false;
                        }
                    }
                }
            }

            if (!needsUpdate) return false;

            // Update only the columns for the specific type
            String sqlUpdate = "UPDATE fr_holograms SET " +
                worldCol + " = ?, " +
                xCol + " = ?, " +
                yCol + " = ?, " +
                zCol + " = ? " +
                "WHERE LOWER(trackNameWS) = LOWER(?)";

            try (
                PreparedStatement psUpdate = conn.prepareStatement(sqlUpdate)
            ) {
                psUpdate.setString(1, location.getWorld().getName());
                psUpdate.setDouble(2, location.getX());
                psUpdate.setDouble(3, location.getY());
                psUpdate.setDouble(4, location.getZ());
                psUpdate.setString(5, trackNameWS);

                int rows = psUpdate.executeUpdate();
                if (rows > 0) {
                    plugin.getDebugManager().logDatabaseOperation("[FormulaRacing] Leaderboard " + type + " location saved for: " + trackNameWS);
                    return true;
                }

                // Row doesn't exist yet, insert new
                String sqlInsert = isBedrock
                    ? "INSERT INTO fr_holograms (trackNameWS, bedrock_world, bedrock_x, bedrock_y, bedrock_z) VALUES (?, ?, ?, ?, ?)"
                    : "INSERT INTO fr_holograms (trackNameWS, world, x, y, z) VALUES (?, ?, ?, ?, ?)";

                try (
                    PreparedStatement psInsert = conn.prepareStatement(sqlInsert)
                ) {
                    psInsert.setString(1, trackNameWS);
                    psInsert.setString(2, location.getWorld().getName());
                    psInsert.setDouble(3, location.getX());
                    psInsert.setDouble(4, location.getY());
                    psInsert.setDouble(5, location.getZ());

                    return psInsert.executeUpdate() > 0;
                }
            }
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("[FormulaRacing] Erro ao salvar holograma (" + type + "): " + e.getMessage());
            handleSqlError(e);
        }
        return false;
    }

    public synchronized TrackIconData getTrackIconData(String trackName) {
        String trackNameNoSpaces = trackName.replaceAll("\\s+", "");
        String sql =
            "SELECT icon_name, icon_amount, icon_meta FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameNoSpaces);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String iconName = rs.getString("icon_name");
                        int amount = rs.getInt("icon_amount");
                        if (amount < 1) amount = 1;
                        String meta = rs.getString("icon_meta");
                        return new TrackIconData(iconName != null ? iconName : "PAPER", amount, meta);
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return new TrackIconData("PAPER", 1, null);
    }

    public static class TrackIconData {
        private final String materialName;
        private final int amount;
        private final String meta;

        public TrackIconData(String materialName, int amount, String meta) {
            this.materialName = materialName;
            this.amount = amount;
            this.meta = meta;
        }

        public String getMaterialName() { return materialName; }
        public int getAmount() { return amount; }
        public String getMeta() { return meta; }

        /**
         * Builds the ItemStack for this track icon, applying material, amount
         * and the parsed meta (e.g. level=2, custom_model_data=42).
         */
        public ItemStack toItemStack() {
            return toItemStack(null, null);
        }

        /**
         * Builds the icon and applies the given display name/lore on the same
         * {@link ItemMeta} as the block-state props (e.g. LIGHT level). Setting the
         * block state resets item deviations on 1.20.5+, so the name/lore must be set
         * after it — doing everything in one pass avoids losing the level on a later
         * getItemMeta()/setItemMeta() round-trip.
         *
         * <p>Brackets are parsed with the same syntax vanilla {@code /give} accepts
         * (see {@link ItemComponentParser}), so any data component or block state
         * property the item supports works here.
         *
         * <p>A stored meta that the server no longer accepts (icon configured before
         * an update, or a component that changed) degrades to the plain material
         * instead of propagating an exception: one broken track must not take down
         * the whole menu. {@code /te icon} rejects bad input up front, so this only
         * covers data that was already saved.
         */
        public ItemStack toItemStack(String displayName, java.util.List<String> lore) {
            Material mat;
            try {
                mat = Material.valueOf(materialName.toUpperCase());
            } catch (Exception e) {
                mat = Material.PAPER;
            }
            try {
                return ItemComponentParser.build(mat, amount, meta, displayName, lore);
            } catch (ItemComponentParser.ParseException | LinkageError e) {
                // LinkageError covers NoSuchMethodError from a mismatched Gson/API
                // signature: catching it here keeps one bad icon from taking down the
                // whole menu (an Error would otherwise escape and break the task).
                ItemStack fallback = new ItemStack(mat, Math.max(1, amount));
                if (displayName != null || lore != null) {
                    ItemMeta fallbackMeta = fallback.getItemMeta();
                    if (fallbackMeta != null) {
                        if (displayName != null) {
                            fallbackMeta.setDisplayName(displayName);
                        }
                        if (lore != null) {
                            fallbackMeta.setLore(lore);
                        }
                        fallback.setItemMeta(fallbackMeta);
                    }
                }
                return fallback;
            }
        }
    }

    public DatabaseType getDatabaseType() {
        return this.databaseType;
    }

    /**
     * Migration: adds bedrock_world, bedrock_x, bedrock_y, bedrock_z columns
     * to fr_holograms table if they don't exist (for older databases).
     */
    private static void migrateHologramTable(Statement stmt) {
        String[] bedrockColumns = {"bedrock_world", "bedrock_x", "bedrock_y", "bedrock_z"};
        for (String col : bedrockColumns) {
            try {
                stmt.executeUpdate("ALTER TABLE fr_holograms ADD COLUMN " + col + (col.equals("bedrock_world") ? " TEXT" : " REAL"));
            } catch (SQLException ignored) {
                // Column already exists – ignore
            }
        }
    }

    public synchronized Location getHologramLocation(String trackName) {
        return getHologramLocation(trackName, "java");
    }

    public synchronized Location getHologramLocation(String trackName, String type) {
        if (trackName == null) return null;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        boolean isBedrock = "bedrock".equalsIgnoreCase(type);
        String sql = isBedrock
            ? "SELECT bedrock_world AS world, bedrock_x AS x, bedrock_y AS y, bedrock_z AS z FROM fr_holograms WHERE LOWER(trackNameWS) = LOWER(?)"
            : "SELECT world, x, y, z FROM fr_holograms WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String worldName = rs.getString("world");
                        if (worldName == null) return null;
                        World world = Bukkit.getWorld(worldName);
                        if (world == null) return null;
                        return new Location(
                            world,
                            rs.getDouble("x"),
                            rs.getDouble("y"),
                            rs.getDouble("z")
                        );
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized boolean isHologramEnabled(String trackName, String type) {
        if (trackName == null) return true;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String column = type.equalsIgnoreCase("bedrock") ? "bedrock_enabled" : "java_enabled";
        String sql = "SELECT " + column + " FROM fr_holograms WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt(column) == 1;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return true; // default enabled
    }

    public synchronized void setHologramEnabled(String trackName, String type, boolean enabled) {
        if (trackName == null) return;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String column = type.equalsIgnoreCase("bedrock") ? "bedrock_enabled" : "java_enabled";
        String sql = "INSERT INTO fr_holograms (trackNameWS, " + column + ") VALUES (?, ?) " +
                     "ON CONFLICT(trackNameWS) DO UPDATE SET " + column + " = excluded." + column;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setInt(2, enabled ? 1 : 0);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    // ── ELO (ranked duels) ────────────────────────────────────────────────────

    public synchronized Map<String, Object> getEloRecord(UUID uuid) {
        Map<String, Object> row = new HashMap<>();
        row.put("elo", 1200);
        row.put("wins", 0);
        row.put("losses", 0);
        if (uuid == null) return row;
        String sql = "SELECT elo, wins, losses FROM fr_duel_elo WHERE uuid = ?";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    row.put("elo", rs.getInt("elo"));
                    row.put("wins", rs.getInt("wins"));
                    row.put("losses", rs.getInt("losses"));
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return row;
    }

    public synchronized int getElo(UUID uuid) {
        if (uuid == null) return 1200;
        String sql = "SELECT elo FROM fr_duel_elo WHERE uuid = ?";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt("elo");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return 1200;
    }

    public synchronized void setElo(UUID uuid, int elo, boolean won) {
        if (uuid == null) return;
        String sql =
            "INSERT INTO fr_duel_elo (uuid, elo, wins, losses) VALUES (?, ?, ?, ?) " +
            "ON CONFLICT(uuid) DO UPDATE SET " +
            "elo = excluded.elo, " +
            "wins = wins + excluded.wins, " +
            "losses = losses + excluded.losses";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, uuid.toString());
            ps.setInt(2, elo);
            ps.setInt(3, won ? 1 : 0);
            ps.setInt(4, won ? 0 : 1);
            ps.executeUpdate();
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public synchronized List<Map<String, Object>> getEloLeaderboard(int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        String sql =
            "SELECT uuid, elo, wins, losses FROM fr_duel_elo ORDER BY elo DESC LIMIT ?";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setInt(1, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new HashMap<>();
                    row.put("uuid", rs.getString("uuid"));
                    row.put("elo", rs.getInt("elo"));
                    row.put("wins", rs.getInt("wins"));
                    row.put("losses", rs.getInt("losses"));
                    result.add(row);
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return result;
    }

    public synchronized List<Map<String, Object>> getRecentDuelsForPlayer(String uuid, int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        String sql =
            "SELECT d.id, d.owner, d.trackNameWS, d.started_in, d.finished_in, d.laps, d.state, d.winner, p.players " +
            "FROM fr_timetrial_duels d LEFT JOIN fr_timetrial_duel_players p ON p.duel_id = d.id " +
            "WHERE d.owner = ? OR p.players LIKE ? ORDER BY d.id DESC LIMIT ?";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, uuid);
            ps.setString(2, "%" + uuid + "%");
            ps.setInt(3, Math.max(1, Math.min(limit, 100)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new HashMap<>();
                    row.put("id", rs.getInt("id"));
                    row.put("owner", rs.getString("owner"));
                    row.put("track", rs.getString("trackNameWS"));
                    row.put("started", String.valueOf(rs.getObject("started_in")));
                    Object finished = rs.getObject("finished_in");
                    row.put("finished", finished == null ? null : String.valueOf(finished));
                    row.put("laps", rs.getInt("laps"));
                    row.put("state", rs.getString("state"));
                    row.put("winner", rs.getString("winner"));
                    row.put("players", rs.getString("players"));
                    result.add(row);
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return result;
    }

    public synchronized void setStepHigh(
        String trackNameWS,
        double stepHeight
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, stepHeight) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET stepHeight = excluded.stepHeight";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, trackNameWS);
                stmt.setDouble(2, stepHeight);
                stmt.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized Double getStepHigh(String trackNameWS) {
        String sql =
            "SELECT stepHeight FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("stepHeight");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public synchronized void setDefaultSlipperiness(
        String trackNameWS,
        double value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, defaultSlipperiness) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET defaultSlipperiness = excluded.defaultSlipperiness";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setFallDamage(String trackNameWS, boolean value) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, fallDamage) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET fallDamage = excluded.fallDamage";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setWaterElevation(
        String trackNameWS,
        boolean value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, waterElevation) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET waterElevation = excluded.waterElevation";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setJumpForce(String trackNameWS, double value) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, jumpForce) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET jumpForce = excluded.jumpForce";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setGravity(String trackNameWS, double value) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, gravity) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET gravity = excluded.gravity";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setYawAcceleration(
        String trackNameWS,
        double value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, yawAcceleration) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET yawAcceleration = excluded.yawAcceleration";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setForwardAcceleration(
        String trackNameWS,
        double value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, forwardAcceleration) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET forwardAcceleration = excluded.forwardAcceleration";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setBackwardAcceleration(
        String trackNameWS,
        double value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, backwardAcceleration) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET backwardAcceleration = excluded.backwardAcceleration";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    /* =======================================================
           MÉTODOS DE ESCRITA (SETTERS) E RESET
======================================================= */

    public synchronized void setTurningForwardAcceleration(
        String trackNameWS,
        double value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, turningForwardAcceleration) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET turningForwardAcceleration = excluded.turningForwardAcceleration";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setAllowAccelerationStacking(
        String trackNameWS,
        boolean value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, allowAccelerationStacking) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET allowAccelerationStacking = excluded.allowAccelerationStacking";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setUnderwaterControl(
        String trackNameWS,
        boolean value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, underwaterControl) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET underwaterControl = excluded.underwaterControl";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setSurfaceWaterControl(
        String trackNameWS,
        boolean value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, surfaceWaterControl) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET surfaceWaterControl = excluded.surfaceWaterControl";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setCoyoteTime(String trackNameWS, int value) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, coyoteTime) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET coyoteTime = excluded.coyoteTime";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setInt(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setWaterJumping(
        String trackNameWS,
        boolean value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, waterJumping) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET waterJumping = excluded.waterJumping";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setSwimForce(String trackNameWS, double value) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, swimForce) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET swimForce = excluded.swimForce";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setCollisionMode(String trackNameWS, int value) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, collisionMode) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET collisionMode = excluded.collisionMode";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setInt(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setAirStepping(String trackNameWS, boolean value) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, airStepping) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET airStepping = excluded.airStepping";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setTenStepInterpolation(
        String trackNameWS,
        boolean value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, tenStepInterpolation) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET tenStepInterpolation = excluded.tenStepInterpolation";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setBoolean(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void resetBoatUtilsSettings(String trackNameWS) {
        trackNameWS = trackNameWS.toLowerCase();
        final String sql = """
            UPDATE fr_boatutils SET
                stepHeight = 0.0, defaultSlipperiness = 0.6, fallDamage = TRUE, waterElevation = FALSE,
                airControl = FALSE, jumpForce = 0.0, gravity = -0.03999999910593033, yawAcceleration = 1.0,
                forwardAcceleration = 0.04, backwardAcceleration = 0.005, turningForwardAcceleration = 0.005,
                allowAccelerationStacking = TRUE, underwaterControl = FALSE, surfaceWaterControl = FALSE,
                coyoteTime = 0, waterJumping = FALSE, swimForce = 0.0, collisionMode = 0, airStepping = FALSE,
                tenStepInterpolation = FALSE, collisionResolution = 5, customSlipperiness = NULL, perBlockSetting = NULL,
                walltapMultiplier = 0.0, jumps = 1, scale = 1.0, stepUpSlipperiness = 1.0,
                fixDoubleWaterElevation = FALSE, lateralSlipperiness = 1.0, brakeSlipperiness = 1.0,
                multiStepping = FALSE, maxSpeed = -1.0, maxSpeedResistance = 0.0, honeyCompatibility = FALSE,
                collisionFilter = NULL
            WHERE trackNameWS = ?
            """;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            handleSqlError(e);
        }
    }

    /* =======================================================
           MÉTODOS DE CONFIGURAÇÃO GERAL (BOAT UTILS)
======================================================= */

    public synchronized boolean replaceAllBoatUtilsSettings(
        String trackNameWS,
        float stepHeight,
        float defaultSlipperiness,
        boolean fallDamage,
        boolean waterElevation,
        boolean airControl,
        float jumpForce,
        double gravity,
        float yawAcceleration,
        float forwardAcceleration,
        float backwardAcceleration,
        float turningForwardAcceleration,
        boolean allowAccelerationStacking,
        boolean underwaterControl,
        boolean surfaceWaterControl,
        int coyoteTime,
        boolean waterJumping,
        float swimForce,
        int collisionMode,
        boolean airStepping,
        boolean tenStepInterpolation,
        int collisionResolution,
        String customSlipperiness,
        String perBlockSetting,
        float walltapMultiplier,
        int jumps,
        float scale,
        float stepUpSlipperiness,
        boolean fixDoubleWaterElevation,
        float lateralSlipperiness,
        float brakeSlipperiness,
        boolean multiStepping,
        float maxSpeed,
        float maxSpeedResistance,
        boolean honeyCompatibility
    ) {
        trackNameWS = trackNameWS.toLowerCase();
        final String sql = """
            INSERT INTO fr_boatutils (
                trackNameWS, stepHeight, defaultSlipperiness, fallDamage, waterElevation, airControl,
                jumpForce, gravity, yawAcceleration, forwardAcceleration, backwardAcceleration,
                turningForwardAcceleration, allowAccelerationStacking, underwaterControl, surfaceWaterControl,
                coyoteTime, waterJumping, swimForce, collisionMode, airStepping, tenStepInterpolation,
                collisionResolution, customSlipperiness, perBlockSetting,
                walltapMultiplier, jumps, scale, stepUpSlipperiness, fixDoubleWaterElevation,
                lateralSlipperiness, brakeSlipperiness, multiStepping, maxSpeed, maxSpeedResistance,
                honeyCompatibility
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(trackNameWS) DO UPDATE SET
                stepHeight = excluded.stepHeight, defaultSlipperiness = excluded.defaultSlipperiness,
                fallDamage = excluded.fallDamage, waterElevation = excluded.waterElevation,
                airControl = excluded.airControl, jumpForce = excluded.jumpForce, gravity = excluded.gravity,
                yawAcceleration = excluded.yawAcceleration, forwardAcceleration = excluded.forwardAcceleration,
                backwardAcceleration = excluded.backwardAcceleration, turningForwardAcceleration = excluded.turningForwardAcceleration,
                allowAccelerationStacking = excluded.allowAccelerationStacking, underwaterControl = excluded.underwaterControl,
                surfaceWaterControl = excluded.surfaceWaterControl, coyoteTime = excluded.coyoteTime,
                waterJumping = excluded.waterJumping, swimForce = excluded.swimForce, collisionMode = excluded.collisionMode,
                airStepping = excluded.airStepping, tenStepInterpolation = excluded.tenStepInterpolation,
                collisionResolution = excluded.collisionResolution, customSlipperiness = excluded.customSlipperiness,
                perBlockSetting = excluded.perBlockSetting,
                walltapMultiplier = excluded.walltapMultiplier, jumps = excluded.jumps, scale = excluded.scale,
                stepUpSlipperiness = excluded.stepUpSlipperiness, fixDoubleWaterElevation = excluded.fixDoubleWaterElevation,
                lateralSlipperiness = excluded.lateralSlipperiness, brakeSlipperiness = excluded.brakeSlipperiness,
                multiStepping = excluded.multiStepping, maxSpeed = excluded.maxSpeed,
                maxSpeedResistance = excluded.maxSpeedResistance, honeyCompatibility = excluded.honeyCompatibility;
            """;

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int i = 1;
                ps.setString(i++, trackNameWS);
                ps.setFloat(i++, stepHeight);
                ps.setFloat(i++, defaultSlipperiness);
                ps.setBoolean(i++, fallDamage);
                ps.setBoolean(i++, waterElevation);
                ps.setBoolean(i++, airControl);
                ps.setFloat(i++, jumpForce);
                ps.setDouble(i++, gravity);
                ps.setFloat(i++, yawAcceleration);
                ps.setFloat(i++, forwardAcceleration);
                ps.setFloat(i++, backwardAcceleration);
                ps.setFloat(i++, turningForwardAcceleration);
                ps.setBoolean(i++, allowAccelerationStacking);
                ps.setBoolean(i++, underwaterControl);
                ps.setBoolean(i++, surfaceWaterControl);
                ps.setInt(i++, coyoteTime);
                ps.setBoolean(i++, waterJumping);
                ps.setFloat(i++, swimForce);
                ps.setInt(i++, collisionMode);
                ps.setBoolean(i++, airStepping);
                ps.setBoolean(i++, tenStepInterpolation);
                ps.setInt(i++, collisionResolution);
                ps.setString(i++, customSlipperiness);
                ps.setString(i++, perBlockSetting);
                ps.setFloat(i++, walltapMultiplier);
                ps.setInt(i++, jumps);
                ps.setFloat(i++, scale);
                ps.setFloat(i++, stepUpSlipperiness);
                ps.setBoolean(i++, fixDoubleWaterElevation);
                ps.setFloat(i++, lateralSlipperiness);
                ps.setFloat(i++, brakeSlipperiness);
                ps.setBoolean(i++, multiStepping);
                ps.setFloat(i++, maxSpeed);
                ps.setFloat(i++, maxSpeedResistance);
                ps.setBoolean(i++, honeyCompatibility);
                ps.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            handleSqlError(e);
        }
        return false;
    }

    public synchronized void applyGroupModeValues(
        String trackNameWS,
        float stepHeight,
        float defaultSlipperiness,
        boolean fallDamage,
        boolean waterElevation,
        boolean airControl,
        Float jumpForce
    ) {
        trackNameWS = trackNameWS.toLowerCase();
        setStepHigh(trackNameWS, stepHeight);
        setDefaultSlipperiness(trackNameWS, defaultSlipperiness);
        setFallDamage(trackNameWS, fallDamage);
        setWaterElevation(trackNameWS, waterElevation);
        setAirControl(trackNameWS, airControl);
        if (jumpForce != null) {
            setJumpForce(trackNameWS, jumpForce);
        }
    }

    public synchronized void setCollisionResolution(
        String trackNameWS,
        int value
    ) {
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, collisionResolution) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET collisionResolution = excluded.collisionResolution;";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setInt(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized void setWalltapMultiplier(String trackNameWS, float value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, walltapMultiplier) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET walltapMultiplier = excluded.walltapMultiplier;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setFloat(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir walltapMultiplier para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setJumps(String trackNameWS, int value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, jumps) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET jumps = excluded.jumps;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setInt(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir jumps para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setScale(String trackNameWS, float value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, scale) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET scale = excluded.scale;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setFloat(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir scale para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setStepUpSlipperiness(String trackNameWS, float value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, stepUpSlipperiness) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET stepUpSlipperiness = excluded.stepUpSlipperiness;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setFloat(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir stepUpSlipperiness para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setFixDoubleWaterElevation(String trackNameWS, boolean value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, fixDoubleWaterElevation) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET fixDoubleWaterElevation = excluded.fixDoubleWaterElevation;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setBoolean(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir fixDoubleWaterElevation para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setLateralSlipperiness(String trackNameWS, float value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, lateralSlipperiness) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET lateralSlipperiness = excluded.lateralSlipperiness;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setFloat(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir lateralSlipperiness para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setBrakeSlipperiness(String trackNameWS, float value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, brakeSlipperiness) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET brakeSlipperiness = excluded.brakeSlipperiness;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setFloat(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir brakeSlipperiness para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setMultiStepping(String trackNameWS, boolean value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, multiStepping) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET multiStepping = excluded.multiStepping;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setBoolean(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir multiStepping para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setMaxSpeed(String trackNameWS, float value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, maxSpeed) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET maxSpeed = excluded.maxSpeed;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setFloat(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir maxSpeed para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setMaxSpeedResistance(String trackNameWS, float value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, maxSpeedResistance) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET maxSpeedResistance = excluded.maxSpeedResistance;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setFloat(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir maxSpeedResistance para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setHoneyCompatibility(String trackNameWS, boolean value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, honeyCompatibility) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET honeyCompatibility = excluded.honeyCompatibility;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setBoolean(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir honeyCompatibility para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized void setCollisionFilter(String trackNameWS, String value) {
        String sql = "INSERT INTO fr_boatutils (trackNameWS, collisionFilter) VALUES (?, ?) ON CONFLICT(trackNameWS) DO UPDATE SET collisionFilter = excluded.collisionFilter;";
        try (Connection conn = getOrConnect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, trackNameWS);
            ps.setString(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getDebugManager().logDatabaseOperation("Erro ao definir collisionFilter para " + trackNameWS + ": " + e.getMessage());
            handleSqlError(e);
        }
    }

    public synchronized Double getDefaultSlipperiness(String trackNameWS) {
        String sql =
            "SELECT defaultSlipperiness FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("defaultSlipperiness");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getFallDamage(String trackNameWS) {
        String sql =
            "SELECT fallDamage FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("fallDamage");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getWaterElevation(String trackNameWS) {
        String sql =
            "SELECT waterElevation FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("waterElevation");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Double getJumpForce(String trackNameWS) {
        String sql = "SELECT jumpForce FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("jumpForce");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation("Database error: " + e.getMessage());
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Double getGravity(String trackNameWS) {
        String sql = "SELECT gravity FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("gravity");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar gravidade para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Double getYawAcceleration(String trackNameWS) {
        String sql =
            "SELECT yawAcceleration FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("yawAcceleration");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar aceleração de yaw para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Double getForwardAcceleration(String trackNameWS) {
        String sql =
            "SELECT forwardAcceleration FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("forwardAcceleration");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar aceleração frontal para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    /* =======================================================
           MÉTODOS DE FÍSICA E DUELO (CORRIGIDOS)
======================================================= */

    public synchronized Double getBackwardAcceleration(String trackNameWS) {
        String sql =
            "SELECT backwardAcceleration FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("backwardAcceleration");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar aceleração traseira para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Double getTurningForwardAcceleration(
        String trackNameWS
    ) {
        String sql =
            "SELECT turningForwardAcceleration FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble(
                        "turningForwardAcceleration"
                    );
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar aceleração de giro frontal para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getAllowAccelerationStacking(
        String trackNameWS
    ) {
        String sql =
            "SELECT allowAccelerationStacking FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean(
                        "allowAccelerationStacking"
                    );
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar empilhamento de aceleração para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getUnderwaterControl(String trackNameWS) {
        String sql =
            "SELECT underwaterControl FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("underwaterControl");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar controle subaquático para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Integer getCoyoteTime(String trackNameWS) {
        String sql =
            "SELECT coyoteTime FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getInt("coyoteTime");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar coyote time para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getWaterJumping(String trackNameWS) {
        String sql =
            "SELECT waterJumping FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("waterJumping");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar pulo na água para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Double getSwimForce(String trackNameWS) {
        String sql = "SELECT swimForce FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getDouble("swimForce");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar força de nado para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized List<Player> getPlayersInDuel(int duelId) {
        List<Player> players = new ArrayList<>();
        String sql =
            "SELECT players FROM fr_timetrial_duel_players WHERE duel_id = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, duelId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String uuidString = rs.getString("players");
                        if (uuidString != null && !uuidString.isEmpty()) {
                            String[] uuids = uuidString.split(",");
                            for (String uuidStr : uuids) {
                                try {
                                    Player p = Bukkit.getPlayer(
                                        UUID.fromString(uuidStr.trim())
                                    );
                                    if (p != null) players.add(p);
                                } catch (IllegalArgumentException ignored) {}
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "Erro ao buscar jogadores do duelo " +
                        duelId +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return players;
    }

    /* =======================================================
           MÉTODOS DE DUELO E BOAT UTILS
======================================================= */

    public synchronized void createDuel(
        Player owner,
        List<Player> participants,
        String trackNameWS,
        int laps,
        int timeLimit,
        boolean lonely
    ) {
        String sqlDuel =
            "INSERT INTO fr_timetrial_duels (owner, trackNameWS, laps, time_limit, lonely, state ) VALUES (?, ?, ?, ?, ?, 'STARTED')";
        String sqlPlayers =
            "INSERT INTO fr_timetrial_duel_players (duel_id, players) VALUES (?, ?)";

        String playersString = participants
            .stream()
            .map(p -> p.getUniqueId().toString())
            .reduce((a, b) -> a + "," + b)
            .orElse("");

        try {
            Connection conn = getOrConnect();
            // Transaction: Disable auto-commit
            conn.setAutoCommit(false);

            try (
                PreparedStatement psDuel = conn.prepareStatement(
                    sqlDuel,
                    Statement.RETURN_GENERATED_KEYS
                )
            ) {
                psDuel.setString(1, owner.getUniqueId().toString());
                psDuel.setString(2, trackNameWS);
                psDuel.setInt(3, laps);
                psDuel.setDouble(4, (double) timeLimit);
                psDuel.setBoolean(5, lonely);

                psDuel.executeUpdate();

                try (ResultSet rs = psDuel.getGeneratedKeys()) {
                    if (rs.next()) {
                        int duelId = rs.getInt(1);
                        try (
                            PreparedStatement psPlayers = conn.prepareStatement(
                                sqlPlayers
                            )
                        ) {
                            psPlayers.setInt(1, duelId);
                            psPlayers.setString(2, playersString);
                            psPlayers.executeUpdate();
                        }
                    }
                }
                conn.commit();
            } catch (SQLException e) {
                if (conn != null) conn.rollback();
                throw e;
            } finally {
                if (conn != null && !conn.isClosed()) conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao registrar duelo: " + e.getMessage()
                );
            handleSqlError(e);
        }
    }

    public synchronized Integer getCollisionMode(String trackNameWS) {
        String sql =
            "SELECT collisionMode FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getInt("collisionMode");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar modo de colisão para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getAirStepping(String trackNameWS) {
        String sql =
            "SELECT airStepping FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("airStepping");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar air stepping para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getTenStepInterpolation(String trackNameWS) {
        String sql =
            "SELECT tenStepInterpolation FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("tenStepInterpolation");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar interpolação de 10 passos para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Integer getCollisionResolution(String trackNameWS) {
        String sql =
            "SELECT collisionResolution FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getInt("collisionResolution");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar resolução de colisão para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized String getPerBlockSetting(String trackNameWS) {
        String sql =
            "SELECT perBlockSetting FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getString("perBlockSetting");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar configuração por bloco para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Boolean getSurfaceWaterControl(String trackNameWS) {
        String sql =
            "SELECT surfaceWaterControl FROM fr_boatutils WHERE trackNameWS = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBoolean("surfaceWaterControl");
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar controle de água na superfície para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized Integer getPlayerTimeId(
        String trackNameWS,
        UUID playerUUID,
        double bestTime
    ) throws SQLException {
        String sql =
            "SELECT id FROM fr_player_times WHERE LOWER(trackNameWS) = LOWER(?) AND player_uuid = ? AND bestTime = ? LIMIT 1";

        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, trackNameWS.replaceAll("\\s+", ""));
            stmt.setString(2, playerUUID.toString());
            stmt.setDouble(3, bestTime);

            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt("id");
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
        return null;
    }

    public synchronized boolean isBoatUtilsExclusive(String trackNameWS) {
        String trackNameNormalized = trackNameWS.replaceAll("\\s+", "");
        final String sql =
            "SELECT 1 FROM fr_boatutils WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameNormalized);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return false;
    }

    public synchronized Map<String, Object> getBoatUtilsRaw(
        String trackNameWS
    ) {
        // ✅ Remove spaces from track name for normalization
        String trackNameNormalized = trackNameWS.replaceAll("\\s+", "");
        final String sql =
            "SELECT * FROM fr_boatutils WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameNormalized);

                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;

                    Map<String, Object> map = new HashMap<>();
                    map.put("trackNameWS", rs.getString("trackNameWS"));
                    map.put("stepHeight", rs.getFloat("stepHeight"));
                    map.put(
                        "defaultSlipperiness",
                        rs.getFloat("defaultSlipperiness")
                    );
                    map.put("fallDamage", rs.getBoolean("fallDamage"));
                    map.put("waterElevation", rs.getBoolean("waterElevation"));
                    map.put("airControl", rs.getBoolean("airControl"));
                    map.put("jumpForce", rs.getFloat("jumpForce"));
                    map.put("gravity", rs.getDouble("gravity"));
                    map.put("yawAcceleration", rs.getFloat("yawAcceleration"));
                    map.put(
                        "forwardAcceleration",
                        rs.getFloat("forwardAcceleration")
                    );
                    map.put(
                        "backwardAcceleration",
                        rs.getFloat("backwardAcceleration")
                    );
                    map.put(
                        "turningForwardAcceleration",
                        rs.getFloat("turningForwardAcceleration")
                    );
                    map.put(
                        "allowAccelerationStacking",
                        rs.getBoolean("allowAccelerationStacking")
                    );
                    map.put(
                        "underwaterControl",
                        rs.getBoolean("underwaterControl")
                    );
                    map.put(
                        "surfaceWaterControl",
                        rs.getBoolean("surfaceWaterControl")
                    );
                    map.put("coyoteTime", rs.getInt("coyoteTime"));
                    map.put("waterJumping", rs.getBoolean("waterJumping"));
                    map.put("swimForce", rs.getFloat("swimForce"));
                    map.put("collisionMode", rs.getInt("collisionMode"));
                    map.put("airStepping", rs.getBoolean("airStepping"));
                    map.put(
                        "tenStepInterpolation",
                        rs.getBoolean("tenStepInterpolation")
                    );
                    map.put(
                        "collisionResolution",
                        rs.getInt("collisionResolution")
                    );
                    map.put(
                        "customSlipperiness",
                        rs.getString("customSlipperiness")
                    );
                    map.put("perBlockSetting", rs.getString("perBlockSetting"));
                    map.put("walltapMultiplier", rs.getFloat("walltapMultiplier"));
                    map.put("jumps", rs.getInt("jumps"));
                    map.put("scale", rs.getFloat("scale"));
                    map.put("stepUpSlipperiness", rs.getFloat("stepUpSlipperiness"));
                    map.put("fixDoubleWaterElevation", rs.getBoolean("fixDoubleWaterElevation"));
                    map.put("lateralSlipperiness", rs.getFloat("lateralSlipperiness"));
                    map.put("brakeSlipperiness", rs.getFloat("brakeSlipperiness"));
                    map.put("multiStepping", rs.getBoolean("multiStepping"));
                    map.put("maxSpeed", rs.getFloat("maxSpeed"));
                    map.put("maxSpeedResistance", rs.getFloat("maxSpeedResistance"));
                    map.put("honeyCompatibility", rs.getBoolean("honeyCompatibility"));
                    map.put("collisionFilter", rs.getString("collisionFilter"));

                    return map;
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao buscar boat utils brutos para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    public synchronized void setPerBlockSetting(
        String trackNameWS,
        String value
    ) {
        trackNameWS = trackNameWS.toLowerCase();
        String sql =
            "INSERT INTO fr_boatutils (trackNameWS, perBlockSetting) VALUES (?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET perBlockSetting = excluded.perBlockSetting";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setString(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao definir configuração por bloco para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    public synchronized boolean trackHaveBoatUtils(String trackNameWS) {
        // ✅ Remove spaces from track name for normalization
        String trackNameNormalized = trackNameWS.replaceAll("\\s+", "");
        final String sql =
            "SELECT * FROM fr_boatutils WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameNormalized);

                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return false;

                    boolean modified = false;

                    // Value comparisons
                    if (
                        rs.getFloat("stepHeight") !=
                        BoatUtilsVanillaValues.STEP_HEIGHT
                    ) modified = true;
                    if (
                        rs.getFloat("defaultSlipperiness") !=
                        BoatUtilsVanillaValues.DEFAULT_SLIPPERINESS
                    ) modified = true;
                    if (
                        rs.getBoolean("fallDamage") !=
                        BoatUtilsVanillaValues.FALL_DAMAGE
                    ) modified = true;
                    if (
                        rs.getBoolean("waterElevation") !=
                        BoatUtilsVanillaValues.WATER_ELEVATION
                    ) modified = true;
                    if (
                        rs.getBoolean("airControl") !=
                        BoatUtilsVanillaValues.AIR_CONTROL
                    ) modified = true;
                    if (
                        rs.getFloat("jumpForce") !=
                        BoatUtilsVanillaValues.JUMP_FORCE
                    ) modified = true;
                    if (
                        rs.getDouble("gravity") !=
                        BoatUtilsVanillaValues.GRAVITY
                    ) modified = true;
                    if (
                        rs.getFloat("yawAcceleration") !=
                        BoatUtilsVanillaValues.YAW_ACCEL
                    ) modified = true;
                    if (
                        rs.getFloat("forwardAcceleration") !=
                        BoatUtilsVanillaValues.FORWARD_ACCEL
                    ) modified = true;
                    if (
                        rs.getFloat("backwardAcceleration") !=
                        BoatUtilsVanillaValues.BACKWARD_ACCEL
                    ) modified = true;
                    if (
                        rs.getFloat("turningForwardAcceleration") !=
                        BoatUtilsVanillaValues.TURN_FORWARD_ACCEL
                    ) modified = true;
                    if (
                        rs.getBoolean("allowAccelerationStacking") !=
                        BoatUtilsVanillaValues.ALLOW_ACCEL_STACKING
                    ) modified = true;
                    if (
                        rs.getBoolean("underwaterControl") !=
                        BoatUtilsVanillaValues.UNDERWATER_CONTROL
                    ) modified = true;
                    if (
                        rs.getBoolean("surfaceWaterControl") !=
                        BoatUtilsVanillaValues.SURFACE_WATER_CONTROL
                    ) modified = true;
                    if (
                        rs.getInt("coyoteTime") !=
                        BoatUtilsVanillaValues.COYOTE_TIME
                    ) modified = true;
                    if (
                        rs.getBoolean("waterJumping") !=
                        BoatUtilsVanillaValues.WATER_JUMPING
                    ) modified = true;
                    if (
                        rs.getFloat("swimForce") !=
                        BoatUtilsVanillaValues.SWIM_FORCE
                    ) modified = true;
                    if (
                        rs.getInt("collisionMode") !=
                        BoatUtilsVanillaValues.COLLISION_MODE
                    ) modified = true;
                    if (
                        rs.getBoolean("airStepping") !=
                        BoatUtilsVanillaValues.AIR_STEPPING
                    ) modified = true;
                    if (
                        rs.getBoolean("tenStepInterpolation") !=
                        BoatUtilsVanillaValues.TEN_STEP_INTERPOLATION
                    ) modified = true;
                    if (
                        rs.getInt("collisionResolution") !=
                        BoatUtilsVanillaValues.COLLISION_RESOLUTION
                    ) modified = true;

                    if (
                        !Objects.equals(
                            rs.getString("customSlipperiness"),
                            BoatUtilsVanillaValues.CUSTOM_SLIPPERINESS
                        )
                    ) modified = true;
                    if (
                        !Objects.equals(
                            rs.getString("perBlockSetting"),
                            BoatUtilsVanillaValues.PER_BLOCK_SETTING
                        )
                    ) modified = true;
                    if (
                        rs.getFloat("walltapMultiplier") !=
                        BoatUtilsVanillaValues.WALLTAP_MULTIPLIER
                    ) modified = true;
                    if (
                        rs.getInt("jumps") !=
                        BoatUtilsVanillaValues.JUMPS
                    ) modified = true;
                    if (
                        rs.getFloat("scale") !=
                        BoatUtilsVanillaValues.SCALE
                    ) modified = true;
                    if (
                        rs.getFloat("stepUpSlipperiness") !=
                        BoatUtilsVanillaValues.STEP_UP_SLIPPERINESS
                    ) modified = true;
                    if (
                        rs.getBoolean("fixDoubleWaterElevation") !=
                        BoatUtilsVanillaValues.FIX_DOUBLE_WATER_ELEVATION
                    ) modified = true;
                    if (
                        rs.getFloat("lateralSlipperiness") !=
                        BoatUtilsVanillaValues.LATERAL_SLIPPERINESS
                    ) modified = true;
                    if (
                        rs.getFloat("brakeSlipperiness") !=
                        BoatUtilsVanillaValues.BRAKE_SLIPPERINESS
                    ) modified = true;
                    if (
                        rs.getBoolean("multiStepping") !=
                        BoatUtilsVanillaValues.MULTI_STEPPING
                    ) modified = true;
                    if (
                        rs.getFloat("maxSpeed") !=
                        BoatUtilsVanillaValues.MAX_SPEED
                    ) modified = true;
                    if (
                        rs.getFloat("maxSpeedResistance") !=
                        BoatUtilsVanillaValues.MAX_SPEED_RESISTANCE
                    ) modified = true;
                    if (
                        rs.getBoolean("honeyCompatibility") !=
                        BoatUtilsVanillaValues.HONEY_COMPATIBILITY
                    ) modified = true;
                    if (
                        !Objects.equals(
                            rs.getString("collisionFilter"),
                            BoatUtilsVanillaValues.COLLISION_FILTER
                        )
                    ) modified = true;

                    return modified;
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDatabaseOperation(
                    "Erro ao verificar se pista " +
                        trackNameWS +
                        " tem boat utils: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return false;
    }

    public synchronized List<UUID> getActivePlayersInDuel(int duelId) {
        List<UUID> activePlayers = new ArrayList<>();
        String sql =
            "SELECT players FROM fr_timetrial_duel_players WHERE duel_id = ?";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, duelId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String playersStr = rs.getString("players");
                        if (playersStr != null && !playersStr.isEmpty()) {
                            for (String s : playersStr.split(",")) {
                                activePlayers.add(UUID.fromString(s.trim()));
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "Erro ao buscar jogadores ativos no duelo " +
                        duelId +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return activePlayers;
    }

    public synchronized int getActiveDuelId(UUID uuid) {
        String uuidTarget = uuid.toString();

        // The query now checks if the UUID is at the start, middle (between commas) or end of the string
        // This prevents "uuid1" from being confused with "uuid10" (if the names were simple)
        String sqlFinal =
            "SELECT d.id FROM fr_timetrial_duel_players p " +
            "JOIN fr_timetrial_duels d ON p.duel_id = d.id " +
            "WHERE (p.players = ? " + // If it is the only UUID
            "OR p.players LIKE ? " + // If at the start: 'uuid,%'
            "OR p.players LIKE ? " + // If at the end: '%,uuid'
            "OR p.players LIKE ?) " + // If in the middle: '%,uuid,%'
            "AND d.state = 'STARTED' LIMIT 1";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sqlFinal)) {
                ps.setString(1, uuidTarget);
                ps.setString(2, uuidTarget + ",%");
                ps.setString(3, "%," + uuidTarget);
                ps.setString(4, "%," + uuidTarget + ",%");

                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt("id");
                    }
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "Falha ao buscar Duelo Ativo para " +
                        uuidTarget +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return -1;
    }

    public void setDuelStateWithWinner(
        int duelId,
        String state,
        UUID winnerUUID
    ) {
        String sql =
            "UPDATE fr_timetrial_duels SET state = ?, winner = ?, finished_in = CURRENT_TIMESTAMP WHERE id = ?";
        String winnerStr = winnerUUID.toString();

        SchedulerHelper.runAsync(plugin, () -> {
            synchronized (this) {
                try {
                    Connection conn = getOrConnect();
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, state);
                        ps.setString(2, winnerStr);
                        ps.setInt(3, duelId);
                        ps.executeUpdate();
                    }
                } catch (SQLException e) {
                    plugin
                        .getDebugManager()
                        .logDuelSystem(
                            "Erro ao definir estado do duelo " +
                                duelId +
                                " com vencedor " +
                                winnerStr +
                                ": " +
                                e.getMessage()
                        );
                    handleSqlError(e);
                }
            }
        });
    }

    public synchronized void addCustomSlipperiness(
        String trackNameWS,
        String blockId,
        float value
    ) {
        trackNameWS = trackNameWS.toLowerCase();
        Map<String, Float> map = getCustomSlipperiness(trackNameWS);
        map.put(blockId.toLowerCase(), value);
        saveCustomSlipperiness(trackNameWS, map);
    }

    public synchronized boolean removeCustomSlipperiness(
        String trackNameWS,
        String blockId
    ) {
        trackNameWS = trackNameWS.toLowerCase();
        Map<String, Float> map = getCustomSlipperiness(trackNameWS);
        boolean removed = map.remove(blockId.toLowerCase()) != null;
        if (removed) saveCustomSlipperiness(trackNameWS, map);
        return removed;
    }

    public synchronized void resetCustomSlipperiness(String trackNameWS) {
        saveCustomSlipperiness(trackNameWS, new HashMap<>());
    }

    public synchronized Map<String, Float> getCustomSlipperiness(
        String trackNameWS
    ) {
        trackNameWS = trackNameWS.toLowerCase();
        String sql =
            "SELECT customSlipperiness FROM fr_boatutils WHERE LOWER(trackNameWS) = LOWER(?)";
        Map<String, Float> result = new HashMap<>();

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String raw = rs.getString("customSlipperiness");
                        if (raw != null && !raw.isEmpty()) {
                            String[] entries = raw.split(",");
                            for (String entry : entries) {
                                String[] parts = entry.split(";");
                                if (parts.length == 2) {
                                    result.put(
                                        parts[0].toLowerCase(),
                                        Float.parseFloat(parts[1].trim())
                                    );
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logBoatUtils(
                    "Erro ao buscar fricção customizada para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
        return result;
    }

    /* =======================================================
     *                MÉTODOS DE TRACK FINISH LOCATIONS
     * ======================================================= */

    public void setTrackFinishAll(String trackNameWS, Location loc) {
        // NOTE: do NOT overwrite fr_tracks.worldName here — that column is the
        // track's own world. Writing the editor's current world over it corrupts
        // the track. The finishAll world is read back from that same column, so
        // finishAll must be set from within the track's own world.
        String sql =
            "UPDATE fr_tracks SET finishAll_x = ?, finishAll_y = ?, finishAll_z = ?, finishAll_yaw = ?, finishAll_pitch = ? WHERE trackNameWS = ?";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setDouble(1, loc.getX());
            ps.setDouble(2, loc.getY());
            ps.setDouble(3, loc.getZ());
            ps.setDouble(4, loc.getYaw());
            ps.setDouble(5, loc.getPitch());
            ps.setString(6, trackNameWS);
            ps.executeUpdate();
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public Location getTrackFinishAll(String trackNameWS) {
        String sql =
            "SELECT finishAll_x, finishAll_y, finishAll_z, finishAll_yaw, finishAll_pitch, worldName FROM fr_tracks WHERE LOWER(trackNameWS) = LOWER(?)";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, trackNameWS);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    double x = rs.getDouble("finishAll_x");
                    if (rs.wasNull()) return null;
                    double y = rs.getDouble("finishAll_y");
                    if (rs.wasNull()) return null;
                    double z = rs.getDouble("finishAll_z");
                    if (rs.wasNull()) return null;
                    double yaw = rs.getDouble("finishAll_yaw");
                    if (rs.wasNull()) return null;
                    double pitch = rs.getDouble("finishAll_pitch");
                    if (rs.wasNull()) return null;
                    String worldName = rs.getString("worldName");
                    World world = Bukkit.getWorld(worldName);
                    if (world == null) return null;
                    return new Location(
                        world,
                        x,
                        y,
                        z,
                        (float) yaw,
                        (float) pitch
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    public void setTrackFinishPos(
        String trackNameWS,
        int position,
        Location loc
    ) {
        String sql =
            "INSERT OR REPLACE INTO fr_track_finish_positions (trackNameWS, position, x, y, z, yaw, pitch, worldName) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, trackNameWS);
            ps.setInt(2, position);
            ps.setDouble(3, loc.getX());
            ps.setDouble(4, loc.getY());
            ps.setDouble(5, loc.getZ());
            ps.setDouble(6, loc.getYaw());
            ps.setDouble(7, loc.getPitch());
            ps.setString(8, loc.getWorld().getName());
            ps.executeUpdate();
        } catch (SQLException e) {
            handleSqlError(e);
        }
    }

    public Location getTrackFinishPos(String trackNameWS, int position) {
        // Case-insensitive on trackNameWS: /trackedit stores normalizeTrackName
        // (lowercase, no spaces) but heats may carry the display form. A plain
        // "=" miss silently returned null → no teleport.
        String sql =
            "SELECT x, y, z, yaw, pitch, worldName FROM fr_track_finish_positions WHERE LOWER(trackNameWS) = LOWER(?) AND position = ?";
        try (
            Connection conn = getOrConnect();
            PreparedStatement ps = conn.prepareStatement(sql)
        ) {
            ps.setString(1, trackNameWS);
            ps.setInt(2, position);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    double x = rs.getDouble("x");
                    double y = rs.getDouble("y");
                    double z = rs.getDouble("z");
                    double yaw = rs.getDouble("yaw");
                    double pitch = rs.getDouble("pitch");
                    String worldName = rs.getString("worldName");
                    World world = Bukkit.getWorld(worldName);
                    if (world == null) return null;
                    return new Location(
                        world,
                        x,
                        y,
                        z,
                        (float) yaw,
                        (float) pitch
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return null;
    }

    /* =======================================================
     *                MÉTODOS DE SUPORTE
     * ======================================================= */

    private synchronized void saveCustomSlipperiness(
        String trackNameWS,
        Map<String, Float> map
    ) {
        trackNameWS = trackNameWS.toLowerCase();
        StringBuilder builder = new StringBuilder();

        for (var e : map.entrySet()) {
            builder
                .append(e.getKey())
                .append(";")
                .append(e.getValue())
                .append(",");
        }

        if (builder.length() > 0) builder.setLength(builder.length() - 1);

        String finalString = builder.toString();

        String sql = """
                INSERT INTO fr_boatutils (trackNameWS, customSlipperiness)
                VALUES (?, ?)
                ON CONFLICT(trackNameWS)
                DO UPDATE SET customSlipperiness = excluded.customSlipperiness;
            """;

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setString(2, finalString);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            plugin
                .getDebugManager()
                .logBoatUtils(
                    "Erro ao salvar fricção customizada para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            if (e instanceof SQLException) handleSqlError((SQLException) e);
        }
    }

    // ============================ SET ===============================
    public synchronized void setAirControl(String trackNameWS, boolean value) {
        String sql = """
                INSERT INTO fr_boatutils (trackNameWS, airControl)
                VALUES (?, ?)
                ON CONFLICT(trackNameWS)
                DO UPDATE SET airControl = excluded.airControl;
            """;

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setString(1, trackNameWS);
                stmt.setBoolean(2, value);
                stmt.executeUpdate();
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logBoatUtils(
                    "Erro ao definir controle aéreo para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
    }

    public synchronized Boolean getAirControl(String trackNameWS) {
        String sql =
            "SELECT airControl FROM fr_boatutils WHERE trackNameWS = ?";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        boolean value = rs.getBoolean("airControl");
                        if (rs.wasNull()) return null;
                        return value;
                    }
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logBoatUtils(
                    "Erro ao buscar controle aéreo para " +
                        trackNameWS +
                        ": " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    /* =======================================================
           MÉTODOS DE GERENCIAMENTO DE EVENTOS SELECIONADOS
    ======================================================= */

    /**
     * Obtém o evento selecionado por um jogador
     */
    public synchronized Optional<
        dev.EfraGroup.formulaRacing.Event.Events
    > getPlayerSelectedEvent(UUID playerUUID) {
        String sql = "SELECT selected_event_id FROM fr_players WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUUID.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int eventId = rs.getInt("selected_event_id");
                        if (rs.wasNull() || eventId == 0) {
                            return Optional.empty();
                        }

                        // ✅ CRITICAL: Fetch event from RaceEventManager (memory) instead of reloading from database
                        // This ensures we always return the SAME event instance with the same Round and Heat objects
                        if (plugin.getRaceEventManager() != null) {
                            Optional<
                                dev.EfraGroup.formulaRacing.Event.Events
                            > eventOpt = plugin
                                .getRaceEventManager()
                                .getEventById(eventId);
                            if (eventOpt.isPresent()) {
                                plugin
                                    .getDebugManager()
                                    .logDatabaseOperation(
                                        "[DB DEBUG] Evento encontrado na memória: " +
                                            eventOpt.get().getDisplayName() +
                                            " (EventObj: " +
                                            System.identityHashCode(
                                                eventOpt.get()
                                            ) +
                                            ")"
                                    );
                                return eventOpt;
                            }
                        }

                        // Fallback: If not found in memory, load from database (shouldn't happen normally)
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[DB DEBUG] Evento ID " +
                                    eventId +
                                    " não encontrado na memória, carregando do banco..."
                            );
                        dev.EfraGroup.formulaRacing.Database.EventsDatabaseManager eventsDb =
                            new dev.EfraGroup.formulaRacing.Database.EventsDatabaseManager(
                                this,
                                plugin
                            );
                        return Optional.ofNullable(eventsDb.loadEvent(eventId));
                    }
                }
            }
        } catch (SQLException e) {
            // If the column doesn't exist, add it
            if (
                e.getMessage().contains("no such column") ||
                e.getMessage().contains("selected_event_id")
            ) {
                try {
                    Connection conn = getOrConnect();
                    try (
                        PreparedStatement ps = conn.prepareStatement(
                            "ALTER TABLE fr_players ADD COLUMN selected_event_id INTEGER DEFAULT NULL"
                        )
                    ) {
                        ps.executeUpdate();
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[FormulaRacing] Coluna selected_event_id adicionada à tabela fr_players"
                            );
                    }
                } catch (SQLException ex) {
                    handleSqlError(ex);
                }
            } else {
                handleSqlError(e);
            }
        }

        // ✅ NEW: Fallback for active Quick Race
        // If the player does not have a selected event in the database, but is participating in a Quick Race
        // or is an admin and there is an active Quick Race, we return the Quick Race as context.
        if (
            plugin.getQuickRaceManager() != null &&
            plugin.getQuickRaceManager().isQuickRaceActive()
        ) {
            Optional<dev.EfraGroup.formulaRacing.Event.Events> quickEvent =
                plugin.getQuickRaceManager().getCurrentQuickRace();
            if (quickEvent.isPresent()) {
                dev.EfraGroup.formulaRacing.Heat.Heats heat = plugin
                    .getQuickRaceManager()
                    .getCurrentHeat()
                    .orElse(null);
                if (heat != null) {
                    // Player is a driver in the race
                    if (heat.getDriver(playerUUID) != null) {
                        return quickEvent;
                    }

                    // Player is an admin (can manage the active race)
                    org.bukkit.entity.Player player =
                        org.bukkit.Bukkit.getPlayer(playerUUID);
                    if (
                        player != null &&
                        player.hasPermission("formularacing.event.admin")
                    ) {
                        return quickEvent;
                    }
                }
            }
        }

        return Optional.empty();
    }

    /**
     * Define o evento selecionado por um jogador
     */
    public synchronized void setPlayerSelectedEvent(
        UUID playerUUID,
        dev.EfraGroup.formulaRacing.Event.Events event
    ) {
        String sql = """
            INSERT INTO fr_players (uuid, displayName, selected_event_id)
            VALUES (?, ?, ?)
            ON CONFLICT(uuid) DO UPDATE SET selected_event_id = excluded.selected_event_id
            """;
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUUID.toString());
                org.bukkit.entity.Player online = org.bukkit.Bukkit.getPlayer(
                    playerUUID
                );
                ps.setString(
                    2,
                    online != null ? online.getName() : playerUUID.toString()
                );
                ps.setInt(3, event.getId());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            // If the column doesn't exist, add it and try again
            if (
                e.getMessage().contains("no such column") ||
                e.getMessage().contains("selected_event_id")
            ) {
                try {
                    Connection conn = getOrConnect();
                    try (
                        PreparedStatement ps = conn.prepareStatement(
                            "ALTER TABLE fr_players ADD COLUMN selected_event_id INTEGER DEFAULT NULL"
                        )
                    ) {
                        ps.executeUpdate();
                        plugin
                            .getDebugManager()
                            .logDatabaseOperation(
                                "[FormulaRacing] Coluna selected_event_id adicionada à tabela fr_players"
                            );
                    }
                    // Try again
                    try (PreparedStatement ps = conn.prepareStatement(sql)) {
                        ps.setString(1, playerUUID.toString());
                        org.bukkit.entity.Player online =
                            org.bukkit.Bukkit.getPlayer(playerUUID);
                        ps.setString(
                            2,
                            online != null
                                ? online.getName()
                                : playerUUID.toString()
                        );
                        ps.setInt(3, event.getId());
                        ps.executeUpdate();
                    }
                } catch (SQLException ex) {
                    handleSqlError(ex);
                }
            } else {
                handleSqlError(e);
            }
        }
    }

    /**
     * Limpa o evento selecionado de um jogador
     */
    public synchronized void clearPlayerSelectedEvent(UUID playerUUID) {
        String sql =
            "UPDATE fr_players SET selected_event_id = NULL WHERE uuid = ?";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, playerUUID.toString());
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            // If the column doesn't exist, do nothing
            if (
                !e.getMessage().contains("no such column") &&
                !e.getMessage().contains("selected_event_id")
            ) {
                handleSqlError(e);
            }
        }
    }

    /**
     * Limpa todos os eventos selecionados (útil para manutenção)
     */
    public synchronized void clearAllPlayerSelectedEvents() {
        String sql = "UPDATE fr_players SET selected_event_id = NULL";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int updated = ps.executeUpdate();
                plugin
                    .getDebugManager()
                    .logDatabaseOperation(
                        "[FormulaRacing] Limpou eventos selecionados de " +
                            updated +
                            " jogadores"
                    );
            }
        } catch (SQLException e) {
            // If the column doesn't exist, do nothing
            if (
                !e.getMessage().contains("no such column") &&
                !e.getMessage().contains("selected_event_id")
            ) {
                handleSqlError(e);
            }
        }
    }

    public synchronized void deleteAllParties() throws SQLException {
        try (
            PreparedStatement stmt = getOrConnect().prepareStatement(
                "DELETE FROM fr_party"
            )
        ) {
            stmt.executeUpdate();
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized boolean hasParty(UUID uuid) throws SQLException {
        String sql =
            "SELECT 1 FROM fr_party WHERE (',' || members || ',') LIKE '%,' || ? || ',%'";
        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, uuid.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized boolean createParty(UUID owner) throws SQLException {
        // Prevents creating a duplicate party
        if (hasParty(owner)) {
            return false;
        }

        String sql = "INSERT INTO fr_party (owner, members) VALUES (?, ?)";
        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, owner.toString());
            stmt.setString(2, owner.toString());
            stmt.executeUpdate();
            return true;
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized UUID getOwner(UUID member) throws SQLException {
        String sql =
            "SELECT owner FROM fr_party WHERE (',' || members || ',') LIKE '%,' || ? || ',%'";
        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, member.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next()
                    ? UUID.fromString(rs.getString("owner"))
                    : null;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized String getMembers(UUID owner) throws SQLException {
        String sql = "SELECT members FROM fr_party WHERE owner = ?";
        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, owner.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? rs.getString("members") : null;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized void addMember(UUID owner, UUID member)
        throws SQLException {
        String sql =
            "UPDATE fr_party SET members = members || ',' || ? WHERE owner = ?";
        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, member.toString());
            stmt.setString(2, owner.toString());
            stmt.executeUpdate();
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized void removeMember(UUID owner, UUID member)
        throws SQLException {
        String sql =
            "UPDATE fr_party SET members = TRIM(REPLACE(',' || members || ',', ',' || ? || ',', ','), ',') WHERE owner = ?";
        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, member.toString());
            stmt.setString(2, owner.toString());
            stmt.executeUpdate();
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized void disbandParty(UUID owner) throws SQLException {
        String sql = "DELETE FROM fr_party WHERE owner = ?";
        try (PreparedStatement stmt = getOrConnect().prepareStatement(sql)) {
            stmt.setString(1, owner.toString());
            stmt.executeUpdate();
        } catch (SQLException e) {
            handleSqlError(e);
            throw e;
        }
    }

    public synchronized Object[] getPlayerBestTimeOnDuel(
        UUID uuid,
        int duelId
    ) {
        String sql =
            "SELECT time, checkpointsReached, finished FROM fr_timetrial_dueltimes " +
            "WHERE playerName = ? AND duel_id = ? " +
            "ORDER BY finished DESC, checkpointsReached DESC, time ASC LIMIT 1";

        try {
            Connection conn = this.getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, uuid.toString());
                pstmt.setInt(2, duelId);

                try (ResultSet rs = pstmt.executeQuery()) {
                    if (rs.next()) {
                        return new Object[] {
                            rs.getDouble("time"),
                            rs.getInt("checkpointsReached"),
                            rs.getBoolean("finished"),
                        };
                    }
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao buscar Duel Time: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    /**
     * Salva o tempo de uma volta específica de um jogador no duelo.
     * Usado para registrar PB e histórico de voltas.
     */
    public synchronized void saveDuelLapTime(
        UUID playerUUID,
        String playerName,
        int duelId,
        int lapNumber,
        double lapTime,
        String trackName
    ) {
        String sql =
            "INSERT INTO fr_timetrial_dueltimes (playerName, duel_id, time, checkpointsReached, finished) VALUES (?, ?, ?, ?, ?)";

        try {
            Connection conn = this.getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, playerUUID.toString());
                pstmt.setInt(2, duelId);
                pstmt.setDouble(3, lapTime);
                pstmt.setInt(4, 0); // Checkpoints are not used in lap duels
                pstmt.setBoolean(5, false); // Mark as not finished (it's just a lap)

                pstmt.executeUpdate();
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao salvar tempo de volta do duelo: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
    }

    /**
     * Salva o tempo total final de um jogador no duelo.
     * Este é o tempo usado para o PB (Personal Best).
     */
    public synchronized void saveDuelFinalTime(
        UUID playerUUID,
        String playerName,
        int duelId,
        double totalTime,
        String trackName
    ) {
        String sql =
            "INSERT INTO fr_timetrial_dueltimes (playerName, duel_id, time, checkpointsReached, finished) VALUES (?, ?, ?, ?, ?)";

        try {
            Connection conn = this.getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, playerUUID.toString());
                pstmt.setInt(2, duelId);
                pstmt.setDouble(3, totalTime);
                pstmt.setInt(4, 0); // Checkpoints are not used in duels
                pstmt.setBoolean(5, true); // Mark as finished (total time)

                pstmt.executeUpdate();
                plugin
                    .getDebugManager()
                    .logDuelSystem(
                        "[FormulaRacing] Tempo final salvo para " +
                            playerName +
                            " no duelo #" +
                            duelId +
                            ": " +
                            String.format("%.3f", totalTime) +
                            "s"
                    );
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao salvar tempo final do duelo: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
    }

    /**
     * Busca o melhor tempo de volta do jogador no duelo atual (apenas voltas não finalizadas)
     * Retorna null se não houver nenhuma volta registrada ainda
     */
    public synchronized Double getPlayerBestLapTimeInDuel(
        UUID playerUUID,
        int duelId
    ) {
        String sql =
            "SELECT MIN(time) FROM fr_timetrial_dueltimes WHERE playerName = ? AND duel_id = ? AND finished = 0";

        try {
            Connection conn = this.getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, playerUUID.toString());
                pstmt.setInt(2, duelId);

                ResultSet rs = pstmt.executeQuery();
                if (rs.next()) {
                    double time = rs.getDouble(1);
                    // If it returns 0, it means there are no records (MIN returns 0 instead of NULL in some cases)
                    return (time > 0) ? time : null;
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao buscar melhor volta no duelo: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return null;
    }

    /**
     * Salva o tempo de um checkpoint específico durante um duelo.
     * Usado para cálculo de delta em tempo real.
     */
    public synchronized void saveDuelCheckpointTime(
        UUID playerUUID,
        int duelId,
        String trackName,
        int checkpointId,
        double time
    ) {
        // ✅ Remove only spaces, without toLowerCase
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String sql =
            "INSERT OR REPLACE INTO fr_timetrial_duels_checkpoint_times " +
            "(timetrial_id, duel_id, player_uuid, trackNameWS, checkpointId, time) " +
            "VALUES (0, ?, ?, ?, ?, ?)";

        try {
            Connection conn = this.getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setInt(1, duelId);
                pstmt.setString(2, playerUUID.toString());
                pstmt.setString(3, trackNameWS);
                pstmt.setInt(4, checkpointId);
                pstmt.setDouble(5, time);

                pstmt.executeUpdate();
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao salvar checkpoint do duelo: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
    }

    /**
     * Recupera os tempos de todos os checkpoints do jogador no duelo atual.
     * Usado para calcular delta comparando com checkpoints da melhor volta.
     */
    public synchronized Map<Integer, Double> getDuelCheckpointTimes(
        UUID playerUUID,
        int duelId
    ) {
        Map<Integer, Double> checkpointTimes = new HashMap<>();
        String sql =
            "SELECT checkpointId, time FROM fr_timetrial_duels_checkpoint_times " +
            "WHERE player_uuid = ? AND duel_id = ?";

        try {
            Connection conn = this.getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, playerUUID.toString());
                pstmt.setInt(2, duelId);

                ResultSet rs = pstmt.executeQuery();
                while (rs.next()) {
                    checkpointTimes.put(
                        rs.getInt("checkpointId"),
                        rs.getDouble("time")
                    );
                }
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao buscar checkpoints do duelo: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
        return checkpointTimes;
    }

    /**
     * Limpa todos os checkpoint times de um jogador em um duelo específico.
     * Usado quando o jogador inicia uma nova volta.
     */
    public synchronized void clearDuelCheckpointTimes(
        UUID playerUUID,
        int duelId
    ) {
        String sql =
            "DELETE FROM fr_timetrial_duels_checkpoint_times WHERE player_uuid = ? AND duel_id = ?";

        try {
            Connection conn = this.getOrConnect();
            try (PreparedStatement pstmt = conn.prepareStatement(sql)) {
                pstmt.setString(1, playerUUID.toString());
                pstmt.setInt(2, duelId);

                pstmt.executeUpdate();
            }
        } catch (SQLException e) {
            plugin
                .getDebugManager()
                .logDuelSystem(
                    "[FormulaRacing] Erro ao limpar checkpoints do duelo: " +
                        e.getMessage()
                );
            handleSqlError(e);
        }
    }

    private void handleSqlError(SQLException e) {
        // 1. Detailed log to console
        String message = e.getMessage();
        plugin
            .getLogger()
            .log(Level.SEVERE, "[FormulaRacing] Erro SQL detectado!", e);

        // 2. Robust dead connection check
        // SQLState starting with "08" generally indicates a connection/communication error
        String sqlState = e.getSQLState();
        boolean connectionIssue = false;

        if (sqlState != null && sqlState.startsWith("08")) {
            connectionIssue = true;
        } else if (message != null) {
            String lower = message.toLowerCase(Locale.ROOT);
            if (
                lower.contains("closed") ||
                lower.contains("broken pipe") ||
                lower.contains("communication link failure")
            ) {
                connectionIssue = true;
            }
        }

        // 3. Reset the connection if needed
        if (connectionIssue) {
            plugin
                .getLogger()
                .warning(
                    "[FormulaRacing] Conexão com o banco perdida. Tentando resetar..."
                );
            try {
                if (this.connection != null && !this.connection.isClosed()) {
                    this.connection.close();
                }
            } catch (SQLException ignored) {
                // Ignore error when closing an already dead connection
            }
            this.connection = null; // Forces getOrConnect to create a new one on the next call
        }
    }

    public synchronized void closePool() {
        try {
            if (connection != null && !connection.isClosed()) {
                connection.close();
            }
        } catch (SQLException e) {
            plugin.getLogger().log(Level.SEVERE, "[FormulaRacing] Erro ao fechar conexão com o banco de dados", e);
        }
    }

    // ======================== INNER CLASSES ========================

    public class PlayerTime {

        private final UUID playerUUID;
        private final String playerName;
        private final double time;
        private final int checkpointsReached;
        private final int totalCheckpoints;
        private final boolean finished; // now explicit

        public PlayerTime(
            UUID playerUUID,
            String playerName,
            double time,
            int checkpointsReached,
            int totalCheckpoints,
            boolean finished
        ) {
            this.playerUUID = playerUUID;
            this.playerName = playerName;
            this.time = time;
            this.checkpointsReached = checkpointsReached;
            this.totalCheckpoints = totalCheckpoints;
            this.finished = finished;
        }

        public UUID getPlayerUUID() {
            return playerUUID;
        }

        public String getPlayerName() {
            return playerName;
        }

        public double getTime() {
            return this.time;
        }

        public int getCheckpointsReached() {
            return checkpointsReached;
        }

        public int getTotalCheckpoints() {
            return totalCheckpoints;
        }

        public boolean isFinished() {
            return finished || checkpointsReached >= totalCheckpoints;
        } // automatic fallback
    }

    /* ========================================================
     *  GIMMICKS
     *  Definition per track (fr_gimmicks) + schedule per heat
     *  (fr_heat_gimmicks, see HeatGimmickRow).
     * ======================================================== */

    /* ========================================================
     *  GIMMICKS (legado, file-only agora — ver GimmickStore)
     *  As tabelas continuam sendo criadas para compatibilidade,
     *  mas o GimmickManager não usa mais o banco.
     * ======================================================== */

    private GimmickConfig readGimmick(ResultSet rs) throws SQLException {
        GimmickConfig gimmick = new GimmickConfig();
        gimmick.setId(rs.getInt("id"));
        gimmick.setName(rs.getString("name"));
        gimmick.setTrackNameWS(rs.getString("trackNameWS"));
        gimmick.setWorldName(rs.getString("worldName"));
        gimmick.setCoordinates(
            rs.getDouble("x"),
            rs.getDouble("y"),
            rs.getDouble("z")
        );
        gimmick.setPasteWithAir(rs.getBoolean("pasteWithAir"));
        gimmick.setAnnounceMessage(rs.getString("announceMessage"));
        gimmick.setEnabled(rs.getBoolean("enabled"));
        gimmick.setCreatedBy(rs.getString("createdBy"));
        gimmick.setCreatedAt(rs.getLong("createdAt"));
        return gimmick;
    }

    public synchronized List<GimmickConfig> getAllGimmicks() {
        return new ArrayList<>();
    }

    public synchronized GimmickConfig getGimmick(
        String trackNameWS,
        String name
    ) {
        return null;
    }

    /** @return the id of the new gimmick, or -1 when the insert failed. */
    public synchronized int insertGimmick(GimmickConfig gimmick) {
        return -1;
    }

    public synchronized void updateGimmick(GimmickConfig gimmick) {
    }

    /** Deletes the definition and every heat schedule pointing at it. */
    public synchronized void deleteGimmick(int gimmickId) {
    }

    public synchronized List<HeatGimmickRow> getHeatGimmicks(int heatId) {
        return new ArrayList<>();
    }

    /** @return true when a new schedule was created, false when it was updated or failed. */
    public synchronized boolean addHeatGimmick(
        int heatId,
        int gimmickId,
        int triggerLap
    ) {
        return false;
    }

    public synchronized void removeHeatGimmick(int heatId, int gimmickId) {
    }

    public synchronized void removeAllHeatGimmicks(int heatId) {
    }

    public static class HeatGimmickRow {

        private final int id;
        private final int heatId;
        private final int gimmickId;
        private final int triggerLap;

        public HeatGimmickRow(int id, int heatId, int gimmickId, int triggerLap) {
            this.id = id;
            this.heatId = heatId;
            this.gimmickId = gimmickId;
            this.triggerLap = triggerLap;
        }

        public int getId() {
            return id;
        }

        public int getHeatId() {
            return heatId;
        }

        public int getGimmickId() {
            return gimmickId;
        }

        public int getTriggerLap() {
            return triggerLap;
        }
    }

    public static class TrackData {

        // --- Main track fields ---
        private final String trackName; // ORIGINAL track name (with formatting)
        private final Location spawnLocation; // Configured spawn location
        private final String worldName; // Name of the world where the track is
        private final String ownerName; // Creator/owner name
        private final String iconName; // Icon name (Material) used in menu
        private final int totalCheckpoints; // Total number of track checkpoints
        private final Long gameTime; // Fixed day time (ticks), null = use server default
        private final boolean open; // Whether the track is open for racing
        private final String minVersion;

        // --- Constructor ---
        public TrackData(
            String trackName,
            Location spawnLocation,
            String worldName,
            String ownerName,
            String iconName,
            int totalCheckpoints,
            Long gameTime,
            boolean open,
            String minVersion
        ) {
            this.trackName = trackName;
            this.spawnLocation = spawnLocation;
            this.worldName = worldName;
            this.ownerName = ownerName;
            this.iconName = iconName;
            this.totalCheckpoints = totalCheckpoints;
            this.gameTime = gameTime;
            this.open = open;
            this.minVersion = minVersion;
        }

        public TrackData(
            String trackName,
            Location spawnLocation,
            String worldName,
            String ownerName,
            String iconName,
            int totalCheckpoints,
            Long gameTime,
            boolean open
        ) {
            this(
                trackName,
                spawnLocation,
                worldName,
                ownerName,
                iconName,
                totalCheckpoints,
                gameTime,
                open,
                null
            );
        }

        // --- Getters ---
        public String getTrackName() {
            return trackName;
        }

        public Location getSpawnLocation() {
            return spawnLocation;
        }

        public String getWorldName() {
            return worldName;
        }

        public String getOwnerName() {
            return ownerName;
        }

        public String getIconName() {
            return iconName;
        }

        public int getTotalCheckpoints() {
            return totalCheckpoints;
        }

        public Long getGameTime() {
            return gameTime;
        }

        public boolean isOpen() {
            return open;
        }

        public String getMinVersion() {
            return minVersion;
        }
    }

    public static class RegionData {

        private final int id;
        private final String trackName; // Display Name (with spaces)
        private final String trackNameWS; // Internal Name (without spaces)
        private final String type; // START, END, etc.
        private final String world;
        private final String shape; // AABB or POLY
        private final String points; // For POLY: "x1,z1;x2,z2;x3,z3..."
        private final double minX, minY, minZ;
        private final double maxX, maxY, maxZ;

        public RegionData(
            int id,
            String trackName,
            String trackNameWS,
            String type,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            String world
        ) {
            this(
                id,
                trackName,
                trackNameWS,
                type,
                "AABB",
                null,
                minX,
                minY,
                minZ,
                maxX,
                maxY,
                maxZ,
                world
            );
        }

        public RegionData(
            int id,
            String trackName,
            String trackNameWS,
            String type,
            String shape,
            String points,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            String world
        ) {
            this.id = id;
            this.trackName = trackName;
            this.trackNameWS = trackNameWS;
            this.type = type.toUpperCase();
            this.shape = shape != null ? shape.toUpperCase() : "AABB";
            this.points = points;
            this.minX = Math.min(minX, maxX);
            this.minY = Math.min(minY, maxY);
            this.minZ = Math.min(minZ, maxZ);
            this.maxX = Math.max(minX, maxX);
            this.maxY = Math.max(minY, maxY);
            this.maxZ = Math.max(minZ, maxZ);
            this.world = world;
        }

        public int getId() {
            return id;
        }

        public String getTrackName() {
            return trackName;
        }

        public String getTrackNameWS() {
            return trackNameWS;
        }

        public String getType() {
            return type;
        }

        public String getWorld() {
            return world;
        }

        public String getShape() {
            return shape;
        }

        public boolean isPoly() {
            return "POLY".equals(shape);
        }

        public String getPoints() {
            return points;
        }

        public double[][] getPolyPoints() {
            if (points == null || points.isEmpty()) {
                return new double[0][];
            }
            String[] pairs = points.split(";");
            java.util.List<double[]> parsed = new java.util.ArrayList<>();
            for (String pair : pairs) {
                String[] coords = pair.split(",");
                try {
                    if (coords.length == 2) {
                        // "x,z" — canonical stored form.
                        parsed.add(new double[] {
                            Double.parseDouble(coords[0].trim()),
                            Double.parseDouble(coords[1].trim()),
                        });
                    } else if (coords.length >= 3) {
                        // Legacy form written by WorldEditSelect.getPointsString:
                        // "x,y,z". The polygon test is 2D (XZ), so Y is dropped.
                        parsed.add(new double[] {
                            Double.parseDouble(coords[0].trim()),
                            Double.parseDouble(coords[2].trim()),
                        });
                    }
                } catch (NumberFormatException ignored) {
                    // skip malformed point
                }
            }
            return parsed.toArray(new double[0][]);
        }

        public double getMinX() {
            return minX;
        }

        public double getMinY() {
            return minY;
        }

        public double getMinZ() {
            return minZ;
        }

        public double getMaxX() {
            return maxX;
        }

        public double getMaxY() {
            return maxY;
        }

        public double getMaxZ() {
            return maxZ;
        }
    }

    public static class TrackRecord {

        private final String playerName;
        private final double time;
        private final int checkpointsReached;
        private final boolean finished;
        private final long timeCreated;
        private final OfficialTime officialTime;

        public TrackRecord(
            String playerName,
            double time,
            int checkpointsReached,
            boolean finished,
            long timeCreated
        ) {
            this(playerName, time, checkpointsReached, finished, timeCreated, null);
        }

        public TrackRecord(
            String playerName,
            double time,
            int checkpointsReached,
            boolean finished,
            long timeCreated,
            OfficialTime officialTime
        ) {
            this.playerName = playerName;
            this.time = time;
            this.checkpointsReached = checkpointsReached;
            this.finished = finished;
            this.timeCreated = timeCreated;
            this.officialTime = officialTime;
        }

        public String getPlayerName() {
            return playerName;
        }

        public double getTime() {
            return time;
        }

        public OfficialTime getOfficialTime() {
            return officialTime;
        }

        public int getCheckpointsReached() {
            return checkpointsReached;
        }

        public boolean isFinished() {
            return finished;
        }

        public long getTimeCreated() {
            return timeCreated;
        }
    }

    public class BoatUtilsVanillaValues {

        public static final float STEP_HEIGHT = 0f;
        public static final float DEFAULT_SLIPPERINESS = 0.6f;
        public static final boolean FALL_DAMAGE = true;
        public static final boolean WATER_ELEVATION = false;
        public static final boolean AIR_CONTROL = false;
        public static final float JUMP_FORCE = 0f;
        public static final double GRAVITY = -0.03999999910593033;
        public static final float YAW_ACCEL = 1.0f;
        public static final float FORWARD_ACCEL = 0.04f;
        public static final float BACKWARD_ACCEL = 0.005f;
        public static final float TURN_FORWARD_ACCEL = 0.005f;
        public static final boolean ALLOW_ACCEL_STACKING = true;
        public static final boolean UNDERWATER_CONTROL = false;
        public static final boolean SURFACE_WATER_CONTROL = false;
        public static final int COYOTE_TIME = 0;
        public static final boolean WATER_JUMPING = false;
        public static final float SWIM_FORCE = 0f;
        public static final int COLLISION_MODE = 0;
        public static final boolean AIR_STEPPING = false;
        public static final boolean TEN_STEP_INTERPOLATION = false;
        public static final int COLLISION_RESOLUTION = 5;

        public static final String CUSTOM_SLIPPERINESS = null;
        public static final String PER_BLOCK_SETTING = null;

        public static final float WALLTAP_MULTIPLIER = 0f;
        public static final int JUMPS = 1;
        public static final float SCALE = 1f;
        public static final float STEP_UP_SLIPPERINESS = 1f;
        public static final boolean FIX_DOUBLE_WATER_ELEVATION = false;
        public static final float LATERAL_SLIPPERINESS = 1f;
        public static final float BRAKE_SLIPPERINESS = 1f;
        public static final boolean MULTI_STEPPING = false;
        public static final float MAX_SPEED = -1f;
        public static final float MAX_SPEED_RESISTANCE = 0f;
        public static final boolean HONEY_COMPATIBILITY = false;
        public static final String COLLISION_FILTER = null;
    }

    /**
     * Classe para armazenar dados de pit stop region (entrada, saída e AREA de minigame)
     */
    public class PitStopData {

        private final String trackName;
        private final Location entryMin, entryMax;
        private final Location exitMin, exitMax;
        private final Location areaMin, areaMax;
        // NEW FIELDS
        private final Location startMin, startMax;

        public PitStopData(
            String trackName,
            Location entryMin,
            Location entryMax,
            Location exitMin,
            Location exitMax,
            Location areaMin,
            Location areaMax,
            Location startMin,
            Location startMax
        ) {
            this.trackName = trackName;
            this.entryMin = entryMin;
            this.entryMax = entryMax;
            this.exitMin = exitMin;
            this.exitMax = exitMax;
            this.areaMin = areaMin;
            this.areaMax = areaMax;
            this.startMin = startMin;
            this.startMax = startMax;
        }

        // Don't forget to add Getters for startMin and startMax down here
        public Location getStartMin() {
            return startMin;
        }

        public Location getStartMax() {
            return startMax;
        }

        public String getTrackNameWS() {
            return trackName;
        }

        public Location getEntryMin() {
            return entryMin;
        }

        public Location getEntryMax() {
            return entryMax;
        }

        public Location getExitMin() {
            return exitMin;
        }

        public Location getExitMax() {
            return exitMax;
        }

        public Location getAreaMin() {
            return areaMin;
        }

        public Location getAreaMax() {
            return areaMax;
        }
    }

    /**
     * Salva pit stop entry region para uma pista
     */
    public synchronized boolean savePitStopEntry(
        String trackName,
        Location min,
        Location max
    ) {
        if (trackName == null) return false;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        // Includes legacy columns minX..maxZ (NOT NULL) for compatibility
        String sql =
            "INSERT INTO fr_pit_stops (trackNameWS, " +
            "minX, minY, minZ, maxX, maxY, maxZ, " +
            "entryMinX, entryMinY, entryMinZ, entryMaxX, entryMaxY, entryMaxZ, world) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET " +
            "entryMinX=excluded.entryMinX, entryMinY=excluded.entryMinY, entryMinZ=excluded.entryMinZ, " +
            "entryMaxX=excluded.entryMaxX, entryMaxY=excluded.entryMaxY, entryMaxZ=excluded.entryMaxZ, " +
            "minX=excluded.minX, minY=excluded.minY, minZ=excluded.minZ, " +
            "maxX=excluded.maxX, maxY=excluded.maxY, maxZ=excluded.maxZ";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                // legacy minX..maxZ = entry values (ensures NOT NULL)
                ps.setDouble(2, min.getX());
                ps.setDouble(3, min.getY());
                ps.setDouble(4, min.getZ());
                ps.setDouble(5, max.getX());
                ps.setDouble(6, max.getY());
                ps.setDouble(7, max.getZ());

                // entryMin/Max
                ps.setDouble(8, min.getX());
                ps.setDouble(9, min.getY());
                ps.setDouble(10, min.getZ());
                ps.setDouble(11, max.getX());
                ps.setDouble(12, max.getY());
                ps.setDouble(13, max.getZ());
                ps.setString(14, min.getWorld().getName());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Salva pit stop exit region para uma pista
     */
    public synchronized boolean savePitStopExit(
        String trackName,
        Location min,
        Location max
    ) {
        if (trackName == null) return false;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String sql =
            "INSERT INTO fr_pit_stops (trackNameWS, " +
            "minX, minY, minZ, maxX, maxY, maxZ, " +
            "exitMinX, exitMinY, exitMinZ, exitMaxX, exitMaxY, exitMaxZ, world) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET " +
            "exitMinX=excluded.exitMinX, exitMinY=excluded.exitMinY, exitMinZ=excluded.exitMinZ, " +
            "exitMaxX=excluded.exitMaxX, exitMaxY=excluded.exitMaxY, exitMaxZ=excluded.exitMaxZ";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, min.getX());
                ps.setDouble(3, min.getY());
                ps.setDouble(4, min.getZ());
                ps.setDouble(5, max.getX());
                ps.setDouble(6, max.getY());
                ps.setDouble(7, max.getZ());
                ps.setDouble(8, min.getX());
                ps.setDouble(9, min.getY());
                ps.setDouble(10, min.getZ());
                ps.setDouble(11, max.getX());
                ps.setDouble(12, max.getY());
                ps.setDouble(13, max.getZ());
                ps.setString(14, min.getWorld().getName());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Salva pit stop AREA de minigame
     */
    public synchronized boolean savePitStopArea(
        String trackName,
        Location min,
        Location max
    ) {
        if (trackName == null) return false;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String sql =
            "INSERT INTO fr_pit_stops (trackNameWS, " +
            "minX, minY, minZ, maxX, maxY, maxZ, " +
            "areaMinX, areaMinY, areaMinZ, areaMaxX, areaMaxY, areaMaxZ, world) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
            "ON CONFLICT(trackNameWS) DO UPDATE SET " +
            "areaMinX=excluded.areaMinX, areaMinY=excluded.areaMinY, areaMinZ=excluded.areaMinZ, " +
            "areaMaxX=excluded.areaMaxX, areaMaxY=excluded.areaMaxY, areaMaxZ=excluded.areaMaxZ";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                ps.setDouble(2, min.getX());
                ps.setDouble(3, min.getY());
                ps.setDouble(4, min.getZ());
                ps.setDouble(5, max.getX());
                ps.setDouble(6, max.getY());
                ps.setDouble(7, max.getZ());
                ps.setDouble(8, min.getX());
                ps.setDouble(9, min.getY());
                ps.setDouble(10, min.getZ());
                ps.setDouble(11, max.getX());
                ps.setDouble(12, max.getY());
                ps.setDouble(13, max.getZ());
                ps.setString(14, min.getWorld().getName());
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }


    /**
     * Remove pit stop region de uma pista
     */
    public synchronized boolean removePitStop(String trackName) {
        if (trackName == null) return false;
        String trackNameWS = trackName.replaceAll("\\s+", "");
        String sql =
            "DELETE FROM fr_pit_stops WHERE LOWER(trackNameWS) = LOWER(?)";
        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameWS);
                return ps.executeUpdate() > 0;
            }
        } catch (SQLException e) {
            handleSqlError(e);
            return false;
        }
    }

    /**
     * Retorna todos os pit stops de todas as pistas, incluindo a região de Start
     */
    public synchronized List<PitStopData> getAllPitStops() {
        List<PitStopData> pitStops = new ArrayList<>();
        String sql =
            "SELECT trackNameWS, world, " +
            "entryMinX, entryMinY, entryMinZ, entryMaxX, entryMaxY, entryMaxZ, " +
            "exitMinX, exitMinY, exitMinZ, exitMaxX, exitMaxY, exitMaxZ, " +
            "areaMinX, areaMinY, areaMinZ, areaMaxX, areaMaxY, areaMaxZ, " +
            "startMinX, startMinY, startMinZ, startMaxX, startMaxY, startMaxZ " +
            "FROM fr_pit_stops";
        try {
            Connection conn = getOrConnect();
            try (
                PreparedStatement ps = conn.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()
            ) {
                while (rs.next()) {
                    String worldName = rs.getString("world");
                    World world = Bukkit.getWorld(worldName);
                    if (world == null) continue;

                    // Fetching each Location individually (Min and Max of each region)
                    Location entryMin = createLocation(world, rs, "entryMin");
                    Location entryMax = createLocation(world, rs, "entryMax");

                    Location exitMin = createLocation(world, rs, "exitMin");
                    Location exitMax = createLocation(world, rs, "exitMax");

                    Location areaMin = createLocation(world, rs, "areaMin");
                    Location areaMax = createLocation(world, rs, "areaMax");

                    Location startMin = createLocation(world, rs, "startMin");
                    Location startMax = createLocation(world, rs, "startMax");

                    // Now we pass the 9 arguments in the correct order
                    pitStops.add(
                        new PitStopData(
                            rs.getString("trackNameWS"),
                            entryMin,
                            entryMax,
                            exitMin,
                            exitMax,
                            areaMin,
                            areaMax,
                            startMin,
                            startMax
                        )
                    );
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return pitStops;
    }

    /**
     * Método auxiliar que agora recebe exatamente 3 argumentos.
     */
    private Location createLocation(World world, ResultSet rs, String prefix)
        throws SQLException {
        if (rs.getObject(prefix + "X") == null) return null;
        return new Location(
            world,
            rs.getDouble(prefix + "X"),
            rs.getDouble(prefix + "Y"),
            rs.getDouble(prefix + "Z")
        );
    }

    // Helper to create TrackData from ResultSet (prevents code duplication)
    private TrackData createTrackDataFromResultSet(
        ResultSet rs,
        String trackNameWSQuery
    ) throws SQLException {
        String trackNameOriginal = rs.getString("trackName");
        String worldName = rs.getString("worldName");
        World world = Bukkit.getWorld(worldName);
        if (world == null) return null;

        Location spawnLocation = new Location(
            world,
            rs.getDouble("spawnPoint_x"),
            rs.getDouble("spawnPoint_y"),
            rs.getDouble("spawnPoint_z"),
            rs.getFloat("spawnPoint_yaw"),
            rs.getFloat("spawnPoint_pitch")
        );

        String effectiveTrackWS = trackNameWSQuery;
        try {
            String ws = rs.getString("trackNameWS");
            if (ws != null) effectiveTrackWS = ws;
        } catch (SQLException ignored) {
            // Column does not exist in result set (original fallback query)
        }

        return new TrackData(
            trackNameOriginal,
            spawnLocation,
            worldName,
            rs.getString("creatorName"),
            rs.getString("icon_name"),
            getCheckpointCount(effectiveTrackWS),
            getGameTimeFromResultSet(rs),
            getOpenFromResultSet(rs),
            rs.getString("minVersion")
        );
    }

    private boolean getOpenFromResultSet(ResultSet rs) {
        try {
            return rs.getBoolean("open");
        } catch (SQLException e) {
            return true;
        }
    }

    private Long getGameTimeFromResultSet(ResultSet rs) throws SQLException {
        try {
            return rs.getObject("game_time", Long.class);
        } catch (SQLException e) {
            return null;
        }
    }

    // --- ASYNC WRAPPERS ---

    public void saveFullTimeAsync(
        UUID playerUUID,
        String playerName,
        String trackName,
        double time,
        int checkpointsReached
    ) {
        SchedulerHelper.runAsync(plugin, () -> {
            saveFullTime(
                playerUUID,
                playerName,
                trackName,
                time,
                checkpointsReached
            );
        });
    }

    public CompletableFuture<Object[]> getPlayerBestTimeAsync(
        String playerName,
        String trackName
    ) {
        CompletableFuture<Object[]> future = new CompletableFuture<>();
        SchedulerHelper.runAsync(plugin, () -> {
            future.complete(getPlayerBestTime(playerName, trackName));
        });
        return future;
    }

    public CompletableFuture<Integer> getPlayerRankAsync(
        UUID playerUUID,
        String trackNameWS
    ) {
        CompletableFuture<Integer> future = new CompletableFuture<>();
        SchedulerHelper.runAsync(plugin, () -> {
            future.complete(getPlayerRank(playerUUID, trackNameWS));
        });
        return future;
    }

    public synchronized int getTrackMinObuVersion(String trackNameWS) {
        String trackNameNormalized = trackNameWS.replaceAll("\\s+", "");
        String sql = "SELECT minObuVersion FROM fr_boatutils WHERE LOWER(trackNameWS) = LOWER(?)";

        try {
            Connection conn = getOrConnect();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, trackNameNormalized);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt("minObuVersion");
                    }
                }
            }
        } catch (SQLException e) {
            handleSqlError(e);
        }
        return 1;
    }

    public synchronized boolean checkPlayerObuVersion(UUID playerUUID, String trackNameWS) {
        int playerVersion = FormulaRacing.getInstance().getOpenBoatUtilsVersion(playerUUID);
        int minVersion = getTrackMinObuVersion(trackNameWS);
        return playerVersion >= minVersion;
    }

    public synchronized boolean checkPlayerMcVersion(Player player, String trackNameWS) {
        return checkMcVersion(player.getProtocolVersion(), trackNameWS);
    }

    // ===================== Teams =====================

    public int createTeam(String name, UUID creatorUUID) throws SQLException {
        String sql = "INSERT INTO fr_teams (name, creatorUUID, dateCreated) VALUES (?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            ps.setString(2, creatorUUID == null ? null : creatorUUID.toString());
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) return rs.getInt(1);
            }
        }
        return -1;
    }

    public boolean deleteTeam(int teamId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM fr_team_players WHERE teamId = ?")) {
            ps.setInt(1, teamId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM fr_teams WHERE id = ?")) {
            ps.setInt(1, teamId);
            return ps.executeUpdate() > 0;
        }
    }

    public List<Team> getAllTeams() throws SQLException {
        List<Team> result = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT id, name, creatorUUID, dateCreated, tuning FROM fr_teams")) {
            while (rs.next()) {
                int id = rs.getInt("id");
                String name = rs.getString("name");
                String creatorStr = rs.getString("creatorUUID");
                UUID creator = (creatorStr == null || creatorStr.isEmpty()) ? null : UUID.fromString(creatorStr);
                long date = rs.getLong("dateCreated");
                Team team = new Team(id, name, creator, date);
                team.setTuningJson(rs.getString("tuning"));
                result.add(team);
            }
        }
        return result;
    }

    public Team getTeam(int teamId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT id, name, creatorUUID, dateCreated, tuning FROM fr_teams WHERE id = ?")) {
            ps.setInt(1, teamId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String creatorStr = rs.getString("creatorUUID");
                    UUID creator = (creatorStr == null || creatorStr.isEmpty()) ? null : UUID.fromString(creatorStr);
                    Team team = new Team(rs.getInt("id"), rs.getString("name"), creator, rs.getLong("dateCreated"));
                    team.setTuningJson(rs.getString("tuning"));
                    return team;
                }
            }
        }
        return null;
    }

    public Team getTeamByName(String name) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT id, name, creatorUUID, dateCreated, tuning FROM fr_teams WHERE LOWER(name) = LOWER(?)")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String creatorStr = rs.getString("creatorUUID");
                    UUID creator = (creatorStr == null || creatorStr.isEmpty()) ? null : UUID.fromString(creatorStr);
                    Team team = new Team(rs.getInt("id"), rs.getString("name"), creator, rs.getLong("dateCreated"));
                    team.setTuningJson(rs.getString("tuning"));
                    return team;
                }
            }
        }
        return null;
    }

    public boolean isTeamNameAvailable(String name) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM fr_teams WHERE LOWER(name) = LOWER(?)")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getInt(1) == 0;
            }
        }
        return true;
    }

    public List<UUID> getTeamPlayers(int teamId) throws SQLException {
        List<UUID> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("SELECT playerUUID FROM fr_team_players WHERE teamId = ?")) {
            ps.setInt(1, teamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String s = rs.getString("playerUUID");
                    if (s != null && !s.isEmpty()) result.add(UUID.fromString(s));
                }
            }
        }
        return result;
    }

    public void addPlayerToTeam(int teamId, UUID playerUUID) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("INSERT OR IGNORE INTO fr_team_players (teamId, playerUUID) VALUES (?, ?)")) {
            ps.setInt(1, teamId);
            ps.setString(2, playerUUID.toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            // MySQL fallback
            try (PreparedStatement ps = connection.prepareStatement("INSERT IGNORE INTO fr_team_players (teamId, playerUUID) VALUES (?, ?)")) {
                ps.setInt(1, teamId);
                ps.setString(2, playerUUID.toString());
                ps.executeUpdate();
            }
        }
    }

    public void removePlayerFromTeam(int teamId, UUID playerUUID) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM fr_team_players WHERE teamId = ? AND playerUUID = ?")) {
            ps.setInt(1, teamId);
            ps.setString(2, playerUUID.toString());
            ps.executeUpdate();
        }
    }

    public int createTeamHeatEntry(int heatId, int teamId, UUID activeDriverUUID, int startPosition) throws SQLException {
        String sql = "INSERT INTO fr_team_heat_entries (heatId, teamId, activeDriverUUID, startPosition) VALUES (?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setInt(1, heatId);
            ps.setInt(2, teamId);
            ps.setString(3, activeDriverUUID == null ? null : activeDriverUUID.toString());
            ps.setInt(4, startPosition);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) return rs.getInt(1);
            }
        }
        return -1;
    }

    public void updateTeamHeatEntry(int dbId, UUID activeDriverUUID, int currentLap, int currentCheckpoint, int pits, int laps, boolean finished, int lastSwapLap) throws SQLException {
        String sql = "UPDATE fr_team_heat_entries SET activeDriverUUID = ?, currentLap = ?, currentCheckpoint = ?, pits = ?, laps = ?, finished = ?, lastSwapLap = ? WHERE id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, activeDriverUUID == null ? null : activeDriverUUID.toString());
            ps.setInt(2, currentLap);
            ps.setInt(3, currentCheckpoint);
            ps.setInt(4, pits);
            ps.setInt(5, laps);
            ps.setInt(6, finished ? 1 : 0);
            ps.setInt(7, lastSwapLap);
            ps.setInt(8, dbId);
            ps.executeUpdate();
        }
    }

    public List<TeamHeatEntry> getTeamHeatEntries(int heatId, Heats heat) throws SQLException {
        List<TeamHeatEntry> result = new ArrayList<>();
        // Need TeamManager to resolve team name; best-effort name from fr_teams join
        String sql = "SELECT the.id, the.teamId, the.activeDriverUUID, the.currentLap, the.currentCheckpoint, the.startPosition, the.pits, the.laps, the.finished, the.lastSwapLap, the.startTime, the.endTime, t.name AS teamName " +
                     "FROM fr_team_heat_entries the LEFT JOIN fr_teams t ON the.teamId = t.id WHERE the.heatId = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, heatId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int teamId = rs.getInt("teamId");
                    String teamName = rs.getString("teamName");
                    String activeStr = rs.getString("activeDriverUUID");
                    UUID active = (activeStr == null || activeStr.isEmpty()) ? null : UUID.fromString(activeStr);
                    int startPos = rs.getInt("startPosition");
                    TeamHeatEntry entry = new TeamHeatEntry(heat, teamId, teamName, active, startPos);
                    entry.setDbId(rs.getInt("id"));
                    entry.updateRaceProgress(rs.getInt("currentLap"), rs.getInt("currentCheckpoint"));
                    entry.setPits(rs.getInt("pits"));
                    entry.setLaps(rs.getInt("laps"));
                    entry.setFinished(rs.getInt("finished") == 1);
                    entry.setLastSwapLap(rs.getInt("lastSwapLap"));
                    long st = rs.getLong("startTime");
                    if (!rs.wasNull()) entry.setStartTime(st);
                    long en = rs.getLong("endTime");
                    if (!rs.wasNull()) entry.setEndTime(en);
                    result.add(entry);
                }
            }
        }
        return result;
    }

    public void removeTeamHeatEntry(int dbId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM fr_team_heat_entries WHERE id = ?")) {
            ps.setInt(1, dbId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM fr_team_laps WHERE teamHeatEntryId = ?")) {
            ps.setInt(1, dbId);
            ps.executeUpdate();
        }
    }

    public void createTeamLap(int teamHeatEntryId, long lapStart, long lapEnd, boolean pitted) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("INSERT INTO fr_team_laps (teamHeatEntryId, lapStart, lapEnd, pitted) VALUES (?, ?, ?, ?)")) {
            ps.setInt(1, teamHeatEntryId);
            if (lapStart > 0) ps.setLong(2, lapStart); else ps.setNull(2, Types.BIGINT);
            if (lapEnd > 0) ps.setLong(3, lapEnd); else ps.setNull(3, Types.BIGINT);
            ps.setInt(4, pitted ? 1 : 0);
            ps.executeUpdate();
        }
    }

    public List<long[]> getTeamLaps(int teamHeatEntryId) throws SQLException {
        List<long[]> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("SELECT lapStart, lapEnd, pitted FROM fr_team_laps WHERE teamHeatEntryId = ?")) {
            ps.setInt(1, teamHeatEntryId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long s = rs.getLong("lapStart");
                    long e = rs.getLong("lapEnd");
                    int p = rs.getInt("pitted");
                    result.add(new long[]{s, e, p});
                }
            }
        }
        return result;
    }

    public synchronized boolean checkMcVersion(int currentProtocol, String trackNameWS) {
        return MinecraftVersion.meetsMinimum(currentProtocol, getTrackMinVersion(trackNameWS));
    }
}
