package br.com.housemanager.maintenance;

import java.util.UUID;

public record MaintenanceRegistered(UUID id, UUID houseId, UUID caseId, String eventType) {}
