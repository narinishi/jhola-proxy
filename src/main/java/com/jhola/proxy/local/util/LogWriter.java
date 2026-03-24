package com.jhola.proxy.local.util;

import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class LogWriter extends Writer {
    private static final int MAX_LOG_QLEN = 128;
    
    private final Writer delegate;
    private final BlockingQueue<char[]> queue;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CountDownLatch drainLatch = new CountDownLatch(1);
    
    public LogWriter(Writer delegate) {
        this.delegate = delegate;
        this.queue = new LinkedBlockingQueue<>(MAX_LOG_QLEN);
        startWriterThread();
    }
    
    private void startWriterThread() {
        Thread.ofVirtual().start(() -> {
            try {
                while (!closed.get() || !queue.isEmpty()) {
                    char[] chunk = queue.poll(100, TimeUnit.MILLISECONDS);
                    if (chunk != null) {
                        synchronized (lock) {
                            delegate.write(chunk);
                            delegate.flush();
                        }
                    }
                }
            } catch (IOException | InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                drainLatch.countDown();
            }
        });
    }
    
    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        if (closed.get()) {
            throw new IOException("Writer closed");
        }
        
        char[] chunk = new char[len];
        System.arraycopy(cbuf, off, chunk, 0, len);
        
        if (!queue.offer(chunk)) {
            throw new IOException("Writer queue overflow");
        }
    }
    
    @Override
    public void flush() throws IOException {
        delegate.flush();
    }
    
    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            try {
                if (!drainLatch.await(500, TimeUnit.MILLISECONDS)) {
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
    
    private final Object lock = new Object();
}