package com.jhola.proxy.fallback;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class FallbackAgent {
    @JsonProperty("name")
    private String name;

    @JsonProperty("ip")
    private String ip;

    @JsonProperty("port")
    private int port;

    private static final String AGENT_SUFFIX = ".hola.org";

    public String getName() { return name; }
    public String getIp() { return ip; }
    public int getPort() { return port; }

    public void setName(String name) { this.name = name; }
    public void setIp(String ip) { this.ip = ip; }
    public void setPort(int port) { this.port = port; }

    public String hostname() {
        return name + AGENT_SUFFIX;
    }

    public String netAddr() {
        return ip + ":" + port;
    }

    public String toString() {
        return hostname() + " (" + netAddr() + ")";
    }
}