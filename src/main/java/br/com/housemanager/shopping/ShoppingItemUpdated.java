package br.com.housemanager.shopping;

import java.util.UUID;

public record ShoppingItemUpdated(UUID houseId, UUID itemId, long version) {}
