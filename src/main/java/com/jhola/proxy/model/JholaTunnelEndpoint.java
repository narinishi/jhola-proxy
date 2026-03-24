package com.jhola.proxy.model;

import java.net.URI;
import java.net.URISyntaxException;

public record JholaTunnelEndpoint(String host, int port, String tlsName) {

    public URI uri() {
        String scheme = (tlsName != null && !tlsName.isEmpty()) ? "https" : "http";
        String hostPart = (tlsName != null && !tlsName.isEmpty()) ? tlsName : host;
        try {
            return new URI(scheme, null, hostPart, port, null, null, null);
        } catch (URISyntaxException e) {
            throw new RuntimeException(e);
        }
    }

    public String netAddr() {
        return host + ":" + port;
    }

    public String toString() {
        return uri().toString();
    }
}