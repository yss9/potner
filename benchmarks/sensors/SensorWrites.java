import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.*;

class SensorWrites {
    static final String[] TYPE = {"TEMPERATURE", "HUMIDITY", "SOIL_MOISTURE", "ILLUMINANCE"};
    static final String[] UNIT = {"CELSIUS", "PERCENT", "PERCENT", "LUX"};
    static final String[] VALUE = {"temperatureC", "humidityPct", "soilMoisturePct", "illuminanceLux"};
    static final int SEED = 1126;
    static final boolean MYSQL = System.getenv("POTNER_MYSQL_PORT") != null;

    static Connection connect(String version, int messages, int repeat) throws Exception {
        if (!MYSQL) return DriverManager.getConnection("jdbc:h2:mem:p;MODE=MySQL");
        int port = Integer.parseInt(System.getenv("POTNER_MYSQL_PORT"));
        if (port == 3306 || port < 1024 || port > 65535) throw new IllegalArgumentException("dedicated port");
        String schema = "potner_lab_" + messages + "_" + repeat + "_" + version;
        var db = DriverManager.getConnection("jdbc:mysql://127.0.0.1:" + port + "/" + schema
                + "?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectionTimeZone=UTC",
                "potner_lab", System.getenv("POTNER_MYSQL_PASSWORD"));
        try (var st = db.createStatement(); var result = st.executeQuery("select @@datadir, database()")) {
            result.next();
            if (!Files.isSameFile(Path.of(result.getString(1)), Path.of(System.getenv("POTNER_MYSQL_DATADIR")))
                    || !schema.equals(result.getString(2))) throw new SQLException("unexpected data directory or schema");
        }
        try(var st=db.createStatement()) {st.execute("set time_zone='+00:00'");}
        return db;
    }

    static long counter(Connection db, String name) throws SQLException {
        try (var st=db.createStatement(); var row=st.executeQuery("show session status like '" + name + "'")) {
            if (!row.next()) throw new SQLException("status missing: " + name);
            return row.getLong(2);
        }
    }

    record Insert(PreparedStatement statement, List<String> parameters) {
        int execute(Map<String, Object> values) throws SQLException {
            for (int i = 0; i < parameters.size(); i++) {
                statement.setObject(i + 1, Objects.requireNonNull(values.get(parameters.get(i))));
            }
            return statement.executeUpdate();
        }
    }

    // Native INSERT comes verbatim from the repository. JDBC binds by position.
    static Insert prepare(Connection db, Path query) throws Exception {
        String sql = Files.readString(query);
        var matches = Pattern.compile(":([a-zA-Z][a-zA-Z0-9]*)").matcher(sql);
        List<String> names = new ArrayList<>();
        while (matches.find()) names.add(matches.group(1));
        return new Insert(db.prepareStatement(matches.replaceAll("?")), names);
    }

    static String run(Path dir, String version, int messages, int repeat) throws Exception {
        boolean batched = version.equals("after");
        try (Connection db = connect(version, messages, repeat)) {
            db.createStatement().execute("""
              create table sensor_reading(
                plant_id varchar(36), robot_id varchar(36), device_message_id varchar(36),
                sensor_type varchar(30), measured_value decimal(14,2), unit varchar(20),
                quality varchar(10), measured_at timestamp, received_at timestamp,
                unique(device_message_id,sensor_type))""");
            db.setAutoCommit(false);
            var insert = prepare(db, dir.resolve(version + ".sql"));
            var exists = db.prepareStatement("select 1 from sensor_reading where device_message_id=? limit 1");
            Random random = new Random(SEED);
            long writes = 0, checks = 0, affected = 0;
            long originalInserts = MYSQL ? counter(db, "Com_insert") : 0;
            long start = System.nanoTime();
            for (int i = 0; i < messages; i++) {
                Map<String, Object> row = new HashMap<>();
                String id = new UUID(random.nextLong(), random.nextLong()).toString();
                LocalDateTime at = LocalDateTime.of(2026,7,23,0,0).plusSeconds(i);
                row.put("plantId", "plant-" + i % 10); row.put("robotId", "robot-" + i % 10);
                row.put("deviceMessageId", id); row.put("measuredAt", at); row.put("receivedAt", at.plusSeconds(1));
                row.put("quality", "GOOD");
                for (int t = 0; t < 4; t++) row.put(VALUE[t], BigDecimal.valueOf(2000 + random.nextInt(3000),2));
                if (batched) {
                    affected += insert.execute(row);
                    writes++;
                } else {
                    exists.setString(1,id);
                    try(var rs = exists.executeQuery()) {
                        if (rs.next()) throw new AssertionError("unexpected duplicate");
                    }
                    checks++;
                    for (int t = 0; t < 4; t++) {
                        row.put("sensorType",TYPE[t]); row.put("unit",UNIT[t]);
                        row.put("measuredValue",row.get(VALUE[t]));
                        affected += insert.execute(row);
                        writes++;
                    }
                }
                db.commit();
            }
            long elapsed = System.nanoTime()-start;
            long mysqlInserts = MYSQL ? counter(db, "Com_insert") - originalInserts : 0;
            if (MYSQL && mysqlInserts != writes) throw new AssertionError("server INSERT count mismatch");
            var hash = MessageDigest.getInstance("SHA-256");
            int count = 0;
            try(var rs = db.createStatement().executeQuery("""
                    select plant_id, robot_id, device_message_id, sensor_type, measured_value, unit,
                           quality, measured_at, received_at from sensor_reading
                    order by device_message_id,sensor_type""")){
                while(rs.next()){
                    for(int col=1; col<=9; col++)
                        hash.update((rs.getString(col) + "\n").getBytes(StandardCharsets.UTF_8));
                    count++;
                }
            }
            if (count != messages*4 || affected != count) throw new AssertionError("row mismatch");
            String digest=HexFormat.of().formatHex(hash.digest());
            System.out.printf(Locale.ROOT,"%s,%d,%d,%d,%d,%d,%.3f,%s%s%n",
                version,messages,repeat,writes,checks,count,elapsed/1e6,digest,MYSQL ? "," + mysqlInserts : "");
            return digest;
        }
    }
    public static void main(String[] args) throws Exception {
        var dir = Path.of(args[0]);
        System.out.println("version,messages,repeat,insert_calls,exists_calls,stored_rows,elapsed_ms,rows_sha256" + (MYSQL ? ",server_com_insert" : ""));
        for(int n : new int[]{25,100,1000,10000}) {
            for(int r=1; r <= (n==25 ? 1 : 3); r++) {
                String first=r%2==1?"before":"after", second=r%2==1?"after":"before";
                if(!run(dir,first,n,r).equals(run(dir,second,n,r))) throw new AssertionError("row content mismatch");
            }
        }
    }
}
