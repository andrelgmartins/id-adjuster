package br.com.idadjuster;

import br.com.idadjuster.Analysis.Entry;
import br.com.idadjuster.Oracle.Ref;
import br.com.idadjuster.Oracle.SequenceRef;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

final class Scripts {
    record Output(String source, String target) {}

    static Output generate(Analysis.Result result, List<List<String>> contexts, Consumer<String> log) {
        var changes = new TreeMap<String, List<Entry>>();
        var requested = new TreeMap<SequenceRef, BigInteger>();
        var associated = new TreeMap<SequenceRef, List<Entry>>();
        for (Entry entry : result.entries().values()) {
            Entry root = result.entries().get(entry.root);
            var delta = Workbook.integer(root.row.get(Workbook.DELTA));
            entry.delta = delta == null ? BigInteger.ZERO : delta;
            if (entry.delta.signum() < 0)
                throw new IllegalArgumentException("Deslocamento deve ser positivo: " + root.ref);
            if (root.sequence != null)
                associated.computeIfAbsent(root.sequence, unused -> new ArrayList<>()).add(entry);
            if (entry.ref.equals(entry.root)) request(root, requested);
            if (entry.delta.signum() == 0 || entry.sourceStats.min() == null) continue;
            validateRange(entry, root);
            changes.computeIfAbsent(entry.ref.object(), unused -> new ArrayList<>()).add(entry);
            log.accept("Ajuste " + entry.ref + ": +" + entry.delta + ", faixa prevista "
                    + entry.sourceStats.min().add(entry.delta) + " a " + entry.sourceStats.max().add(entry.delta) + ".");
        }
        for (var link : result.dependencies()) {
            if (!link.getFirst().equals("FK")) continue;
            var child = new Ref(link.get(1), link.get(2), link.get(3));
            var parent = new Ref(link.get(6), link.get(7), link.get(8));
            if (!delta(result, child).equals(delta(result, parent)))
                throw new IllegalArgumentException("Deslocamentos diferentes nos dois lados da FK "
                        + child.schema() + "." + link.get(4) + ": " + child + " e " + parent + ".");
        }
        return new Output(source(changes, contexts.get(0)),
                target(result, requested, associated, contexts.get(1), log));
    }

    private static BigInteger delta(Analysis.Result result, Ref ref) {
        Entry entry = result.entries().get(ref);
        return entry == null ? BigInteger.ZERO : entry.delta;
    }

    private static void request(Entry root, Map<SequenceRef, BigInteger> requested) {
        var next = Workbook.integer(root.row.get(Workbook.NEXT));
        if (next == null) return;
        if (root.sequence == null) throw new IllegalArgumentException("Informe a sequence em " + root.ref);
        var previous = requested.putIfAbsent(root.sequence, next);
        if (previous != null && !previous.equals(next))
            throw new IllegalArgumentException("Ajustes conflitantes para " + root.sequence);
    }

    private static void validateRange(Entry entry, Entry root) {
        var low = entry.sourceStats.min().add(entry.delta);
        var high = entry.sourceStats.max().add(entry.delta);
        if (low.compareTo(entry.sourceStats.max()) <= 0)
            throw new IllegalArgumentException("Faixa nova deve superar a faixa antiga na origem: " + entry.ref);
        if (root.targetStats.max() != null && low.compareTo(root.targetStats.max()) <= 0)
            throw new IllegalArgumentException("Faixa de " + entry.ref + " deve superar "
                    + root.targetStats.max() + " no destino (" + root.target + ").");
        if (entry.targetStats.max() != null && low.compareTo(entry.targetStats.max()) <= 0)
            throw new IllegalArgumentException("Faixa de " + entry.ref + " deve superar "
                    + entry.targetStats.max() + " no destino (" + entry.target + ").");
        Integer precision = entry.metadata.precision();
        int scale = entry.metadata.scale() == null ? 0 : entry.metadata.scale();
        int digits = precision == null ? 38 : precision - scale;
        if ((scale < 0 && entry.delta.remainder(BigInteger.TEN.pow(-scale)).signum() != 0)
                || (digits <= 0 ? low.signum() != 0 || high.signum() != 0
                                : low.abs().max(high.abs()).compareTo(BigInteger.TEN.pow(digits)) >= 0))
            throw new IllegalArgumentException("Deslocamento excede precisão ou escala de " + entry.ref);
    }

    private static String source(Map<String, List<Entry>> changes, List<String> identity) {
        var sql = header("identificadores da origem", identity);
        sql.add("-- Precondicao operacional: todas as FKs da origem desabilitadas.");
        if (changes.isEmpty()) {
            sql.add("-- Nenhum ajuste de identificador solicitado.");
            return finish(sql);
        }
        for (String table : changes.keySet()) sql.add("LOCK TABLE " + table + " IN EXCLUSIVE MODE NOWAIT;");
        String schemas = changes.values().stream().map(entries -> entries.getFirst().ref.schema())
                .distinct().sorted().map(Scripts::literal).collect(Collectors.joining(", "));
        count(sql, "COUNT(*) INTO n FROM all_constraints f WHERE f.constraint_type = 'R' AND f.status = 'ENABLED' "
                + "AND (f.owner IN (" + schemas + ") OR f.r_owner IN (" + schemas + "))",
                "n <> 0", "Existem FKs habilitadas nos esquemas envolvidos");
        for (var columns : changes.values()) for (Entry entry : columns) stats(sql, entry);
        for (var item : changes.entrySet()) {
            var columns = item.getValue();
            String assignments = columns.stream().map(entry -> entry.ref.column() + " = " + entry.ref.column()
                    + " + " + entry.delta).collect(Collectors.joining(",\n    "));
            String populated = columns.stream().map(entry -> entry.ref.column() + " IS NOT NULL")
                    .collect(Collectors.joining(" OR "));
            sql.add("UPDATE " + item.getKey() + "\nSET " + assignments + "\nWHERE " + populated + ";");
        }
        sql.add("COMMIT;");
        return finish(sql);
    }

    private static String target(Analysis.Result result, Map<SequenceRef, BigInteger> requested,
                                 Map<SequenceRef, List<Entry>> associated, List<String> identity,
                                 Consumer<String> log) {
        var sql = header("sequences do destino", identity);
        if (requested.isEmpty()) {
            sql.add("-- Nenhum ajuste de sequence solicitado.");
            return finish(sql);
        }
        sql.add("-- Executar sem gravacoes ou consumo concorrente das sequences envolvidas.");
        for (var item : requested.entrySet()) {
            SequenceRef ref = item.getKey();
            BigInteger next = item.getValue();
            var seq = result.sequences().get(ref);
            if (seq.increment().signum() <= 0 || !"N".equals(seq.cycle()) || !"N".equals(seq.scale())
                    || !"N".equals(seq.sharded()) || !"N".equals(seq.session()))
                throw new IllegalArgumentException("Sequence fora do perfil suportado: " + ref);
            if (next.compareTo(seq.min()) < 0 || next.compareTo(seq.max()) > 0 || next.compareTo(seq.last()) < 0)
                throw new IllegalArgumentException("Próximo valor fora dos limites ou abaixo de LAST_NUMBER: " + ref);
            count(sql, "COUNT(*) INTO n FROM all_sequences WHERE sequence_owner = " + literal(ref.schema())
                    + " AND sequence_name = " + literal(ref.name()) + " AND last_number = " + seq.last()
                    + " AND increment_by = " + seq.increment() + " AND cache_size = " + seq.cache()
                    + " AND min_value = " + seq.min() + " AND max_value = " + seq.max()
                    + " AND cycle_flag = 'N' AND scale_flag = 'N' AND sharded_flag = 'N' AND session_flag = 'N'",
                    "n <> 1", "Estado da sequence mudou: " + ref);
            for (Entry entry : associated.get(ref)) {
                var current = entry.targetStats.max();
                var existing = entry.sourceStats.max();
                if ((current != null && next.compareTo(current) <= 0)
                        || (existing != null && next.compareTo(existing.add(entry.delta)) <= 0))
                    throw new IllegalArgumentException(ref + " deve superar os IDs de " + entry.ref);
                Ref target = entry.target;
                count(sql, "COUNT(*) INTO n FROM " + target.object() + " WHERE " + target.column()
                        + " >= " + next + " AND ROWNUM = 1", "n <> 0",
                        "IDs do destino atingem o proximo valor: " + target);
            }
            log.accept("Ajuste " + ref + ": próximo valor " + next + ", INCREMENT BY " + seq.increment() + ".");
        }
        for (var item : requested.entrySet())
            sql.add("ALTER SEQUENCE " + item.getKey() + " RESTART START WITH " + item.getValue() + ";");
        return finish(sql);
    }

    private static ArrayList<String> header(String label, List<String> identity) {
        String predicates = IntStream.range(0, identity.size())
                .mapToObj(i -> "NVL(SYS_CONTEXT('USERENV', '" + Oracle.CONTEXT_FIELDS.get(i)
                        + "'), ' ') <> " + literal(identity.get(i))).collect(Collectors.joining(" OR "));
        return new ArrayList<>(List.of("-- Id Adjuster | " + label,
                "WHENEVER OSERROR EXIT FAILURE ROLLBACK", "WHENEVER SQLERROR EXIT SQL.SQLCODE ROLLBACK",
                "SET DEFINE OFF", "SET AUTOCOMMIT OFF", "BEGIN", "  IF " + predicates + " THEN",
                "    RAISE_APPLICATION_ERROR(-20001, 'Conexao Oracle inesperada');", "  END IF;", "END;", "/", ""));
    }

    private static void count(List<String> sql, String query, String condition, String message) {
        sql.addAll(List.of("DECLARE", "  n NUMBER;", "BEGIN", "  SELECT " + query + ";",
                "  IF " + condition + " THEN", "    RAISE_APPLICATION_ERROR(-20002, " + literal(message) + ");",
                "  END IF;", "END;", "/"));
    }

    private static void stats(List<String> sql, Entry entry) {
        var stats = entry.sourceStats;
        Ref ref = entry.ref;
        String col = ref.column();
        sql.addAll(List.of("DECLARE", "  n NUMBER; ids NUMBER; mi NUMBER; ma NUMBER; fr NUMBER;", "BEGIN",
                "  SELECT COUNT(*), COUNT(" + col + "), MIN(" + col + "), MAX(" + col + "),",
                "         COUNT(CASE WHEN " + col + " <> TRUNC(" + col + ") THEN 1 END)",
                "    INTO n, ids, mi, ma, fr FROM " + ref.object() + ";",
                "  IF n <> " + stats.rows() + " OR ids <> " + stats.ids() + " OR mi IS NULL OR mi <> " + stats.min(),
                "     OR ma IS NULL OR ma <> " + stats.max() + " OR fr <> 0 THEN",
                "    RAISE_APPLICATION_ERROR(-20003, 'Estado inesperado: " + ref + "');",
                "  END IF;", "END;", "/"));
    }

    private static String finish(List<String> lines) { return String.join("\n", lines) + "\n"; }
    private static String literal(String value) { return "'" + value.replace("'", "''") + "'"; }
}
