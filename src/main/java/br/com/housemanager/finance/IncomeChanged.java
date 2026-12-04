package br.com.housemanager.finance;

import java.util.UUID;

public record IncomeChanged(UUID houseId, String month) {}
