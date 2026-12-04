package br.com.housemanager.task;

import java.util.UUID;

public record TaskCreated(UUID houseId, UUID taskId, long version) {}
