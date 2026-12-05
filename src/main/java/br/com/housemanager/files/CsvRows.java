package br.com.housemanager.files;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.web.multipart.MultipartFile;

public final class CsvRows {
    private CsvRows() {}

    public static String normalize(String value) {
        return Normalizer.normalize(value.strip(), Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }

    public static List<Row> read(MultipartFile file) {
        if (file.isEmpty() || file.getSize() > 512 * 1024) {
            throw new IllegalArgumentException("Selecione um CSV de até 512 KB.");
        }
        try {
            String csv = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.getBytes())).toString();
            if (csv.startsWith("\uFEFF")) csv = csv.substring(1);
            char delimiter = csv.lines().filter(line -> line.contains(";") || line.contains(",")).findFirst().orElse("").contains(";") ? ';' : ',';
            return parse(csv.replace("\r\n", "\n").replace('\r', '\n'), delimiter);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Salve o arquivo CSV com codificação UTF-8.");
        }
    }

    private static List<Row> parse(String csv, char delimiter) {
        List<Row> rows = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        boolean closed = false;
        int line = 1;
        int start = 1;
        for (int position = 0; position <= csv.length(); position++) {
            char character = position == csv.length() ? '\n' : csv.charAt(position);
            if (quoted) {
                if (position == csv.length()) throw new IllegalArgumentException("Aspas abertas na linha " + start + ".");
                if (character == '"' && position + 1 < csv.length() && csv.charAt(position + 1) == '"') {
                    field.append('"');
                    position++;
                } else if (character == '"') {
                    quoted = false;
                    closed = true;
                } else {
                    field.append(character);
                    if (character == '\n') line++;
                }
            } else if (character == delimiter || character == '\n') {
                cells.add(field.toString().strip());
                field.setLength(0);
                closed = false;
                if (character == '\n') {
                    if (cells.size() > 1 || !cells.getFirst().isEmpty()) rows.add(new Row(start, List.copyOf(cells)));
                    if (rows.size() > 501) throw new IllegalArgumentException("Importe até 500 linhas por arquivo.");
                    cells.clear();
                    start = ++line;
                }
            } else if (character == '"' && field.isEmpty() && !closed) {
                quoted = true;
            } else if (character == '"' || closed) {
                throw new IllegalArgumentException("Aspas inválidas na linha " + line + ".");
            } else {
                field.append(character);
            }
        }
        return rows;
    }

    public record Row(int line, List<String> cells) {}
}
