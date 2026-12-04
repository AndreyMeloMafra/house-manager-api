package br.com.housemanager.member;

import java.util.UUID;

public record MemberRemoved(UUID houseId, UUID userId) {}
