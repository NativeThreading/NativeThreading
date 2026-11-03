package com.github.uright008.nt.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NtWorkerAsyncPhaseTest {

    private static final long GUARD_SECONDS = 5;

    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    @AfterEach
    void cleanup() {
        executor.shutdownNow();
    }

    @Test
    void asyncPhaseComputesWhileCallerIsFree() throws Exception {
        CountDownLatch started = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        List<Integer> items = List.of(1, 2, 3, 4);

        NtWorker.Phase<Integer> phase = NtWorker.mapEachAsync(executor, items, item -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return item * 2;
        }, 10);

        // Tasks are already in flight before join() is called.
        assertTrue(started.await(GUARD_SECONDS, TimeUnit.SECONDS), "async phase did not start");
        release.countDown();
        assertEquals(List.of(2, 4, 6, 8), phase.join());
    }

    @Test
    void joinWaitsForSlowWorkerAndKeepsInputOrder() {
        List<Integer> items = List.of(4, 3, 2, 1);
        NtWorker.Phase<Integer> phase = NtWorker.mapEachAsync(executor, items, item -> {
            if (item == 1) sleep(50);
            return item * 10;
        }, 10);
        assertEquals(List.of(40, 30, 20, 10), phase.join());
    }

    @Test
    void emptyPhaseJoinsImmediately() {
        NtWorker.Phase<Integer> phase = NtWorker.mapEachAsync(executor, List.<Integer>of(), item -> item, 10);
        assertEquals(List.of(), phase.join());
    }

    @Test
    void phaseCanOnlyBeJoinedOnce() {
        NtWorker.Phase<Integer> phase = NtWorker.mapEachAsync(executor, List.of(1), item -> item, 10);
        assertEquals(List.of(1), phase.join());
        assertThrows(IllegalStateException.class, phase::join);
    }

    @Test
    void workerFailureIsRethrownByJoin() {
        NtWorker.Phase<Integer> phase = NtWorker.mapEachAsync(executor, List.of(1, 2, 3), item -> {
            if (item == 2) throw new IllegalStateException("boom");
            return item;
        }, 10);
        assertThrows(IllegalStateException.class, phase::join);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
