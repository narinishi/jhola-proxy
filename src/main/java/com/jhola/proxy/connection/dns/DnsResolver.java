package com.jhola.proxy.connection.dns;

import java.net.InetAddress;

import com.jhola.proxy.Context;

public interface DnsResolver {
    InetAddress[] lookupNetIP(Context ctx, String network, String host) throws Exception;
}