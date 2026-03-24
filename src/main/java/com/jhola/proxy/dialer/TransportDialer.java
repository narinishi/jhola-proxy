package com.jhola.proxy.dialer;

import okhttp3.OkHttpClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import com.jhola.proxy.AuthProvider;
import com.jhola.proxy.Context;

/**
 * A dialer that uses the configured OkHttp client's proxy settings.
 * This is used when nested proxying is enabled.
 */
public class TransportDialer implements NetworkDialer {
    private final OkHttpClient httpClient;
    private final AuthProvider authProvider;

    public TransportDialer(OkHttpClient httpClient, AuthProvider authProvider) {
        this.httpClient = httpClient;
        this.authProvider = authProvider;
    }

    @Override
    public Socket dial(String network, String address) 
            throws IOException {
        return dialContext(Context.current(), network, address);
    }

    @Override
    public Socket dialContext(Context ctx, String network, String address)
            throws IOException {
        ctx.throwIfCancelled();

        String[] hostPort = address.split(":");
        String host = hostPort[0];
        int port = hostPort.length > 1 ? Integer.parseInt(hostPort[1]) : 80;

        Proxy proxy = httpClient.proxy();
        if (proxy != null && proxy.type() == Proxy.Type.HTTP) {
            java.net.InetSocketAddress proxyAddr = 
                (java.net.InetSocketAddress) proxy.address();
            Socket socket = new java.net.Socket();

            int connectTimeout = (int) Math.min(ctx.remainingTimeMillis(), 30000);
            socket.connect(proxyAddr, connectTimeout);

            java.io.OutputStream out = socket.getOutputStream();
            StringBuilder connectRequest = new StringBuilder();
            connectRequest.append("CONNECT ").append(host).append(":").append(port)
                .append(" HTTP/1.1\r\n");
            connectRequest.append("Host: ").append(host).append(":").append(port)
                .append("\r\n");
            connectRequest.append("Proxy-Connection: Keep-Alive\r\n");

            if (authProvider != null) {
                String auth = authProvider.get();
                if (auth != null && !auth.isEmpty()) {
                    connectRequest.append("Proxy-Authorization: ").append(auth)
                        .append("\r\n");
                }
            }

            connectRequest.append("\r\n");
            out.write(connectRequest.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();

            BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            String statusLine = reader.readLine();
            if (statusLine == null || !statusLine.startsWith("HTTP/1.1 200")) {
                socket.close();
                throw new IOException("Proxy tunnel failed: " + statusLine);
            }

            while (true) {
                String line = reader.readLine();
                if (line == null || line.isEmpty()) break;
            }

            return socket;
        } else {
            Socket socket = new java.net.Socket();
            int connectTimeout = (int) Math.min(ctx.remainingTimeMillis(), 30000);
            socket.connect(new InetSocketAddress(host, port), connectTimeout);
            return socket;
        }
    }
}