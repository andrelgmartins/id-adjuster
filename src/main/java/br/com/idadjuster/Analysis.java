package br.com.idadjuster;

import br.com.idadjuster.Oracle.*;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class Analysis {
    private static final Pattern PREFIX = Pattern.compile("^[A-Z0-9]{4}_[A-Z0-9]{2}_");

    static final class Entry {
        final Ref ref;
        final Ref target;
        final Ref root;
        final SequenceRef sequence;
        final Map<String, String> row;
        Metadata metadata;
        Stats sourceStats;
        Stats targetStats;
        BigInteger delta = BigInteger.ZERO;

        Entry(Ref ref, Ref target, Ref root, SequenceRef sequence, Map<String, String> row) {
            this.ref = ref;
            this.target = target;
            this.root = root;
            this.sequence = sequence;
            this.row = row;
        }
    }

    record Result(Map<Ref, Entry> entries, Map<SequenceRef, Sequence> sequences,
                  List<List<String>> dependencies, int errors) {}

    static Map<Ref, Entry> discover(Map<Ref, Map<String, String>> inputs, Map<Ref, Metadata> catalog,
                                    String sourceSchema, String targetSchema) {
        record Group(String schema, String prefix) {}
        var groups = new LinkedHashMap<Group, Ref>();
        for (var item : inputs.entrySet()) {
            var ref = item.getKey();
            if ("DEPENDENTE".equals(item.getValue().get("papel"))) continue;
            var matcher = PREFIX.matcher(ref.column());
            if (!matcher.find()) throw new IllegalArgumentException("Prefixo XXXX_XX_ inválido: " + ref);
            var key = new Group(ref.schema(), matcher.group());
            if (groups.put(key, ref) != null)
                throw new IllegalArgumentException("Mais de uma coluna principal para " + key);
        }
        if (groups.isEmpty()) throw new IllegalArgumentException("Informe pelo menos uma coluna principal.");
        var result = new LinkedHashMap<Ref, Entry>();
        for (var item : groups.entrySet()) {
            var group = item.getKey();
            var root = item.getValue();
            var matches = new LinkedHashSet<Ref>();
            matches.add(root);
            catalog.keySet().stream().filter(ref -> ref.schema().equals(group.schema())
                    && ref.column().startsWith(group.prefix())).sorted().forEach(matches::add);
            for (Ref ref : matches) {
                for (String part : List.of(ref.schema(), ref.table(), ref.column()))
                    if (!Config.identifier(part).equals(part))
                        throw new IllegalArgumentException("Use nomes Oracle sem aspas: " + ref);
                var row = new LinkedHashMap<>(inputs.getOrDefault(ref, Map.of()));
                var target = new Ref(mapped(row, 0, ref.schema().equals(sourceSchema) ? targetSchema : ref.schema()),
                        mapped(row, 1, ref.table()), mapped(row, 2, ref.column()));
                String seqSchema = row.getOrDefault("esquema_sequence", "");
                String seqName = row.getOrDefault("nm_sequence", "");
                if (seqSchema.isEmpty() != seqName.isEmpty())
                    throw new IllegalArgumentException("Informe esquema e nome da sequence: " + ref);
                SequenceRef sequence = seqName.isEmpty() ? null : new SequenceRef(Config.identifier(seqSchema),
                        Config.identifier(seqName));
                if (!ref.equals(root) && (sequence != null || !row.getOrDefault(Workbook.DELTA, "").isEmpty()
                        || !row.getOrDefault(Workbook.NEXT, "").isEmpty()))
                    throw new IllegalArgumentException("Informe os ajustes e a sequence na principal de " + ref);
                row.put(Workbook.SOURCE.get(0), ref.schema());
                row.put(Workbook.SOURCE.get(1), ref.table());
                row.put(Workbook.SOURCE.get(2), ref.column());
                row.put("prefixo", group.prefix());
                row.put("papel", ref.equals(root) ? "PRINCIPAL" : "DEPENDENTE");
                row.put("coluna_principal", root.toString());
                result.put(ref, new Entry(ref, target, root, sequence, row));
            }
        }
        return result;
    }

    private static String mapped(Map<String, String> row, int index, String fallback) {
        String value = row.getOrDefault(Workbook.TARGET.get(index), "");
        return value.isEmpty() ? fallback : Config.identifier(value);
    }

    static Result analyze(Oracle source, Oracle destination, Config config,
                          Map<Ref, Map<String, String>> input, Consumer<String> log) throws SQLException {
        var sourceCatalog = new LinkedHashMap<Ref, Metadata>();
        var targetCatalog = new LinkedHashMap<Ref, Metadata>();
        var schemas = input.keySet().stream().map(Ref::schema).distinct().sorted().toList();
        for (String schema : schemas) load(source, schema, sourceCatalog, "origem", log);
        var entries = discover(input, sourceCatalog, config.source().schema(), config.target().schema());
        var targetSchemas = entries.values().stream().map(entry -> entry.target.schema()).distinct().sorted().toList();
        for (String schema : targetSchemas) load(destination, schema, targetCatalog, "destino", log);
        var sequences = new LinkedHashMap<SequenceRef, Sequence>();
        var dependencies = new ArrayList<List<String>>();
        int errors = 0;
        for (Entry entry : entries.values()) {
            var issues = new ArrayList<String>();
            entry.metadata = sourceCatalog.get(entry.ref);
            entry.sourceStats = stats(source, entry.ref, entry.metadata, "origem", entry.row, issues, log);
            entry.targetStats = stats(destination, entry.target, targetCatalog.get(entry.target), "destino",
                    entry.row, issues, log);
            if (entry.sequence != null) {
                try {
                    if (!sequences.containsKey(entry.sequence)) {
                        var seq = destination.sequence(entry.sequence);
                        sequences.put(entry.sequence, seq);
                        log.accept("Sequence destino " + entry.sequence + ": " + seq);
                    }
                    var seq = sequences.get(entry.sequence);
                    field(entry.row, "valor_last_number_seq_destino", seq.last(), entry.ref, log);
                    entry.row.put("increment_by", seq.increment().toString());
                    entry.row.put("cache_size", seq.cache().toString());
                    entry.row.put("min_value", seq.min().toString());
                    entry.row.put("max_value", seq.max().toString());
                    entry.row.put("cycle_flag", seq.cycle());
                } catch (SQLException | IllegalArgumentException error) {
                    issues.add(error.getMessage());
                    for (String key : List.of("valor_last_number_seq_destino", "increment_by", "cache_size",
                            "min_value", "max_value", "cycle_flag")) entry.row.remove(key);
                }
            }
            if (!entry.ref.equals(entry.root)) {
                Ref child = entry.ref;
                Ref root = entry.root;
                dependencies.add(Arrays.asList("PREFIXO", child.schema(), child.table(), child.column(),
                        null, null, root.schema(), root.table(), root.column(), null, null, null));
            }
            entry.row.put("status", issues.isEmpty() ? "OK" : String.join(" | ", issues));
            for (String issue : issues) log.accept("ERRO " + entry.ref + ": " + issue);
            errors += issues.size();
        }

        var constraints = new LinkedHashSet<ForeignKey>();
        for (String schema : schemas) constraints.addAll(source.fks(schema));
        var related = new LinkedHashSet<List<String>>();
        for (ForeignKey fk : constraints)
            if (entries.containsKey(fk.child()) || entries.containsKey(fk.parent()))
                related.add(List.of(fk.child().schema(), fk.child().table(), fk.name()));
        for (ForeignKey fk : constraints) {
            Ref child = fk.child();
            Ref parent = fk.parent();
            if (related.contains(List.of(child.schema(), child.table(), fk.name()))) {
                dependencies.add(List.of("FK", child.schema(), child.table(), child.column(), fk.name(),
                        fk.position(), parent.schema(), parent.table(), parent.column(), fk.referenced(),
                        fk.status(), fk.deferrable()));
                log.accept("FK " + child.object() + "." + fk.name() + " (" + fk.status() + ", "
                        + fk.deferrable() + "): " + child.column() + " -> " + parent + ".");
            }
        }
        return new Result(entries, sequences, dependencies, errors);
    }

    private static void load(Oracle database, String schema, Map<Ref, Metadata> catalog, String side,
                             Consumer<String> log) throws SQLException {
        var columns = database.columns(schema);
        catalog.putAll(columns);
        log.accept("Cobertura " + side + " " + schema + ": " + columns.size() + " colunas visíveis no catálogo.");
    }

    private static Stats stats(Oracle db, Ref ref, Metadata metadata, String side, Map<String, String> row,
                               List<String> issues, Consumer<String> log) {
        try {
            if (metadata == null) throw new IllegalArgumentException("Coluna ausente ou inacessível: " + ref);
            if (!metadata.type().equals("NUMBER") || side.equals("origem")
                    && ("YES".equals(metadata.virtual()) || "ALWAYS".equals(metadata.identity())))
                throw new IllegalArgumentException("Coluna incompatível com o ajuste de inteiros: " + ref);
            var stats = db.stats(ref);
            if (stats.fractions().signum() != 0)
                throw new IllegalArgumentException("Coluna contém identificadores fracionários: " + ref);
            field(row, "linhas_" + side, stats.rows(), ref, log);
            field(row, "ids_" + side, stats.ids(), ref, log);
            field(row, "valor_min_" + side, stats.min(), ref, log);
            field(row, "valor_max_" + side, stats.max(), ref, log);
            String state = stats.rows().signum() == 0 ? "vazia" : stats.ids().signum() == 0 ? "somente NULL"
                    : stats.min() + " a " + stats.max();
            log.accept(side + " " + ref + ": " + stats.rows() + " linhas, " + stats.ids() + " IDs, " + state + ".");
            return stats;
        } catch (SQLException | IllegalArgumentException error) {
            issues.add(error.getMessage());
            for (String prefix : List.of("linhas_", "ids_", "valor_min_", "valor_max_")) row.remove(prefix + side);
            return null;
        }
    }

    private static void field(Map<String, String> row, String key, BigInteger value, Ref ref,
                              Consumer<String> log) {
        String current = value == null ? null : value.toString();
        String previous = row.put(key, current);
        if (previous != null && !previous.isEmpty() && !previous.equals(current))
            log.accept("Divergência em " + ref + " " + key + ": " + previous + " -> " + current + ".");
    }
}
