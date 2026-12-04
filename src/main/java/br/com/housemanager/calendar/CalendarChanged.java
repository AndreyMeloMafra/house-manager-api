package br.com.housemanager.calendar;

import java.util.UUID;

public record CalendarChanged(UUID houseId, UUID onlyUser) {}
