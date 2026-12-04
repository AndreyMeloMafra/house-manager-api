package br.com.housemanager.member;

import java.util.UUID;

public record MemberRoleChanged(UUID houseId, UUID userId) {}
