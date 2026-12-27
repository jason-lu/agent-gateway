package dev.kualu.web.permission;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Per-process grants. Only registered when {@code agent.store=memory}. */
public class InMemoryToolGrantStore implements ToolGrantStore {

    private final Map<String, Map<ToolGrant, Instant>> byOwner = new ConcurrentHashMap<>();

    @Override
    public List<Stored> listByOwner(String owner) {
        return grants(owner).entrySet().stream()
                .map(entry -> new Stored(entry.getKey(), entry.getValue()))
                .sorted(Comparator.comparing((Stored stored) -> stored.grant().scope())
                        .thenComparing(stored -> stored.grant().server())
                        .thenComparing(stored -> stored.grant().tool()))
                .toList();
    }

    @Override
    public boolean contains(String owner, ToolGrant grant) {
        return grants(owner).containsKey(grant);
    }

    @Override
    public void add(String owner, ToolGrant grant) {
        byOwner.computeIfAbsent(owner, key -> new ConcurrentHashMap<>()).putIfAbsent(grant, Instant.now());
    }

    @Override
    public boolean remove(String owner, ToolGrant grant) {
        Map<ToolGrant, Instant> grants = byOwner.get(owner);
        return grants != null && grants.remove(grant) != null;
    }

    @Override
    public void removeServer(String owner, ToolGrant.Scope scope, String server) {
        Map<ToolGrant, Instant> grants = byOwner.get(owner);
        if (grants != null) {
            grants.keySet().removeIf(grant -> grant.scope() == scope && grant.server().equals(server));
        }
    }

    private Map<ToolGrant, Instant> grants(String owner) {
        return byOwner.getOrDefault(owner, Map.of());
    }
}
