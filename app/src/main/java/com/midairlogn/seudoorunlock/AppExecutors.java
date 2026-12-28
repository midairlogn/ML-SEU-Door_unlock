package com.midairlogn.seudoorunlock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public class AppExecutors {

    private static volatile ExecutorService instance;
    private static volatile ExecutorService nfcExecutor;
    private static final AtomicLong NFC_THREAD_ID = new AtomicLong(0);

    private AppExecutors() {}

    /** Shared pool for network and storage work. */
    public static ExecutorService getInstance() {
        if (instance == null) {
            synchronized (AppExecutors.class) {
                if (instance == null) {
                    instance = Executors.newFixedThreadPool(3);
                }
            }
        }
        return instance;
    }

    /**
     * Dedicated single-threaded executor for NFC tag sessions. NFC work must never wait
     * behind network transfers or a blocking BLE flow (a tag held against the lock only
     * stays answerable for a short time), and serializing tag events on one thread lets
     * a newer event supersede an in-flight attempt cleanly.
     */
    public static ExecutorService nfc() {
        if (nfcExecutor == null) {
            synchronized (AppExecutors.class) {
                if (nfcExecutor == null) {
                    nfcExecutor = Executors.newSingleThreadExecutor(runnable ->
                        Threads.newDaemon("nfc-pipeline-" + NFC_THREAD_ID.incrementAndGet(), runnable));
                }
            }
        }
        return nfcExecutor;
    }

    private static final class Threads {
        private Threads() {}

        static Thread newDaemon(String name, Runnable runnable) {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        }
    }
}
