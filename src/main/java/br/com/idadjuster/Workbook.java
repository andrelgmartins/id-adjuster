package br.com.idadjuster;

import br.com.idadjuster.Oracle.Ref;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class Workbook {
    static final String DELTA = "valor_inc_col_origem";
    static final String NEXT = "valor_proximo_seq_destino";
    static final List<String> SOURCE = List.of("esquema_tabela", "nome_tabela", "nm_coluna_identificador");
    static final List<String> TARGET = List.of("esquema_tabela_destino", "nome_tabela_destino",
            "nm_coluna_identificador_destino");
    private static final List<String> FIELDS = List.of(
            "prefixo", "papel", "coluna_principal", "valor_min_origem", "valor_max_origem",
            "valor_min_destino", "valor_max_destino", DELTA, "esquema_sequence", "nm_sequence",
            "valor_last_number_seq_destino", NEXT, "increment_by", "cache_size", "min_value",
            "max_value", "cycle_flag", "linhas_origem", "ids_origem", "linhas_destino",
            "ids_destino", "status");
    private static final List<String> DEPENDENCIES = List.of(
            "tipo", "esquema_dependente", "tabela_dependente", "coluna_dependente", "constraint_fk",
            "posicao", "esquema_principal", "tabela_principal", "coluna_principal",
            "constraint_referenciada", "status", "deferrable");
    private static final List<String> HEADERS = new ArrayList<>();

    static {
        HEADERS.addAll(SOURCE);
        HEADERS.addAll(TARGET);
        HEADERS.addAll(FIELDS);
    }

    record Input(Map<Ref, Map<String, String>> rows, List<List<String>> contexts) {}

    static BigInteger integer(String value) {
        if (value == null || value.isEmpty()) return null;
        if (!value.matches("[+-]?[0-9]{1,38}"))
            throw new IllegalArgumentException("Informe um inteiro de até 38 dígitos: " + value);
        return new BigInteger(value);
    }

    static Input read(Path path, String name, boolean generate) throws IOException {
        try (var input = Files.newInputStream(path); var book = new XSSFWorkbook(input)) {
            var sheet = book.getSheet(name);
            if (sheet == null || sheet.getRow(0) == null)
                throw new IllegalArgumentException("Aba ausente ou vazia: " + name);
            var headers = new LinkedHashMap<String, Integer>();
            for (Cell cell : sheet.getRow(0)) {
                String field = text(cell).toLowerCase(Locale.ROOT);
                if (!field.isEmpty() && headers.put(field, cell.getColumnIndex()) != null)
                    throw new IllegalArgumentException("Cabeçalho repetido: " + field);
            }
            if (!headers.keySet().containsAll(SOURCE))
                throw new IllegalArgumentException("Cabeçalhos obrigatórios ausentes: " + SOURCE);
            var rows = new LinkedHashMap<Ref, Map<String, String>>();
            for (var line : sheet) {
                if (line.getRowNum() == 0) continue;
                var row = new LinkedHashMap<String, String>();
                for (String key : HEADERS) {
                    Integer column = headers.get(key);
                    if (column != null) row.put(key, text(line.getCell(column)));
                }
                if (row.values().stream().allMatch(String::isEmpty)) continue;
                var ref = new Ref(Config.identifier(row.get(SOURCE.get(0))),
                        Config.identifier(row.get(SOURCE.get(1))), Config.identifier(row.get(SOURCE.get(2))));
                if (rows.put(ref, row) != null) throw new IllegalArgumentException("Coluna repetida: " + ref);
                if (!Set.of("", "PRINCIPAL", "DEPENDENTE").contains(row.getOrDefault("papel", "")))
                    throw new IllegalArgumentException("Papel inválido: " + ref);
            }
            if (rows.isEmpty()) throw new IllegalArgumentException("Planilha sem identificadores.");
            var contexts = new ArrayList<List<String>>();
            if (generate) {
                var tab = book.getSheet("Instâncias");
                if (tab == null || !headers.containsKey("papel"))
                    throw new IllegalArgumentException("Use uma planilha produzida por --verificar-ids.");
                for (var row : tab) {
                    if (row.getRowNum() > 0)
                        contexts.add(List.of(text(row.getCell(1)), text(row.getCell(2)), text(row.getCell(3))));
                }
            }
            return new Input(rows, contexts);
        }
    }

    private static String text(Cell cell) {
        if (cell == null) return "";
        return switch (cell.getCellType()) {
            case BLANK -> "";
            case STRING -> cell.getStringCellValue().strip();
            case NUMERIC -> {
                double value = cell.getNumericCellValue();
                if (DateUtil.isCellDateFormatted(cell) || value != Math.rint(value) || Math.abs(value) >= 1e15)
                    throw new IllegalArgumentException("Célula " + cell.getAddress()
                            + ": use texto para inteiros com mais de 15 dígitos.");
                yield BigDecimal.valueOf(value).toBigIntegerExact().toString();
            }
            default -> throw new IllegalArgumentException("Célula " + cell.getAddress()
                    + ": informe texto ou inteiro literal.");
        };
    }

    static void write(Path path, String name, Analysis.Result result, List<List<String>> contexts)
            throws IOException {
        try (var book = new XSSFWorkbook()) {
            var rows = result.entries().values().stream()
                    .map(entry -> HEADERS.stream().map(entry.row::get).toList()).toList();
            writeSheet(book, name, HEADERS, rows);
            writeSheet(book, "Dependências", DEPENDENCIES, result.dependencies());
            var instanceRows = new ArrayList<List<String>>();
            for (int i = 0; i < contexts.size(); i++) {
                var row = new ArrayList<String>();
                row.add(i == 0 ? "origem" : "destino");
                row.addAll(contexts.get(i));
                instanceRows.add(row);
            }
            writeSheet(book, "Instâncias", Arrays.asList("lado", "db_unique_name", "con_name", "server_host"),
                    instanceRows);
            try (var output = Files.newOutputStream(path)) { book.write(output); }
        }
    }

    private static void writeSheet(XSSFWorkbook book, String name, List<String> headers,
                                   List<List<String>> rows) {
        var sheet = book.createSheet(name);
        var head = sheet.createRow(0);
        for (int i = 0; i < headers.size(); i++) {
            head.createCell(i).setCellValue(headers.get(i));
            sheet.setColumnWidth(i, 256 * Math.max(15, headers.get(i).length() + 3));
        }
        for (var values : rows) {
            var row = sheet.createRow(sheet.getLastRowNum() + 1);
            for (int i = 0; i < values.size(); i++)
                if (values.get(i) != null) row.createCell(i).setCellValue(values.get(i));
        }
        sheet.createFreezePane(0, 1);
        sheet.setAutoFilter(new org.apache.poi.ss.util.CellRangeAddress(0, sheet.getLastRowNum(),
                0, headers.size() - 1));
    }
}
