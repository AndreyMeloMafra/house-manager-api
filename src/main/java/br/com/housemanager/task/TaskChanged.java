package br.com.housemanager.task;

import java.util.UUID;

public record TaskChanged(UUID houseId, UUID taskId, long version) {}
