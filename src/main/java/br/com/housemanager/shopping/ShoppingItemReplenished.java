package br.com.housemanager.shopping;

import java.util.UUID;

public record ShoppingItemReplenished(long id, UUID houseId, UUID itemId, long version) {}
