package br.com.idadjuster;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

final class Oracle implements AutoCloseable {
    static final List<String> CONTEXT_FIELDS = List.of("DB_UNIQUE_NAME", "CON_NAME", "SERVER_HOST");
    private static final String COLUMNS = """
            select c.table_name, c.column_name, c.data_type, c.data_precision, c.data_scale,
                   c.virtual_column, i.generation_type
              from all_tab_cols c
              join all_tables t on t.owner = c.owner and t.table_name = c.table_name
              left join all_tab_identity_cols i on i.owner = c.owner and i.table_name = c.table_name
                   and i.column_name = c.column_name
             where c.owner = ? and c.user_generated = 'YES'
             order by c.table_name, c.column_name
            """;
    private static final String FKS = """
            select c.owner, c.table_name, cc.column_name, c.constraint_name, cc.position,
                   p.owner, p.table_name, pc.column_name, p.constraint_name,
                   c.status, c.deferrable
              from all_constraints c
              join all_constraints p on p.owner = c.r_owner and p.constraint_name = c.r_constraint_name
              join all_cons_columns cc on cc.owner = c.owner and cc.constraint_name = c.constraint_name
              join all_cons_columns pc on pc.owner = p.owner and pc.constraint_name = p.constraint_name
                   and pc.position = cc.position
             where c.constraint_type = 'R' and (c.owner = ? or p.owner = ?)
             order by c.owner, c.table_name, c.constraint_name, cc.position
            """;
    private static final String SEQUENCE = """
            select last_number, increment_by, cache_size, min_value, max_value, cycle_flag,
                   scale_flag, sharded_flag, session_flag
              from all_sequences where sequence_owner = ? and sequence_name = ?
            """;

    record Ref(String schema, String table, String column) implements Comparable<Ref> {
        String object() { return schema + "." + table; }
        @Override public String toString() { return object() + "." + column; }
        @Override public int compareTo(Ref other) { return toString().compareTo(other.toString()); }
    }
    record SequenceRef(String schema, String name) implements Comparable<SequenceRef> {
        @Override public String toString() { return schema + "." + name; }
        @Override public int compareTo(SequenceRef other) { return toString().compareTo(other.toString()); }
    }
    record Metadata(String type, Integer precision, Integer scale, String virtual, String identity) {}
    record Stats(BigInteger rows, BigInteger ids, BigInteger min, BigInteger max, BigInteger fractions) {}
    record Sequence(BigInteger last, BigInteger increment, BigInteger cache, BigInteger min,
                    BigInteger max, String cycle, String scale, String sharded, String session) {}
    record ForeignKey(Ref child, String name, String position, Ref parent, String referenced,
                      String status, String deferrable) {}

    private final Connection connection;
    private Oracle(Connection connection) { this.connection = connection; }

    static Oracle connect(Config config, Config.Endpoint endpoint, String label) throws SQLException {
        var console = System.console();
        if (console == null) throw new IllegalArgumentException("Execute em um terminal interativo.");
        boolean radius = config.auth().equals("radius");
        String prompt = radius ? "Senha ou código RADIUS" : "Senha";
        char[] password = console.readPassword("%s (%s, %s): ", prompt, label, endpoint.user());
        if (password == null) throw new IllegalArgumentException("Leitura da credencial interrompida.");
        var credentials = new Properties();
        Connection connection;
        try {
            credentials.setProperty("user", endpoint.user());
            credentials.setProperty("password", new String(password));
            if (config.net() != null) credentials.setProperty("oracle.net.tns_admin", config.net().toString());
            String mode = config.mode().equals("thick") ? "oci" : "thin";
            if (radius && mode.equals("thin"))
                credentials.setProperty("oracle.net.authentication_services", "(RADIUS)");
            connection = DriverManager.getConnection("jdbc:oracle:" + mode + ":@" + endpoint.dsn(), credentials);
        } finally {
            Arrays.fill(password, '\0');
            credentials.remove("password");
        }
        try {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.execute("SET TRANSACTION READ ONLY");
            }
            return new Oracle(connection);
        } catch (SQLException failure) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    interface Mapper<T> { T map(ResultSet row) throws SQLException; }

    private <T> List<T> query(String sql, Mapper<T> mapper, String... params) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) statement.setString(i + 1, params[i]);
            try (var rows = statement.executeQuery()) {
                var result = new ArrayList<T>();
                while (rows.next()) result.add(mapper.map(rows));
                return result;
            }
        }
    }

    List<String> context() throws SQLException {
        String fields = String.join(", ", CONTEXT_FIELDS.stream()
                .map(field -> "SYS_CONTEXT('USERENV', '" + field + "')").toList());
        return query("select " + fields + " from dual",
                row -> Arrays.asList(row.getString(1), row.getString(2), row.getString(3))).getFirst();
    }

    Map<Ref, Metadata> columns(String schema) throws SQLException {
        var result = new LinkedHashMap<Ref, Metadata>();
        query(COLUMNS, row -> result.put(new Ref(schema, row.getString(1), row.getString(2)),
                new Metadata(row.getString(3), row.getObject(4, Integer.class),
                        row.getObject(5, Integer.class), row.getString(6), row.getString(7))), schema);
        return result;
    }

    Stats stats(Ref ref) throws SQLException {
        String col = ref.column();
        return query("select count(*), count(" + col + "), min(" + col + "), max(" + col + "), "
                        + "count(case when " + col + " <> trunc(" + col + ") then 1 end) from " + ref.object(),
                row -> new Stats(number(row, 1), number(row, 2), integerPart(row, 3), integerPart(row, 4),
                        number(row, 5))).getFirst();
    }

    Sequence sequence(SequenceRef ref) throws SQLException {
        var rows = query(SEQUENCE, row -> new Sequence(number(row, 1), number(row, 2), number(row, 3),
                number(row, 4), number(row, 5), row.getString(6), row.getString(7),
                row.getString(8), row.getString(9)), ref.schema(), ref.name());
        if (rows.isEmpty()) throw new IllegalArgumentException("Sequence ausente ou inacessível: " + ref);
        return rows.getFirst();
    }

    List<ForeignKey> fks(String schema) throws SQLException {
        return query(FKS, row -> new ForeignKey(new Ref(row.getString(1), row.getString(2), row.getString(3)),
                row.getString(4), row.getString(5),
                new Ref(row.getString(6), row.getString(7), row.getString(8)),
                row.getString(9), row.getString(10), row.getString(11)), schema, schema);
    }

    private static BigInteger number(ResultSet row, int column) throws SQLException {
        return row.getBigDecimal(column).toBigIntegerExact();
    }

    private static BigInteger integerPart(ResultSet row, int column) throws SQLException {
        var value = row.getBigDecimal(column);
        return value == null ? null : value.toBigInteger();
    }

    @Override public void close() throws SQLException { connection.close(); }
}
