package com.jhola.proxy.fallback;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.time.Duration;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class FallbackConfig {
    @JsonProperty("agents")
    private List<FallbackAgent> agents;

    @JsonProperty("updated_ts")
    private long updatedTs;

    @JsonProperty("ttl_ms")
    private long ttlMs;

    public List<FallbackAgent> getAgents() { return agents; }
    public void setAgents(List<FallbackAgent> agents) { this.agents = agents; }
    public void setUpdatedTs(long updatedTs) { this.updatedTs = updatedTs; }
    public void setTtlMs(long ttlMs) { this.ttlMs = ttlMs; }

    public Instant updatedAt() {
        return Instant.ofEpochMilli(updatedTs);
    }

    public Duration ttl() {
        return Duration.ofMillis(ttlMs);
    }

    public boolean expired() {
        return Instant.now().isAfter(updatedAt().plus(ttl()));
    }

    public FallbackConfig shuffled() {
        List<FallbackAgent> shuffledAgents = new java.util.ArrayList<>(agents);
        java.util.Collections.shuffle(shuffledAgents, new java.util.Random());
        FallbackConfig copy = new FallbackConfig();
        copy.setAgents(shuffledAgents);
        copy.setUpdatedTs(updatedTs);
        copy.setTtlMs(ttlMs);
        return copy;
    }
}