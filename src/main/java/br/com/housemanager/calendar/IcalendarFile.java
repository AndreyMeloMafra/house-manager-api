package br.com.housemanager.calendar;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class IcalendarFile {
    static final int MAX_BYTES = 512 * 1024;
    static final int MAX_CANDIDATES = 200;
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    private IcalendarFile() {}

    static FilePreview read(byte[] bytes, LocalDate week, ZoneId zone) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw CalendarProblem.invalid("Envie um arquivo .ics de até 512 KB.");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException failure) {
            throw invalid();
        }
        text = text.replaceFirst("^\uFEFF", "").replaceAll("\\r?\\n[ \\t]", "").strip();
        var stack = new ArrayDeque<String>();
        var occurrences = new LinkedHashMap<String, Occurrence>();
        Map<String, Property> fields = null;
        boolean valid = false;
        int skipped = 0;
        for (String line : text.split("\\r?\\n")) {
            if (line.isBlank()) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) throw invalid();
            String[] head = line.substring(0, colon).split(";");
            String name = head[0].toUpperCase(Locale.ROOT);
            String value = line.substring(colon + 1);
            if (name.equals("BEGIN")) {
                String component = value.toUpperCase(Locale.ROOT);
                if (stack.isEmpty() && (!component.equals("VCALENDAR") || valid) || stack.size() >= 8) throw invalid();
                if (stack.size() == 1 && component.equals("VEVENT")) fields = new LinkedHashMap<>();
                stack.push(component);
            } else if (name.equals("END")) {
                if (stack.isEmpty() || !stack.pop().equalsIgnoreCase(value)) throw invalid();
                if (stack.size() == 1 && value.equalsIgnoreCase("VEVENT") && fields != null) {
                    Occurrence item = occurrence(fields, zone);
                    if (item == null && !"CANCELLED".equalsIgnoreCase(value(fields, "STATUS"))) skipped++;
                    if (item != null && item.overlaps(week, zone)) {
                        occurrences.put(item.key(), item);
                        if (occurrences.size() > MAX_CANDIDATES) {
                            throw CalendarProblem.invalid("A semana excede o limite de 200 compromissos na prévia.");
                        }
                    }
                    fields = null;
                }
                if (stack.isEmpty()) valid = true;
            } else if (stack.isEmpty()) {
                throw invalid();
            } else if (stack.size() == 2 && fields != null && stack.peek().equals("VEVENT")) {
                fields.putIfAbsent(name, new Property(value, timezone(head)));
            }
        }
        if (!valid || !stack.isEmpty()) throw invalid();
        return new FilePreview(List.copyOf(occurrences.values()), skipped);
    }

    private static Occurrence occurrence(Map<String, Property> fields, ZoneId zone) {
        String status = value(fields, "STATUS");
        if ("CANCELLED".equalsIgnoreCase(status)) return null;
        String uid = value(fields, "UID");
        var start = fields.get("DTSTART");
        if (uid == null || uid.isBlank() || start == null) return null;
        try {
            String title = summary(value(fields, "SUMMARY"));
            var end = fields.get("DTEND");
            String duration = value(fields, "DURATION");
            var recurrence = fields.get("RECURRENCE-ID");
            if (fields.containsKey("RRULE") && recurrence == null) return null;
            String instance = recurrence == null ? "" : recurrence.value().length() == 8
                    ? day(recurrence.value()).toString() : recurrence.time(zone).toInstant().toString();
            String key = hash(uid + "\n" + instance);
            if (start.value().length() == 8) {
                LocalDate from = day(start.value());
                LocalDate to = end != null ? day(end.value())
                        : from.plusDays(duration == null ? 1 : Duration.parse(duration).toDays());
                if (!to.isAfter(from)) return null;
                return new Occurrence(key, title, null, null, from, to);
            }
            OffsetDateTime from = start.time(zone);
            OffsetDateTime to = end != null ? end.time(zone)
                    : duration != null ? from.plus(Duration.parse(duration)) : from;
            return to.isAfter(from) ? new Occurrence(key, title, from, to, null, null) : null;
        } catch (java.time.DateTimeException | ArithmeticException ignored) {
            return null;
        }
    }

    static String summary(String value) {
        if (value == null || value.isBlank()) return "Sem título";
        String cleaned = value.replace("\\,", ",").replace("\\;", ";").replace("\\n", " ").replace("\\N", " ")
                .replace("\\\\", "\\").replace("\u0000", "").strip();
        return cleaned.isEmpty() ? "Sem título" : cleaned;
    }

    private static LocalDate day(String value) {
        return LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE);
    }

    private static String value(Map<String, Property> fields, String key) {
        Property entry = fields.get(key);
        return entry == null ? null : entry.value();
    }

    private static String timezone(String[] head) {
        for (int index = 1; index < head.length; index++) {
            if (head[index].regionMatches(true, 0, "TZID=", 0, 5)) return head[index].substring(5).replace("\"", "");
        }
        return null;
    }

    static String hash(String key) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static CalendarProblem invalid() {
        return CalendarProblem.invalid("O arquivo não contém um calendário iCalendar válido.");
    }

    private record Property(String value, String zone) {
        OffsetDateTime time(ZoneId fallback) {
            if (value.endsWith("Z")) return LocalDateTime.parse(value.substring(0, value.length() - 1), DATE_TIME)
                    .atOffset(ZoneOffset.UTC);
            return LocalDateTime.parse(value, DATE_TIME).atZone(zone == null ? fallback : ZoneId.of(zone)).toOffsetDateTime();
        }
    }

    record FilePreview(List<Occurrence> occurrences, int skipped) {}

    record Occurrence(String key, String title, OffsetDateTime startsAt, OffsetDateTime endsAt,
            LocalDate startsOn, LocalDate endsOnExclusive) {
        boolean allDay() { return startsOn != null; }

        boolean overlaps(LocalDate week, ZoneId zone) {
            LocalDate end = week.plusWeeks(1);
            if (allDay()) return startsOn.isBefore(end) && endsOnExclusive.isAfter(week);
            return startsAt.isBefore(end.atStartOfDay(zone).toOffsetDateTime())
                    && endsAt.isAfter(week.atStartOfDay(zone).toOffsetDateTime());
        }
    }
}
