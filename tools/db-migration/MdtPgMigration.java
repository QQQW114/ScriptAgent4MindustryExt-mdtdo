import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class MdtPgMigration {
    private static final ZoneId ZONE = ZoneId.systemDefault();
    private static final int BATCH_SIZE = 500;
    private static final Set<String> ENGINE = Set.of("busy", "tableversion");
    private static final Set<String> ACCOUNT_GROWTH = Set.of(
            "mdttrustprofiles", "mdtseniorityprofiles", "mdtplayerachievements", "mdtrandomforms",
            "mdtreputationstats", "mdtrecognitionstats", "mdtplayertitles", "mdtequippedtitles",
            "mdtshoppurchasestats", "mdtplayerskills", "mdtplayeruiprefs", "mdtplayerlangs");
    private static final Set<String> DERIVED = Set.of(
            "mdtiplastidentities", "mdtplayerlangs", "mdtkvexpirable", "mdtwikipages",
            "mdtpunishmentreports", "playerbanids");
    private static final Set<String> BOOTSTRAP = Set.of(
            "mdtsettings", "mdtforumsections", "mdttitleshopitems", "mdtstatsdaily",
            "mdtstatshourly", "mdtwikipages", "mdtkvexpirable");
    private static final Pattern ACCOUNT_UID = Pattern.compile("account:[1-9][0-9]*");
    private static final Pattern IP_SUFFIX = Pattern.compile(
            "[0-9]{1,3}(\\.[0-9]{1,3}){3}|(?=[0-9A-Fa-f:.]*:)[0-9A-Fa-f:.]{2,64}");
    private static final Pattern WIKI_PAGE_KEY = Pattern.compile("wiki\\.page\\.([^.]+)\\.([^.]+)");

    private record Options(Path h2, Path kv, Path mvstore, String jdbc, String user, Instant asOf, boolean verifyOnly) {}
    private record Column(String name, int type, boolean nullable) {}
    private record Reference(String column, String parentTable, String parentColumn) {}
    private record Sequence(String table, String column, String name) {}
    private record Setting(String value, LocalDateTime updatedAt) {}
    private record Expiring(String value, Instant expiresAt) {}

    private record Table(String name, String schema, List<Column> columns, List<Reference> references) {
        String qualified() { return quote(schema) + "." + quote(name); }

        int index(String name) {
            for (int i = 0; i < columns.size(); i++) {
                if (columns.get(i).name().equalsIgnoreCase(name)) return i;
            }
            throw failure("Column " + name + " is missing from " + this.name);
        }

        List<Object> row(Object... columnValues) {
            List<Object> row = new ArrayList<>(Arrays.asList(new Object[columns.size()]));
            for (int i = 0; i < columnValues.length; i += 2) {
                row.set(index((String) columnValues[i]), columnValues[i + 1]);
            }
            return row;
        }
    }

    private static final class MigrationFailure extends RuntimeException {
        MigrationFailure(String message) { super(message); }
    }

    private final Options options;
    private final LocalDate day;
    private final Map<String, List<List<Object>>> data = new LinkedHashMap<>();
    private final Map<String, Integer> scanned = new HashMap<>();
    private final Map<String, Long> exclusions = new TreeMap<>();
    private final Set<String> accountUids = new HashSet<>();

    private MdtPgMigration(Options options) {
        this.options = options;
        day = options.asOf().atZone(ZONE).toLocalDate();
    }

    public static void main(String[] args) {
        try {
            new MdtPgMigration(options(args)).run();
        } catch (MigrationFailure error) {
            System.err.println("Migration failed: " + error.getMessage());
            System.exit(1);
        } catch (SQLException error) {
            System.err.println("Migration failed: database error (" + error.getSQLState() + ")");
            System.exit(1);
        } catch (Exception error) {
            System.err.println("Migration failed: " + error.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static Options options(String[] args) {
        Map<String, String> values = new HashMap<>();
        Set<String> names = Set.of("--h2", "--kv", "--mvstore", "--jdbc", "--user", "--as-of");
        boolean verify = false;
        for (int i = 0; i < args.length; i++) {
            String key = args[i];
            if ("--verify-only".equals(key) && !verify) {
                verify = true;
            } else if (!names.contains(key) || i + 1 == args.length || args[i + 1].startsWith("--")
                    || values.putIfAbsent(key, args[++i]) != null) {
                throw failure("Use --h2, --kv, --mvstore, --jdbc, --user, optional --as-of and --verify-only.");
            }
        }
        for (String key : Set.of("--h2", "--kv", "--mvstore", "--jdbc", "--user")) {
            if (!values.containsKey(key) || values.get(key).isBlank()) throw failure("Missing " + key);
        }
        String jdbc = values.get("--jdbc");
        if (!jdbc.startsWith("jdbc:postgresql:")) throw failure("--jdbc must be a PostgreSQL JDBC URL");
        Path h2 = Path.of(values.get("--h2")).toAbsolutePath();
        if (!h2.toString().endsWith(".mv.db") || !Files.isRegularFile(h2)) {
            throw failure("--h2 must point to an existing H2 .mv.db file");
        }
        Path kv = Path.of(values.get("--kv")).toAbsolutePath();
        Path mvstore = Path.of(values.get("--mvstore")).toAbsolutePath();
        if (!Files.isRegularFile(kv) || !Files.isRegularFile(mvstore)) {
            throw failure("--kv and --mvstore must point to existing files");
        }
        if (verify && !values.containsKey("--as-of")) {
            throw failure("--verify-only requires the same --as-of instant reported by migration");
        }
        Instant asOf;
        try {
            asOf = values.containsKey("--as-of") ? Instant.parse(values.get("--as-of")) : Instant.now();
        } catch (java.time.format.DateTimeParseException error) {
            throw failure("--as-of must be an ISO instant");
        }
        return new Options(h2, kv, mvstore, jdbc, values.get("--user"), asOf, verify);
    }

    private void run() throws Exception {
        String h2Base = options.h2().toString().replace('\\', '/');
        h2Base = h2Base.substring(0, h2Base.length() - ".mv.db".length());
        String password = System.getenv("PGPASSWORD");
        if (password == null) throw failure("PGPASSWORD is required");
        try (Connection h2 = DriverManager.getConnection(
                    "jdbc:h2:file:" + h2Base + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r", "", "");
                Connection pg = DriverManager.getConnection(options.jdbc(), options.user(), password)) {
            pg.setReadOnly(options.verifyOnly());
            if (options.verifyOnly()) pg.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            pg.setAutoCommit(false);
            try {
                Map<String, Table> source = metadata(h2, "PUBLIC", false);
                Map<String, Table> target = metadata(pg, "public", true);
                if (!target.keySet().containsAll(DERIVED) || !target.keySet().containsAll(ENGINE)) {
                    throw failure("Initialize the PostgreSQL schema with the new game server before migration");
                }
                for (String name : source.keySet()) {
                    if (!ENGINE.contains(name) && !target.containsKey(name)) {
                        throw failure("Source table has no initialized PostgreSQL counterpart: " + name);
                    }
                }
                List<String> order = tableOrder(target);
                if (!options.verifyOnly()) checkEmptyTarget(pg, target, order);
                for (String name : order) data.put(name, new ArrayList<>());
                prepareData(h2, source, target, order);
                reportPreparation(order);
                if (!options.verifyOnly()) {
                    for (String name : order) insert(pg, target.get(name), data.get(name));
                }
                verifyRows(pg, target, order);
                List<Sequence> sequences = sequences(pg);
                if (!options.verifyOnly()) {
                    isolateSequences(pg, sequences);
                    resetSequences(pg, target, sequences);
                    probeIds(pg, target);
                    resetSequences(pg, target, sequences);
                }
                verifySequences(pg, target, sequences);
                pg.commit();
                reportResult(target, order.size(), sequences.size());
            } catch (Exception error) {
                pg.rollback();
                throw error;
            }
        }
    }

    private static Map<String, Table> metadata(Connection db, String schema, boolean foreignKeys) throws SQLException {
        DatabaseMetaData meta = db.getMetaData();
        List<String> names = new ArrayList<>();
        try (ResultSet rows = meta.getTables(null, schema, "%", null)) {
            while (rows.next()) {
                String kind = rows.getString("TABLE_TYPE");
                if ("BASE TABLE".equals(kind) || "TABLE".equals(kind)) names.add(rows.getString("TABLE_NAME"));
            }
        }
        Map<String, Table> tables = new TreeMap<>();
        for (String name : names) {
            List<Column> columns = new ArrayList<>();
            try (ResultSet rows = meta.getColumns(null, schema, name, "%")) {
                while (rows.next()) {
                    if (name.equals(rows.getString("TABLE_NAME"))) {
                        columns.add(new Column(rows.getString("COLUMN_NAME"), rows.getInt("DATA_TYPE"),
                                rows.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls));
                    }
                }
            }
            List<Reference> references = new ArrayList<>();
            if (foreignKeys) {
                try (ResultSet rows = meta.getImportedKeys(null, schema, name)) {
                    while (rows.next()) {
                        references.add(new Reference(rows.getString("FKCOLUMN_NAME"),
                                lower(rows.getString("PKTABLE_NAME")), rows.getString("PKCOLUMN_NAME")));
                    }
                }
            }
            tables.put(lower(name), new Table(name, schema, columns, references));
        }
        return tables;
    }

    private static List<String> tableOrder(Map<String, Table> tables) {
        Set<String> pending = new LinkedHashSet<>(tables.keySet());
        pending.removeAll(ENGINE);
        List<String> ordered = new ArrayList<>();
        while (!pending.isEmpty()) {
            int size = pending.size();
            for (var it = pending.iterator(); it.hasNext();) {
                String name = it.next();
                if (tables.get(name).references().stream().noneMatch(ref -> pending.contains(ref.parentTable()))) {
                    ordered.add(name);
                    it.remove();
                }
            }
            if (pending.size() == size) throw failure("PostgreSQL foreign keys have a cycle");
        }
        return ordered;
    }

    private static void checkEmptyTarget(Connection db, Map<String, Table> target, List<String> order) throws SQLException {
        String names = order.stream().map(name -> target.get(name).qualified()).collect(Collectors.joining(", "));
        try (var statement = db.createStatement()) {
            statement.execute("LOCK TABLE " + names + " IN ACCESS EXCLUSIVE MODE");
            for (String name : order) {
                if (BOOTSTRAP.contains(name)) continue;
                try (ResultSet rows = statement.executeQuery("SELECT 1 FROM " + target.get(name).qualified() + " LIMIT 1")) {
                    if (rows.next()) throw failure("PostgreSQL target already contains business rows in " + name);
                }
            }
            for (String name : BOOTSTRAP) {
                statement.executeUpdate("DELETE FROM " + target.get(name).qualified());
            }
        }
    }

    private void prepareData(Connection h2, Map<String, Table> source, Map<String, Table> target,
                             List<String> order) throws Exception {
        Map<Reference, Set<Object>> referenced = new HashMap<>();
        for (String name : order) {
            if (DERIVED.contains(name)) continue;
            Table old = source.get(name);
            if (old == null) throw failure("Required H2 source table is missing: " + name);
            Table next = target.get(name);
            List<Column> mapped = next.columns().stream().map(col -> old.columns().get(old.index(col.name()))).toList();
            List<List<Object>> rows = readRows(h2, old, mapped);
            scanned.put(name, rows.size());
            if ("mdtaccounts".equals(name)) {
                for (List<Object> row : rows) accountUids.add("account:" + row.get(next.index("id")));
            }
            data.get(name).addAll(rows.stream().filter(row -> keepRow(name, next, row, referenced, target)).toList());
        }
        convertSettings(target);
        convertLanguages(target.get("mdtplayerlangs"));
        convertBanIds(target.get("playerbanv2"), target.get("playerbanids"));
    }

    private boolean keepRow(String name, Table table, List<Object> row,
                            Map<Reference, Set<Object>> referenced, Map<String, Table> target) {
        if (ACCOUNT_GROWTH.contains(name)) {
            String uid = (String) row.get(table.index("subject_uid"));
            if (!accountUids.contains(uid)) {
                exclude(name + (isAccountShape(uid) ? ".orphan_account" : ".guest"));
                return false;
            }
        }
        String dateColumn;
        long days;
        switch (name) {
            case "mdtstatsdaily" -> { dateColumn = "date"; days = 400; }
            case "mdtstatshourly" -> { dateColumn = "date"; days = 14; }
            case "mdtstatsactiveplayers" -> { dateColumn = "date"; days = 90; }
            case "mdtstatsplayers" -> {
                dateColumn = "last_join_date";
                days = accountUids.contains(row.get(table.index("subject_uid"))) ? 0 : 90;
            }
            default -> { dateColumn = null; days = 0; }
        }
        if (days > 0 && oldDate((String) row.get(table.index(dateColumn)), days)) {
            exclude(name + ".retention");
            return false;
        }
        for (Reference ref : table.references()) {
            int column = table.index(ref.column());
            Object value = row.get(column);
            if (value == null) continue;
            Set<Object> ids = referenced.computeIfAbsent(ref, key -> {
                Table parent = target.get(key.parentTable());
                return data.get(key.parentTable()).stream().map(item -> item.get(parent.index(key.parentColumn())))
                        .collect(Collectors.toSet());
            });
            if (!ids.contains(value)) {
                exclude(name + ".orphan_foreign_key");
                if (!table.columns().get(column).nullable()) return false;
                row.set(column, null);
            }
        }
        return true;
    }

    private boolean oldDate(String value, long days) {
        return value == null || value.compareTo(day.minusDays(days - 1).toString()) < 0;
    }

    private void convertSettings(Map<String, Table> target) {
        Table settings = target.get("mdtsettings");
        List<List<Object>> rows = data.get("mdtsettings");
        Map<String, Setting> wikiSpecial = new HashMap<>();
        Map<String, Map<String, Setting>> wikiPages = new LinkedHashMap<>();
        rows.removeIf(row -> {
            String key = (String) row.get(settings.index("key"));
            String value = (String) row.get(settings.index("value"));
            LocalDateTime updatedAt = (LocalDateTime) row.get(settings.index("updated_at"));
            if (key.startsWith("account.ipLast.")) {
                if (value == null) exclude("mdtiplastidentities.invalid");
                else convertIp(target.get("mdtiplastidentities"), key.substring("account.ipLast.".length()), value, updatedAt);
                return true;
            }
            if ("punishment.report.bans".equals(key) || "punishment.report.cooldowns".equals(key)) {
                if (value != null) convertPunishment(target, key, value, updatedAt);
                return true;
            }
            var match = WIKI_PAGE_KEY.matcher(key);
            if (match.matches()) {
                if (value != null) {
                    wikiPages.computeIfAbsent(match.group(1), ignored -> new HashMap<>())
                            .put(match.group(2), new Setting(value, updatedAt));
                }
                return true;
            }
            if (Set.of("wiki.index", "wiki.trash.index", "wiki.protectedIds").contains(key)) {
                if (value != null) wikiSpecial.put(key, new Setting(value, updatedAt));
                return true;
            }
            if (isExpiring(key)) {
                Expiring expiry = value == null ? null : expiring(key, value, updatedAt);
                if (expiry != null && expiry.expiresAt().isAfter(options.asOf())) {
                    addKv(target.get("mdtkvexpirable"), key, expiry.value(), expiry.expiresAt(), updatedAt);
                } else {
                    exclude("mdtkvexpirable.expired_or_invalid");
                }
                return true;
            }
            return false;
        });
        convertWiki(target.get("mdtwikipages"), wikiSpecial, wikiPages);
    }

    private void convertIp(Table table, String ip, String raw, LocalDateTime updatedAt) {
        String[] fields = raw.split("\\t", -1);
        Long millis = fields.length == 5 ? longOrNull(fields[4]) : null;
        if (millis == null || fields[0].isBlank() || !IP_SUFFIX.matcher(ip).matches()) {
            exclude("mdtiplastidentities.invalid");
            return;
        }
        Instant expires = Instant.ofEpochMilli(millis).plus(30, ChronoUnit.DAYS);
        if (!expires.isAfter(options.asOf())) {
            exclude("mdtiplastidentities.retention");
            return;
        }
        String displayId = fields[1].isBlank() ? limit(fields[0], 18) : fields[1];
        data.get("mdtiplastidentities").add(table.row(
                "ip", ip, "subject_key", fields[0], "display_id", displayId,
                "name", fields[2], "uuid", fields[3], "at_ms", millis,
                "expires_at", wallTime(expires), "updated_at", updatedAt));
    }

    private void convertWiki(Table table, Map<String, Setting> special, Map<String, Map<String, Setting>> pages) {
        Set<String> active = wikiIndex(special.get("wiki.index"));
        Set<String> trash = wikiIndex(special.get("wiki.trash.index"));
        Set<String> protectedPages = wikiIndex(special.get("wiki.protectedIds"));
        Set<String> ordered = new LinkedHashSet<>(active);
        ordered.addAll(trash);
        int sort = 0;
        for (String id : ordered) {
            Map<String, Setting> page = pages.get(id);
            if (page == null || wikiField(page, "title").isBlank() || wikiField(page, "body").isBlank()) {
                exclude("mdtwikipages.invalid");
                continue;
            }
            String body = wikiField(page, "body");
            String preview = wikiField(page, "preview");
            if (preview.isBlank()) preview = limit(body.strip().replaceAll("\\s+", " "), 60);
            boolean deleted = !active.contains(id);
            Long deletedAt = longOrNull(wikiField(page, "deletedAt"));
            String deletedMeta = deleted && deletedAt != null
                    ? wikiField(page, "deletedBy") + "|" + wikiField(page, "deleteReason") + "|" + deletedAt : null;
            LocalDateTime updatedAt = page.values().stream().map(Setting::updatedAt).max(Comparator.naturalOrder()).orElseThrow();
            data.get("mdtwikipages").add(table.row(
                    "id", id, "title", wikiField(page, "title"), "body", body, "preview", preview,
                    "history", wikiField(page, "history"), "body_length", body.length(),
                    "updated_by", wikiField(page, "updatedBy"), "protected", protectedPages.contains(id),
                    "deleted", deleted, "deleted_meta", deletedMeta, "sort_order", sort++, "updated_at", updatedAt));
        }
        pages.keySet().stream().filter(id -> !ordered.contains(id)).forEach(id -> exclude("mdtwikipages.unindexed"));
    }

    private static Set<String> wikiIndex(Setting setting) {
        if (setting == null) return Set.of();
        return Arrays.stream(setting.value().split("\\|")).map(String::strip).map(MdtPgMigration::lower)
                .filter(id -> !id.isEmpty()).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static String wikiField(Map<String, Setting> page, String field) {
        Setting value = page.get(field);
        return value == null ? "" : value.value();
    }

    private void convertPunishment(Map<String, Table> target, String key, String raw, LocalDateTime updatedAt) {
        if ("punishment.report.bans".equals(key)) {
            Table table = target.get("mdtpunishmentreports");
            Set<String> seen = new HashSet<>();
            for (String line : raw.lines().filter(value -> !value.isBlank()).toList()) {
                String[] fields = line.split("\\|", -1);
                Long until = fields.length >= 4 ? longOrNull(fields[1]) : null;
                if (until == null || fields[0].isBlank() || !seen.add(fields[0])) {
                    exclude("mdtpunishmentreports.invalid");
                    continue;
                }
                boolean hasVoteEnd = fields.length >= 5;
                int nameAt = hasVoteEnd ? 4 : 3;
                data.get("mdtpunishmentreports").add(table.row(
                        "subject_uid", fields[0], "name", limit(String.join("|",
                                Arrays.copyOfRange(fields, nameAt, fields.length)), 64),
                        "until_millis", until, "strike_count", integerOrZero(fields[2]),
                        "vote_start_until_millis", hasVoteEnd ? longOrZero(fields[3]) : 0L, "updated_at", updatedAt));
            }
        } else {
            Table table = target.get("mdtkvexpirable");
            Set<String> seen = new HashSet<>();
            for (String line : raw.lines().filter(value -> !value.isBlank()).toList()) {
                String[] fields = line.split("\\|", -1);
                Long until = fields.length == 3 ? longOrNull(fields[2]) : null;
                if (until == null || fields[0].isBlank() || fields[1].isBlank() || until <= options.asOf().toEpochMilli()) {
                    exclude("mdtkvexpirable.expired_or_invalid");
                    continue;
                }
                String pair = "punishment.report.cooldown." + fields[0] + "|" + fields[1];
                if (seen.add(pair)) addKv(table, pair, fields[2], Instant.ofEpochMilli(until), updatedAt);
            }
        }
    }

    private static boolean isExpiring(String key) {
        return key.startsWith("email.send.") || key.startsWith("email.ip.")
                || key.startsWith("email.prompt.bind.dismissed.") || key.startsWith("email.prompt.register.dismissed.")
                || "email.register.send.window".equals(key) || "forum.cleanup.lastDate".equals(key)
                || key.startsWith("wiki.delete.") || key.startsWith("forum.delete.");
    }

    private Expiring expiring(String key, String value, LocalDateTime updatedAt) {
        Instant updated = updatedAt.atZone(ZONE).toInstant();
        if (key.startsWith("email.send.hour.") || "email.register.send.window".equals(key)) {
            Instant cutoff = options.asOf().minus(1, ChronoUnit.HOURS);
            List<Long> active = Arrays.stream(value.split(",")).map(MdtPgMigration::longOrNull)
                    .filter(millis -> millis != null && millis > cutoff.toEpochMilli()).toList();
            if (active.isEmpty()) return null;
            Instant last = Instant.ofEpochMilli(active.stream().max(Long::compare).orElseThrow());
            return new Expiring(active.stream().map(Object::toString).collect(Collectors.joining(",")),
                    last.plus(2, ChronoUnit.HOURS));
        }
        if (key.startsWith("email.ip.") || key.startsWith("email.send.")) {
            return value.startsWith(day + "|") ? new Expiring(value, updated.plus(2, ChronoUnit.DAYS)) : null;
        }
        if (key.startsWith("email.prompt.bind.dismissed.")) return new Expiring(value, updated.plus(365, ChronoUnit.DAYS));
        if (key.startsWith("email.prompt.register.dismissed.")) return new Expiring(value, updated.plus(30, ChronoUnit.DAYS));
        if ("forum.cleanup.lastDate".equals(key)) {
            return day.toString().equals(value) ? new Expiring(value, updated.plus(2, ChronoUnit.DAYS)) : null;
        }
        String[] fields = key.split("\\.", 5);
        if (fields.length < 5) return null;
        if ("daily".equals(fields[2]) && day.toString().equals(fields[3])) {
            return new Expiring(value, updated.plus(2, ChronoUnit.DAYS));
        }
        if ("short".equals(fields[2])) {
            long window = (key.startsWith("wiki.") ? 30 : 10) * 60_000L;
            if (longOrZero(fields[3]) == options.asOf().toEpochMilli() / window) {
                return new Expiring(value, updated.plus(2, ChronoUnit.HOURS));
            }
        }
        return null;
    }

    private void addKv(Table table, String key, String value, Instant expiry, LocalDateTime updatedAt) {
        if (key.length() > 128) {
            exclude("mdtkvexpirable.oversize_key");
            return;
        }
        data.get("mdtkvexpirable").add(table.row(
                "key", key, "value", value, "expires_at", wallTime(expiry), "updated_at", updatedAt));
    }

    private void convertLanguages(Table table) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(new URL[] { options.mvstore().toUri().toURL() },
                ClassLoader.getPlatformClassLoader())) {
            Class<?> builderType = loader.loadClass("org.h2.mvstore.MVStore$Builder");
            Object builder = builderType.getConstructor().newInstance();
            builderType.getMethod("fileName", String.class).invoke(builder, options.kv().toString());
            builderType.getMethod("readOnly").invoke(builder);
            try (AutoCloseable store = (AutoCloseable) builderType.getMethod("open").invoke(builder)) {
                Class<?> storeType = store.getClass();
                if (!(Boolean) storeType.getMethod("hasMap", String.class).invoke(store, "langSettings")) return;
                Class<?> dataType = loader.loadClass("org.h2.mvstore.type.DataType");
                Object stringType = loader.loadClass("org.h2.mvstore.type.StringDataType").getField("INSTANCE").get(null);
                Class<?> mapBuilderType = loader.loadClass("org.h2.mvstore.MVMap$Builder");
                Object mapBuilder = mapBuilderType.getConstructor().newInstance();
                mapBuilderType.getMethod("keyType", dataType).invoke(mapBuilder, stringType);
                mapBuilderType.getMethod("valueType", dataType).invoke(mapBuilder, stringType);
                Class<?> mapFactory = loader.loadClass("org.h2.mvstore.MVMap$MapBuilder");
                Map<?, ?> map = (Map<?, ?>) storeType.getMethod("openMap", String.class, mapFactory)
                        .invoke(store, "langSettings", mapBuilder);
                scanned.put("mdtplayerlangs", map.size());
                for (var entry : map.entrySet()) {
                    String uid = (String) entry.getKey();
                    String lang = ((String) entry.getValue()).strip();
                    if (!accountUids.contains(uid)) {
                        exclude("mdtplayerlangs." + (isAccountShape(uid) ? "orphan_account" : "guest"));
                    } else if (lang.isEmpty() || lang.length() > 32) {
                        exclude("mdtplayerlangs.invalid");
                    } else {
                        data.get("mdtplayerlangs").add(table.row(
                                "subject_uid", uid, "lang", lang, "updated_at", wallTime(options.asOf())));
                    }
                }
            }
        } catch (ReflectiveOperationException error) {
            Throwable reason = error instanceof InvocationTargetException invocation ? invocation.getCause() : error;
            throw failure("MVStore language map could not be read (" + reason.getClass().getSimpleName() + ")");
        }
    }

    private void convertBanIds(Table bans, Table ids) throws Exception {
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        int id = 0;
        List<List<Object>> ordered = data.get("playerbanv2").stream()
                .sorted(Comparator.comparingInt(row -> (Integer) row.get(bans.index("id")))).toList();
        for (List<Object> record : ordered) {
            Set<String> targets = new HashSet<>();
            for (String value : ((String) record.get(bans.index("ids"))).split("\\$")) {
                String full = value.strip();
                String target = limit(full, 128);
                if (target.isEmpty() || !targets.add(target)) continue;
                byte[] bytes = full.getBytes(StandardCharsets.UTF_8);
                md5.update(md5.digest(bytes));
                String shortId = Base64.getEncoder().encodeToString(md5.digest(bytes)).substring(0, 3)
                        .replace('k', 'K').replace('S', 's').replace('l', 'L').replace('+', 'A').replace('/', 'B');
                data.get("playerbanids").add(ids.row(
                        "id", ++id, "ban_id", record.get(bans.index("id")), "target_id", target, "short_id", shortId));
            }
        }
    }

    private static List<List<Object>> readRows(Connection db, Table table, List<Column> columns) throws SQLException {
        String names = columns.stream().map(col -> quote(col.name())).collect(Collectors.joining(", "));
        List<List<Object>> rows = new ArrayList<>();
        try (var statement = db.createStatement();
                ResultSet result = statement.executeQuery("SELECT " + names + " FROM " + table.qualified())) {
            while (result.next()) {
                List<Object> row = new ArrayList<>(columns.size());
                for (int i = 0; i < columns.size(); i++) {
                    int field = i + 1;
                    int type = columns.get(i).type();
                    Object value = switch (type) {
                        case Types.CLOB, Types.NCLOB, Types.VARCHAR, Types.LONGVARCHAR,
                                Types.NVARCHAR, Types.LONGNVARCHAR, Types.CHAR -> result.getString(field);
                        case Types.TIMESTAMP -> roundTimestamp(result.getObject(field, LocalDateTime.class));
                        default -> result.getObject(field);
                    };
                    row.add(value);
                }
                rows.add(row);
            }
        } catch (SQLException error) {
            throw failure("Reading " + table.name() + " failed (SQLSTATE " + error.getSQLState() + ")");
        }
        return rows;
    }

    private static void insert(Connection db, Table table, List<List<Object>> rows) throws SQLException {
        if (rows.isEmpty()) return;
        String columns = table.columns().stream().map(col -> quote(col.name())).collect(Collectors.joining(", "));
        String values = String.join(", ", java.util.Collections.nCopies(table.columns().size(), "?"));
        String sql = "INSERT INTO " + table.qualified() + " (" + columns + ") VALUES (" + values + ")";
        try (var statement = db.prepareStatement(sql)) {
            int batchSize = 0;
            for (List<Object> row : rows) {
                for (int i = 0; i < row.size(); i++) {
                    int type = table.columns().get(i).type();
                    statement.setObject(i + 1, row.get(i), type);
                }
                statement.addBatch();
                if (++batchSize == BATCH_SIZE) {
                    statement.executeBatch();
                    batchSize = 0;
                }
            }
            if (batchSize > 0) statement.executeBatch();
        } catch (SQLException error) {
            throw failure("Writing " + table.name() + " failed (SQLSTATE " + error.getSQLState() + ")");
        }
    }

    private void verifyRows(Connection db, Map<String, Table> target, List<String> order) throws SQLException {
        for (String name : order) {
            Table table = target.get(name);
            List<List<Object>> expected = data.get(name);
            List<List<Object>> actual = readRows(db, table, table.columns());
            if (expected.size() != actual.size()) {
                throw failure(name + " row count mismatch: expected " + expected.size() + ", actual " + actual.size());
            }
            Map<List<Object>, Long> remaining = expected.stream()
                    .collect(Collectors.groupingBy(row -> row, Collectors.counting()));
            for (List<Object> row : actual) {
                Long count = remaining.get(row);
                if (count == null) {
                    List<Object> sample = expected.stream().filter(item -> java.util.Objects.equals(item.getFirst(), row.getFirst())).findFirst().orElse(null);
                    if (sample != null) {
                        List<String> changes = new ArrayList<>();
                        for (int i = 0; i < row.size(); i++) {
                            Object from = sample.get(i);
                            Object to = row.get(i);
                            if (!java.util.Objects.equals(from, to)) {
                                String delta = from instanceof LocalDateTime a && to instanceof LocalDateTime b
                                        ? ", delta-nanos=" + ChronoUnit.NANOS.between(a, b) : "";
                                changes.add(table.columns().get(i).name() + " (" + typeName(from) + " -> " + typeName(to) + delta + ")");
                            }
                        }
                        throw failure(name + " row contents mismatch in columns " + String.join(", ", changes));
                    }
                    throw failure(name + " row contents mismatch");
                }
                if (count == 1) remaining.remove(row);
                else remaining.put(row, count - 1);
            }
        }
    }

    private static List<Sequence> sequences(Connection db) throws SQLException {
        String sql = """
                SELECT table_name, column_name, pg_get_serial_sequence(format('%I.%I', table_schema, table_name), column_name)
                FROM information_schema.columns
                WHERE table_schema = 'public' AND (is_identity = 'YES' OR column_default LIKE 'nextval(%')
                ORDER BY table_name, column_name
                """;
        List<Sequence> sequences = new ArrayList<>();
        try (var statement = db.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                String name = rows.getString(3);
                if (name == null) throw failure("Missing owned sequence for " + rows.getString(1));
                sequences.add(new Sequence(lower(rows.getString(1)), rows.getString(2), name));
            }
        }
        return sequences;
    }

    private void resetSequences(Connection db, Map<String, Table> target, List<Sequence> sequences) throws SQLException {
        try (var statement = db.prepareStatement("SELECT setval(?::regclass, ?, ?)")) {
            for (Sequence sequence : sequences) {
                long max = maximumId(target.get(sequence.table()), sequence.column());
                statement.setString(1, sequence.name());
                statement.setLong(2, Math.max(1, max));
                statement.setBoolean(3, max > 0);
                try (ResultSet result = statement.executeQuery()) { result.next(); }
            }
        }
    }

    private static void isolateSequences(Connection db, List<Sequence> sequences) throws SQLException {
        // RESTART is transactional, so later setval and nextval changes disappear on rollback.
        try (var statement = db.createStatement()) {
            for (Sequence sequence : sequences) statement.execute("ALTER SEQUENCE " + sequence.name() + " RESTART");
        }
    }

    private void verifySequences(Connection db, Map<String, Table> target, List<Sequence> sequences) throws SQLException {
        for (Sequence sequence : sequences) {
            long max = maximumId(target.get(sequence.table()), sequence.column());
            try (var statement = db.createStatement();
                    ResultSet rows = statement.executeQuery("SELECT last_value, is_called FROM " + sequence.name())) {
                if (!rows.next() || rows.getLong(1) != Math.max(1, max) || rows.getBoolean(2) != (max > 0)) {
                    throw failure("Sequence does not follow imported IDs for " + sequence.table());
                }
            }
        }
    }

    private long maximumId(Table table, String column) {
        int index = table.index(column);
        return data.get(lower(table.name())).stream().mapToLong(row -> ((Number) row.get(index)).longValue()).max().orElse(0);
    }

    private void probeIds(Connection db, Map<String, Table> target) throws SQLException {
        var savepoint = db.setSavepoint();
        Table accounts = target.get("mdtaccounts");
        Table posts = target.get("mdtforumposts");
        String marker = "migration-check-" + UUID.randomUUID().toString().substring(0, 20);
        long accountId;
        try (var probe = db.prepareStatement(
                "INSERT INTO " + accounts.qualified() + " (username, password_hash) VALUES (?, ?) RETURNING id")) {
            probe.setString(1, marker);
            probe.setString(2, marker);
            try (ResultSet result = probe.executeQuery()) {
                result.next();
                accountId = result.getLong(1);
                if (accountId != maximumId(accounts, "id") + 1) throw failure("Account ID probe failed");
            }
        }
        try (var probe = db.prepareStatement("INSERT INTO " + posts.qualified()
                + " (author_uid, author_name, title, body) VALUES (?, ?, ?, ?) RETURNING id")) {
            probe.setString(1, "account:" + accountId);
            for (int i = 2; i <= 4; i++) probe.setString(i, marker);
            try (ResultSet result = probe.executeQuery()) {
                result.next();
                if (result.getLong(1) != maximumId(posts, "id") + 1) throw failure("Forum post ID probe failed");
            }
        }
        db.rollback(savepoint);
        db.releaseSavepoint(savepoint);
    }

    private void reportPreparation(List<String> order) {
        System.out.println("As of: " + options.asOf() + " (" + ZONE + ")");
        for (String name : order) {
            int eligible = data.get(name).size();
            String source = scanned.containsKey(name) ? Integer.toString(scanned.get(name)) : "derived";
            System.out.printf("%s source=%s eligible=%d%n", name, source, eligible);
        }
        exclusions.forEach((reason, count) -> System.out.println("Excluded " + reason + "=" + count));
    }

    private void reportResult(Map<String, Table> target, int tables, int sequences) {
        Table trust = target.get("mdttrustprofiles");
        int current = trust.index("current_points");
        int total = trust.index("total_points");
        long currentSum = data.get("mdttrustprofiles").stream().mapToLong(row -> ((Number) row.get(current)).longValue()).sum();
        long totalSum = data.get("mdttrustprofiles").stream().mapToLong(row -> ((Number) row.get(total)).longValue()).sum();
        System.out.printf("Verified tables=%d accounts=%d current_points=%d total_points=%d sequences=%d%n",
                tables, accountUids.size(), currentSum, totalSum, sequences);
        if (!options.verifyOnly()) System.out.println("Account and forum inserts generated the next IDs; probe rows rolled back.");
        System.out.println(options.verifyOnly() ? "Verification passed." : "Migration committed.");
    }

    private void exclude(String reason) { exclusions.merge(reason, 1L, Long::sum); }
    private static String lower(String value) { return value.toLowerCase(Locale.ROOT); }
    private static String typeName(Object value) { return value == null ? "null" : value.getClass().getSimpleName(); }
    private static String limit(String value, int max) { return value.substring(0, Math.min(value.length(), max)); }
    private static String quote(String name) { return "\"" + name.replace("\"", "\"\"") + "\""; }
    private static LocalDateTime wallTime(Instant instant) { return LocalDateTime.ofInstant(instant, ZONE).truncatedTo(ChronoUnit.MICROS); }
    // The H2 file can store nanoseconds; PostgreSQL timestamps round to microseconds.
    private static LocalDateTime roundTimestamp(LocalDateTime value) {
        if (value == null || value.getNano() % 1_000 == 0) return value;
        long micros = (value.getNano() + 500L) / 1_000;
        return value.withNano(0).plusNanos(micros * 1_000);
    }
    private static boolean isAccountShape(String uid) { return uid != null && ACCOUNT_UID.matcher(uid).matches(); }
    private static MigrationFailure failure(String message) { return new MigrationFailure(message); }

    private static Long longOrNull(String value) {
        try { return Long.valueOf(value); }
        catch (NumberFormatException ignored) { return null; }
    }

    private static long longOrZero(String value) {
        Long parsed = longOrNull(value);
        return parsed == null ? 0L : parsed;
    }

    private static int integerOrZero(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException ignored) { return 0; }
    }
}
