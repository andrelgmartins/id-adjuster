package br.com.idadjuster;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

public final class Main {
    private static final DateTimeFormatter RUN_ID =
            DateTimeFormatter.ofPattern("uuuu-MM-dd_HH'h'mm'm'ss's'_SSSSSS", Locale.ROOT);
    private static final DateTimeFormatter LOG_TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx", Locale.ROOT);
    private static final String USAGE = """
            Uso: java -jar id-adjuster-0.1.0.jar (--verificar-ids | --gerar-scripts)
                 --config conexoes.json [--planilha arquivo.xlsx]
            """;

    public static void main(String[] args) {
        if (Arrays.asList(args).contains("--help") || Arrays.asList(args).contains("-h")) {
            System.out.print(USAGE);
            return;
        }
        try {
            int status = run(args);
            if (status != 0) System.exit(status);
        } catch (Exception error) {
            System.err.println("Erro: " + error.getMessage());
            System.exit(1);
        }
    }

    private static int run(String[] args) throws Exception {
        Path configPath = null;
        Path workbook = null;
        String mode = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config" -> {
                    if (configPath != null) throw new IllegalArgumentException("--config repetido.");
                    configPath = path(args, ++i);
                }
                case "--planilha" -> {
                    if (workbook != null) throw new IllegalArgumentException("--planilha repetido.");
                    workbook = path(args, ++i);
                }
                case "--verificar-ids", "--gerar-scripts" -> {
                    if (mode != null) throw new IllegalArgumentException("Informe um modo por execução.");
                    mode = args[i];
                }
                default -> throw new IllegalArgumentException("Argumento inválido: " + args[i]);
            }
        }
        if (configPath == null || mode == null) throw new IllegalArgumentException(USAGE);
        var config = Config.read(configPath);
        if (workbook == null) workbook = config.workbook();
        if (workbook == null) throw new IllegalArgumentException("Informe --planilha ou workbook na configuração.");
        String runId = OffsetDateTime.now().format(RUN_ID);
        Files.createDirectories(config.output());
        var folder = Files.createDirectory(config.output().resolve(runId));
        var logPath = file(folder, "execucao", runId, "log");
        try (var stream = new PrintWriter(Files.newBufferedWriter(logPath), true)) {
            Consumer<String> log = message -> stream.println(OffsetDateTime.now().format(LOG_TIME) + " " + message);
            boolean generate = mode.equals("--gerar-scripts");
            log.accept("Início de " + (generate ? "geração" : "verificação") + " com " + workbook + ".");
            try {
                var input = Workbook.read(workbook, config.sheet(), generate);
                try (var source = Oracle.connect(config, config.source(), "source");
                     var target = Oracle.connect(config, config.target(), "target")) {
                    var contexts = List.of(source.context(), target.context());
                    if (contexts.stream().flatMap(List::stream).anyMatch(value -> value == null || value.isBlank())
                            || contexts.get(0).subList(0, 2).equals(contexts.get(1).subList(0, 2)))
                        throw new IllegalArgumentException("Origem e destino precisam ter identidades Oracle distintas e completas.");
                    log.accept("Instâncias: origem=" + contexts.get(0) + ", destino=" + contexts.get(1) + ".");
                    if (generate && !input.contexts().equals(contexts))
                        throw new IllegalArgumentException("As instâncias diferem da verificação. Gere uma nova planilha.");
                    var result = Analysis.analyze(source, target, config, input.rows(), log);
                    log.accept("Resumo: " + result.entries().size() + " colunas, " + result.sequences().size()
                            + " sequences, " + result.dependencies().size() + " vínculos e " + result.errors() + " erros.");
                    if (generate) {
                        if (!result.entries().keySet().equals(input.rows().keySet()))
                            throw new IllegalArgumentException("As colunas descobertas mudaram. Gere e revise outra planilha.");
                        if (result.errors() != 0)
                            throw new IllegalArgumentException("Há erros na avaliação. Consulte o log.");
                        var scripts = Scripts.generate(result, contexts, log);
                        Files.writeString(file(folder, "ids_origem", runId, "sql"), scripts.source());
                        Files.writeString(file(folder, "sequences_destino", runId, "sql"), scripts.target());
                    } else {
                        Workbook.write(file(folder, "identificadores", runId, "xlsx"), config.sheet(), result, contexts);
                    }
                    System.out.println(folder.toAbsolutePath());
                    return result.errors() == 0 ? 0 : 1;
                }
            } catch (Exception error) {
                log.accept("ERRO: " + error.getMessage());
                System.err.println("Log: " + logPath);
                throw error;
            } finally {
                log.accept("Fim.");
            }
        }
    }

    private static Path file(Path folder, String name, String runId, String extension) {
        return folder.resolve(name + "_" + runId + "." + extension);
    }

    private static Path path(String[] args, int index) {
        if (index == args.length || args[index].startsWith("--"))
            throw new IllegalArgumentException("Caminho ausente para " + args[index - 1]);
        return Path.of(args[index]);
    }
}
