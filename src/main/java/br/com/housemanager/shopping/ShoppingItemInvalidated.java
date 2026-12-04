package br.com.housemanager.shopping;

import java.util.UUID;

public record ShoppingItemInvalidated(long id, UUID houseId, UUID itemId, long version, String eventType) {}
