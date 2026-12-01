package br.com.idadjuster;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

record Config(Endpoint source, Endpoint target, String mode, String auth, Path net,
              Path workbook, String sheet, Path output) {
    record Endpoint(String user, String schema, String dsn) {}

    static Config read(Path path) throws IOException {
        var json = new ObjectMapper().readTree(path.toFile());
        if (json == null || !json.isObject()) throw new IllegalArgumentException("Informe um objeto JSON.");
        var base = path.toAbsolutePath().normalize().getParent();
        String mode = value(json, "oracle_mode", "thin").toLowerCase(Locale.ROOT);
        String auth = value(json, "oracle_authentication", "password").toLowerCase(Locale.ROOT);
        if (!Set.of("thin", "thick").contains(mode) || !Set.of("password", "radius").contains(auth))
            throw new IllegalArgumentException("Confira oracle_mode e oracle_authentication.");
        String workbook = value(json, "workbook", "");
        String net = value(json, "oracle_config_dir", "");
        String sheet = value(json, "workbook_sheet", "Identificadores");
        if (Set.of("Dependências", "Instâncias").contains(sheet))
            throw new IllegalArgumentException("Aba de entrada com nome reservado.");
        return new Config(endpoint(json.path("source")), endpoint(json.path("target")), mode, auth,
                net.isEmpty() ? null : base.resolve(net), workbook.isEmpty() ? null : base.resolve(workbook),
                sheet, base.resolve(value(json, "output_directory", "saida")));
    }

    static String identifier(String value) {
        String name = value.strip().toUpperCase(Locale.ROOT);
        if (!name.matches("[A-Z][A-Z0-9_$#]{0,127}"))
            throw new IllegalArgumentException("Identificador Oracle inválido: " + value);
        return name;
    }

    private static Endpoint endpoint(JsonNode node) {
        if (node.has("password") || node.has("senha"))
            throw new IllegalArgumentException("Informe a credencial somente no terminal.");
        String user = value(node, "user", null);
        String schema = identifier(value(node, "schema", user));
        if (node.has("dsn")) {
            if (node.has("host") || node.has("port") || node.has("service_name"))
                throw new IllegalArgumentException("Informe dsn ou host/port/service_name.");
            return new Endpoint(user, schema, value(node, "dsn", null));
        }
        var port = node.path("port");
        if (!port.isMissingNode() &&
                (!port.isIntegralNumber() || !port.canConvertToInt() || port.asInt() < 1 || port.asInt() > 65535))
            throw new IllegalArgumentException("port deve estar entre 1 e 65535.");
        return new Endpoint(user, schema, value(node, "host", null) + ":" + port.asInt(1521)
                + "/" + value(node, "service_name", null));
    }

    private static String value(JsonNode node, String field, String fallback) {
        var value = node.path(field);
        if (value.isTextual() && !value.asText().isBlank()) return value.asText().strip();
        if (value.isMissingNode() && fallback != null) return fallback;
        throw new IllegalArgumentException("Preencha " + field + ".");
    }
}
