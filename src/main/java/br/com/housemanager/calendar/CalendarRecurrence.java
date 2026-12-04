package br.com.housemanager.calendar;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import tools.jackson.databind.JsonNode;

record CalendarRecurrence(Frequency frequency, LocalDate until) {
    private static final int MAX_OCCURRENCES = 366;

    enum Frequency { DAILY, WEEKLY, MONTHLY }

    static CalendarRecurrence parse(JsonNode node) {
        if (node.isMissingNode()) return null;
        if (!node.isObject() || node.properties().stream().anyMatch(field -> !Set.of("frequency", "until").contains(field.getKey()))
                || !node.path("frequency").isTextual() || !node.path("until").isTextual()) {
            throw CalendarProblem.invalid("Informe a frequência e a data final da recorrência.");
        }
        Frequency frequency;
        try {
            frequency = Frequency.valueOf(node.path("frequency").asText());
        } catch (IllegalArgumentException failure) {
            throw CalendarProblem.invalid("Selecione uma frequência válida.");
        }
        return new CalendarRecurrence(frequency, CalendarInput.day(node.path("until").asText()));
    }

    List<CalendarInput> occurrences(CalendarInput first, ZoneId zone) {
        ZonedDateTime start = first.startsAt().atZoneSameInstant(zone);
        ZonedDateTime end = first.endsAt().atZoneSameInstant(zone);
        LocalDate date = start.toLocalDate();
        if (until.isBefore(next(date, 1))) {
            throw CalendarProblem.invalid("A data final deve incluir ao menos uma repetição.");
        }
        long durationInDays = ChronoUnit.DAYS.between(date, end.toLocalDate());
        var result = new ArrayList<CalendarInput>();
        result.add(first);
        for (int index = 1; !next(date, index).isAfter(until); index++) {
            if (index == MAX_OCCURRENCES) throw CalendarProblem.invalid("A recorrência pode ter até 366 ocorrências.");
            LocalDate occurrenceDate = next(date, index);
            var from = inHouseTime(start, occurrenceDate);
            var to = inHouseTime(end, occurrenceDate.plusDays(durationInDays));
            if (!to.isAfter(from)) throw CalendarProblem.invalid("A recorrência contém um intervalo inválido no fuso da casa.");
            result.add(new CalendarInput(first.title(), first.kind(), first.visibility(), first.status(), false,
                    from, to, null, null, first.participantIds()));
        }
        return result;
    }

    private LocalDate next(LocalDate date, int index) {
        return switch (frequency) {
            case DAILY -> date.plusDays(index);
            case WEEKLY -> date.plusWeeks(index);
            case MONTHLY -> date.plusMonths(index);
        };
    }

    private static OffsetDateTime inHouseTime(ZonedDateTime value, LocalDate date) {
        var local = date.atTime(value.toLocalTime());
        if (value.getZone().getRules().getValidOffsets(local).isEmpty()) {
            throw CalendarProblem.invalid("Uma ocorrência cai em um horário inexistente no fuso da casa.");
        }
        return ZonedDateTime.ofLocal(local, value.getZone(), value.getOffset()).toOffsetDateTime();
    }
}
