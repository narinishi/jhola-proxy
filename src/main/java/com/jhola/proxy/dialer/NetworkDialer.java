package com.jhola.proxy.dialer;

import java.io.IOException;
import java.net.Socket;

import com.jhola.proxy.Context;

public interface NetworkDialer {
    Socket dialContext(Context ctx, String network, String address) throws IOException;
    Socket dial(String network, String address) throws IOException;
}