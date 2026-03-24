package com.jhola.proxy;

import java.util.*;
import java.util.concurrent.*;
import java.time.Duration;

public class Context {

    public interface Canceller {
        void cancel();
    }

    public static final Context EMPTY = new Context(null, -1);

    private final Context parent;
    private final long deadlineNanos;  // System.nanoTime() based
    private volatile boolean cancelled;
    private final List<Canceller> cancellers = new ArrayList<>();
    private final Object lock = new Object();

    private Context(Context parent, long deadlineNanos) {
        this.parent = parent;
        this.deadlineNanos = deadlineNanos;
    }

    public static Context current() {
        return EMPTY;
    }

    public static Context background() {
        return EMPTY;
    }

    public Context withCancel() {
        synchronized (lock) {
            if (isCancelled()) {
                return this;
            }
            Context ctx = new Context(this, deadlineNanos);
            ctx.cancellers.add(() -> ctx.cancelled = true);
            return ctx;
        }
    }

    public Context withDeadline(Duration deadline) {
        if (deadline == null || deadline.isNegative()) {
            return this;
        }

        long newDeadline = System.nanoTime() + deadline.toNanos();
        long effectiveDeadline = deadlineNanos > 0 
            ? Math.min(deadlineNanos, newDeadline) 
            : newDeadline;

        Context ctx = new Context(this, effectiveDeadline);
        ctx.cancellers.add(() -> ctx.cancelled = true);
        return ctx;
    }

    public Context withTimeout(Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            return this;
        }
        return withDeadline(timeout);
    }

    // public Context withValue(String key, Object value) {
    //     Context ctx = new Context(this, deadlineNanos);
    //     ctx.cancelled = this.cancelled;
    //     return new ValueContext(ctx, key, value);
    // }

    public void cancel() {
        synchronized (lock) {
            if (cancelled) return;
            cancelled = true;
            for (Canceller c : cancellers) {
                c.cancel();
            }
        }
    }

    public boolean isCancelled() {
        if (cancelled) return true;

        if (deadlineNanos > 0 && System.nanoTime() > deadlineNanos) {
            cancel();
            return true;
        }

        if (parent != null) {
            return parent.isCancelled();
        }
        return false;
    }

    public void throwIfCancelled() throws CancellationException {
        if (isCancelled()) {
            throw new CancellationException();
        }
    }

    public void checkDeadline() throws TimeoutException {
        if (deadlineNanos > 0) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                cancel();
                throw new TimeoutException("Deadline exceeded");
            }
        }
    }

    public long remainingTimeMillis() {
        long nanos = remainingTimeNanos();
        return nanos < 0 ? Long.MAX_VALUE : nanos / 1_000_000;
    }

    public long remainingTimeNanos() {
        if (deadlineNanos <= 0) return -1;
        long remaining = deadlineNanos - System.nanoTime();
        return remaining > 0 ? remaining : 0;
    }

    public Optional<Duration> getDeadline() {
        if (deadlineNanos <= 0) return Optional.empty();
        return Optional.of(Duration.ofNanos(deadlineNanos - System.nanoTime()));
    }

    // private static class ValueContext extends Context {
    //     private final String key;
    //     private final Object value;

    //     ValueContext(Context parent, String key, Object value) {
    //         super(parent, parent.deadlineNanos);
    //         this.key = key;
    //         this.value = value;
    //     }
    // }
}