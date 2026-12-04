package br.com.housemanager.house;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import br.com.housemanager.member.MemberRemoved;
import br.com.housemanager.member.MemberRoleChanged;
import br.com.housemanager.shopping.ShoppingItemCreated;
import br.com.housemanager.shopping.ShoppingItemInvalidated;
import br.com.housemanager.shopping.ShoppingItemUpdated;
import br.com.housemanager.finance.ExpenseChanged;
import br.com.housemanager.finance.IncomeChanged;
import br.com.housemanager.calendar.CalendarChanged;
import br.com.housemanager.meal.MealPlanChanged;
import br.com.housemanager.maintenance.MaintenanceRegistered;
import br.com.housemanager.task.TaskChanged;
import br.com.housemanager.task.TaskCreated;
import org.springframework.context.event.EventListener;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
class HouseSocket extends TextWebSocketHandler implements HandshakeInterceptor {
    private static final String HTTP_SESSION = HouseSocket.class.getName() + ".httpSession";
    private final Map<String, Client> clients = new ConcurrentHashMap<>();
    private final HouseService houses;
    private final JsonMapper json = JsonMapper.builder().build();

    HouseSocket(HouseService houses) {
        this.houses = houses;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
            Map<String, Object> attributes) {
        if (!(request instanceof ServletServerHttpRequest servlet)
                || !(request.getPrincipal() instanceof Authentication auth)
                || !(auth.getPrincipal() instanceof OidcUser)) return false;
        HttpSession http = servlet.getServletRequest().getSession(false);
        if (http == null) return false;
        attributes.put(HTTP_SESSION, http);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
            Exception exception) {
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.setTextMessageSizeLimit(1024);
        Authentication auth = (Authentication) session.getPrincipal();
        clients.put(session.getId(), new Client(
                new ConcurrentWebSocketSessionDecorator(session, 3_000, 16_384),
                (HttpSession) session.getAttributes().get(HTTP_SESSION),
                houses.identity((OidcUser) auth.getPrincipal()), ConcurrentHashMap.newKeySet()));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session.getId());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        Client client = clients.get(session.getId());
        if (client == null || !client.authenticated()) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        if (message.getPayload().equals("ping")) {
            send(client, Map.of("type", "pong"));
            return;
        }
        UUID houseId;
        String type;
        try {
            var command = json.readTree(message.getPayload());
            houseId = UUID.fromString(command.path("houseId").asText());
            type = command.path("type").asText();
        } catch (IllegalArgumentException | JacksonException ex) {
            send(client, Map.of("type", "error", "code", "INVALID_COMMAND"));
            return;
        }
        if (type.equals("unsubscribe")) {
            client.houses().remove(houseId);
            send(client, Map.of("type", "unsubscribed", "houseId", houseId));
        } else if (type.equals("subscribe") && houses.canAccess(client.userId(), houseId)) {
            client.houses().add(houseId);
            send(client, Map.of("type", "subscribed", "houseId", houseId));
        } else {
            send(client, Map.of("type", "error", "code", "SUBSCRIPTION_DENIED"));
        }
    }

    @TransactionalEventListener
    public void updated(HouseService.HouseUpdated event) {
        Map<String, Object> data = Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "house.updated",
                "resourceId", event.houseId(), "version", event.version());
        sendToSubscribers(event.houseId(), data);
    }

    @TransactionalEventListener
    public void shoppingItemCreated(ShoppingItemCreated event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "shopping.item.created",
                "resourceId", event.itemId(), "version", event.version()));
    }

    @TransactionalEventListener
    public void shoppingItemUpdated(ShoppingItemUpdated event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "shopping.item.updated",
                "resourceId", event.itemId(), "version", event.version()));
    }

    @TransactionalEventListener
    public void taskCreated(TaskCreated event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "task.created",
                "resourceId", event.taskId(), "version", event.version()));
    }

    @TransactionalEventListener
    public void taskChanged(TaskChanged event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "task.updated",
                "resourceId", event.taskId(), "version", event.version()));
    }

    @EventListener
    public void shoppingItemInvalidated(ShoppingItemInvalidated event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", "shopping-outbox-" + event.id(),
                "houseId", event.houseId(), "eventType", event.eventType(),
                "resourceId", event.itemId(), "version", event.version()));
    }

    @TransactionalEventListener
    public void roleChanged(MemberRoleChanged event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "house.member.role_changed",
                "resourceId", event.userId()));
    }

    @TransactionalEventListener
    public void memberRemoved(MemberRemoved event) {
        Map<String, Object> data = Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "house.member.removed",
                "resourceId", event.userId());
        for (Client client : clients.values()) {
            if (!event.userId().equals(client.userId())) continue;
            client.houses().remove(event.houseId());
            deliver(client, data);
        }
        sendToSubscribers(event.houseId(), data);
    }

    @TransactionalEventListener
    public void financeChanged(ExpenseChanged event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "finance.expenses.changed"), true);
    }

    @TransactionalEventListener
    public void financeIncomeChanged(IncomeChanged event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "finance.income.changed", "month", event.month()), true);
    }

    @EventListener
    public void maintenanceRegistered(MaintenanceRegistered event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", event.id(),
                "houseId", event.houseId(), "eventType", event.eventType(), "resourceId", event.caseId()));
    }

    @TransactionalEventListener
    public void mealPlanChanged(MealPlanChanged event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "meal.plan.changed"));
    }

    @TransactionalEventListener
    public void calendarChanged(CalendarChanged event) {
        sendToSubscribers(event.houseId(), Map.of("type", "invalidate", "eventId", UUID.randomUUID(),
                "houseId", event.houseId(), "eventType", "calendar.events.changed"), false, event.onlyUser());
    }

    private void sendToSubscribers(UUID houseId, Map<String, Object> data) {
        sendToSubscribers(houseId, data, false);
    }

    private void sendToSubscribers(UUID houseId, Map<String, Object> data, boolean financeOnly) {
        sendToSubscribers(houseId, data, financeOnly, null);
    }

    private void sendToSubscribers(UUID houseId, Map<String, Object> data, boolean financeOnly, UUID onlyUser) {
        for (Client client : clients.values()) {
            if (!client.houses().contains(houseId) || onlyUser != null && !onlyUser.equals(client.userId())) continue;
            try {
                if (!client.authenticated()) {
                    client.socket().close(CloseStatus.POLICY_VIOLATION);
                } else if (houses.canAccess(client.userId(), houseId)) {
                    if (!financeOnly || houses.canAccessFinance(client.userId(), houseId)) send(client, data);
                } else {
                    client.houses().remove(houseId);
                    send(client, Map.of("type", "error", "code", "SUBSCRIPTION_DENIED"));
                }
            } catch (IOException | RuntimeException failure) {
                drop(client);
            }
        }
    }

    void deleted(HouseDeletionDispatcher.Deletion event) {
        Map<String, Object> data = Map.of("type", "invalidate", "eventId", event.id(),
                "houseId", event.houseId(), "eventType", "house.deleted",
                "resourceId", event.houseId(), "version", event.version());
        for (Client client : clients.values()) {
            if (!event.audience().contains(client.userId())) continue;
            client.houses().remove(event.houseId());
            deliver(client, data);
        }
    }

    private void deliver(Client client, Map<String, Object> data) {
        try {
            if (client.authenticated()) send(client, data);
            else client.socket().close(CloseStatus.POLICY_VIOLATION);
        } catch (IOException | RuntimeException failure) {
            drop(client);
        }
    }

    private void drop(Client client) {
        clients.remove(client.socket().getId(), client);
        try {
            client.socket().close(CloseStatus.SERVER_ERROR);
        } catch (IOException ignored) {
            // Clients reconnect and reload their accessible houses.
        }
    }

    private void send(Client client, Map<String, ?> payload) throws IOException {
        client.socket().sendMessage(new TextMessage(json.writeValueAsString(payload)));
    }

    private record Client(WebSocketSession socket, HttpSession http, UUID userId, Set<UUID> houses) {
        boolean authenticated() {
            try {
                return http.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY) != null;
            } catch (IllegalStateException expired) {
                return false;
            }
        }
    }
}
