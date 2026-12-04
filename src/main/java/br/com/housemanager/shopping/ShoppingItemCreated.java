package br.com.housemanager.shopping;

import java.util.UUID;

public record ShoppingItemCreated(UUID houseId, UUID itemId, long version) {}
