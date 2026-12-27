// SPDX-FileCopyrightText: Copyright (C) 2020 The HMCL Authors
// SPDX-License-Identifier: GPL-3.0-or-later WITH AdditionRef-HMCL
package org.jackhuang.hmcl.util.javafx;

import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.ObjectBinding;
import org.jackhuang.hmcl.task.Schedulers;
import org.jackhuang.hmcl.util.function.ExceptionalFunction;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * @author yushijinhun
 */
public final class ObservableCache<K, V, E extends Exception> {

    private final ReentrantLock lock = new ReentrantLock();
    private final ExceptionalFunction<K, V, E> source;
    private final BiConsumer<K, Throwable> exceptionHandler;
    private final V fallbackValue;
    private final Executor executor;
    private final Function<K, Optional<ExpiringValue<V>>> restore;
    private final Duration lifetime;
    private final ObservableHelper observable = new ObservableHelper();
    private final Map<K, ExpiringValue<V>> cache = new HashMap<>();
    private final Map<K, CompletableFuture<V>> pendings = new HashMap<>();
    private final Map<K, Boolean> invalidated = new HashMap<>();
    private long scheduledRetry = System.nanoTime();

    public ObservableCache(ExceptionalFunction<K, V, E> source, BiConsumer<K, Throwable> exceptionHandler, V fallbackValue, Executor executor) {
        this(source, exceptionHandler, fallbackValue, executor, null);
    }

    public ObservableCache(ExceptionalFunction<K, V, E> source, BiConsumer<K, Throwable> exceptionHandler,
                           V fallbackValue, Executor executor, Function<K, Optional<V>> restore) {
        this(source, exceptionHandler, fallbackValue, executor, null,
                restore == null ? null : key -> restore.apply(key).map(value -> new ExpiringValue<>(value, Instant.MAX)));
    }

    ObservableCache(ExceptionalFunction<K, V, E> source, BiConsumer<K, Throwable> exceptionHandler,
                    V fallbackValue, Executor executor, Duration lifetime, Function<K, Optional<ExpiringValue<V>>> restore) {
        this.source = source;
        this.exceptionHandler = exceptionHandler;
        this.fallbackValue = fallbackValue;
        this.executor = executor;
        this.lifetime = lifetime;
        this.restore = restore;
    }

    public Optional<V> getImmediately(K key) {
        lock.lock();
        try {
            return Optional.ofNullable(freshEntry(key)).map(ExpiringValue::value);
        } finally {
            lock.unlock();
        }
    }

    public void put(K key, V value) {
        lock.lock();
        try {
            cache.put(key, newEntry(value));
            invalidated.remove(key);
        } finally {
            lock.unlock();
        }
        Platform.runLater(observable::invalidate);
    }

    private ExpiringValue<V> newEntry(V value) {
        return new ExpiringValue<>(value, lifetime == null ? Instant.MAX : Instant.now().plus(lifetime));
    }

    private ExpiringValue<V> freshEntry(K key) {
        var entry = cache.get(key);
        if (entry != null && lifetime != null && !entry.expiresAt().isAfter(Instant.now())) {
            cache.remove(key);
            invalidated.remove(key);
            return null;
        }
        return entry;
    }

    private CompletableFuture<V> query(K key, Executor executor, boolean synchronous) {
        CompletableFuture<V> future;
        lock.lock();
        try {
            CompletableFuture<V> prev = pendings.get(key);
            if (prev != null) {
                return prev;
            } else {
                future = new CompletableFuture<>();
                pendings.put(key, future);
            }
        } finally {
            lock.unlock();
        }

        Runnable lookup = () -> {
            V result;
            try {
                result = source.apply(key);
            } catch (Throwable ex) {
                fail(key, future, ex);
                return;
            }
            complete(key, future, newEntry(result));
        };

        Runnable restoreOrLookup = () -> {
            if (restore != null && getImmediately(key).isEmpty()) {
                Optional<ExpiringValue<V>> restored;
                try {
                    restored = restore.apply(key);
                } catch (Throwable error) {
                    fail(key, future, error);
                    return;
                }
                if (restored.isPresent()) {
                    complete(key, future, restored.get());
                    return;
                }
            }
            if (synchronous) lookup.run();
            else submit(key, future, executor, lookup);
        };

        if (synchronous) restoreOrLookup.run();
        else if (restore != null) submit(key, future, Schedulers.io(), restoreOrLookup);
        else submit(key, future, executor, lookup);
        return future;
    }

    private void submit(K key, CompletableFuture<V> future, Executor executor, Runnable task) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException error) {
            fail(key, future, error);
        }
    }

    private void complete(K key, CompletableFuture<V> future, ExpiringValue<V> result) {
        lock.lock();
        try {
            cache.put(key, result);
            invalidated.remove(key);
            pendings.remove(key, future);
        } finally {
            lock.unlock();
        }
        future.complete(result.value());
        Platform.runLater(observable::invalidate);
    }

    private void fail(K key, CompletableFuture<V> future, Throwable error) {
        lock.lock();
        try {
            pendings.remove(key, future);
            if (error instanceof RetryAt retry) {
                long delay = retry.deadline - System.nanoTime();
                if (delay <= 0) {
                    Platform.runLater(observable::invalidate);
                } else if (retry.deadline - scheduledRetry > 0) {
                    scheduledRetry = retry.deadline;
                    CompletableFuture.delayedExecutor(delay, TimeUnit.NANOSECONDS)
                            .execute(() -> Platform.runLater(observable::invalidate));
                }
            }
        } finally {
            lock.unlock();
        }
        future.completeExceptionally(error);
        exceptionHandler.accept(key, error);
    }

    public V get(K key) {
        lock.lock();
        try {
            var cached = freshEntry(key);
            if (cached != null && !invalidated.containsKey(key)) {
                return cached.value();
            }
        } finally {
            lock.unlock();
        }

        try {
            return query(key, executor, true).join();
        } catch (CompletionException | CancellationException ignored) {
        }

        return getImmediately(key).orElse(fallbackValue);
    }

    public V getDirectly(K key) throws E {
        V result = source.apply(key);
        put(key, result);
        return result;
    }

    public ObjectBinding<V> binding(K key) {
        return binding(key, false);
    }

    /**
     * @param quiet if true, calling get() on the returned binding won't toggle a query
     */
    public ObjectBinding<V> binding(K key, boolean quiet) {
        // This method is thread-safe because ObservableHelper supports concurrent modification
        return Bindings.createObjectBinding(() -> {
            V result;
            boolean refresh;

            lock.lock();
            try {
                var cached = freshEntry(key);
                if (cached == null) {
                    result = fallbackValue;
                    refresh = true;
                } else {
                    result = cached.value();
                    refresh = invalidated.containsKey(key);
                }
            } finally {
                lock.unlock();
            }
            if (!quiet && refresh) {
                query(key, executor, false);
            }
            return result;
        }, observable);
    }

    public void invalidate(K key) {
        lock.lock();
        try {
            if (cache.containsKey(key)) {
                invalidated.put(key, Boolean.TRUE);
            }
        } finally {
            lock.unlock();
        }
        Platform.runLater(observable::invalidate);
    }

    public record ExpiringValue<V>(V value, Instant expiresAt) {
    }

    public static final class RetryAt extends CancellationException {
        private final long deadline;

        public RetryAt(long deadline) {
            this.deadline = deadline;
        }
    }
}
