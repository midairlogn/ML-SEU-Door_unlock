package com.midairlogn.seudoorunlock.nfc;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.NfcA;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.IntentCompat;

import com.midairlogn.seudoorunlock.AppExecutors;
import com.midairlogn.seudoorunlock.api.ApiClient;
import com.midairlogn.seudoorunlock.api.CredentialApi;
import com.midairlogn.seudoorunlock.crypto.CryptoUtils;
import com.midairlogn.seudoorunlock.model.DoorResponse;
import com.midairlogn.seudoorunlock.model.NfcActivationStep;
import com.midairlogn.seudoorunlock.storage.CredentialCache;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class NfcUnlockManager {

    private static final String TAG = "ZL_NfcManager";

    /**
     * Delivered when the lock never answered on any channel. The UI replaces this
     * sentinel with a localized instruction to lift the phone and tap the lock again.
     */
    public static final String MSG_DOOR_NO_RESPONSE = "zl_msg_door_no_response";

    /**
     * Delivered when the tag was read but carries no door-lock identity. The UI
     * replaces this sentinel with a localized explanation.
     */
    public static final String MSG_TAG_NOT_A_DOOR_LOCK = "zl_msg_tag_not_a_door_lock";

    /**
     * Delivered when a tag could not be read well enough to confirm whether it is a
     * door lock (e.g. an unrelated card rejecting page reads, or a brief tap).
     */
    public static final String MSG_TAG_UNREADABLE = "zl_msg_tag_unreadable";

    public static final String MSG_NOT_NFC_A = "zl_msg_not_nfc_a";
    public static final String MSG_NO_CREDENTIALS = "zl_msg_no_credentials";
    public static final String MSG_CMD_BUILD_FAILED = "zl_msg_cmd_build_failed";
    public static final String MSG_TAG_DEVICE_MISMATCH = "zl_msg_tag_device_mismatch";
    public static final String MSG_COMM_FAILED = "zl_msg_comm_failed";

    private static final String DOOR_URI_HOST = "uc-zhuli.whxinna.com";
    private static final int USER_DATA_START_PAGE = 4;
    private static final int DEFAULT_USER_BYTES = 144;
    private static final int PAGE_SIZE = 4;
    private static final int READ_BLOCK_PAGES = 4;
    private static final int ACTIVATION_TIMEOUT_MS = 3000;
    private static final int MAX_ACTIVATION_ROUNDS = 8;

    public interface NfcCallback {
        /**
         * On the main thread, once a tag was accepted and before its first command goes
         * out. Lets the UI switch to the unlock state whatever screen it is showing.
         */
        void onUnlockStarted();
        void onSuccess(DoorResponse response, boolean credentialRefreshed);
        void onError(String message);
    }

    private NfcAdapter nfcAdapter;
    private final CredentialCache cache;
    private final CredentialApi credentialApi;
    private final ExecutorService executor;
    private final Handler mainHandler;
    private volatile NfcCallback pendingCallback;
    /**
     * Monotonic operation id. A newly arrived tag event increments it, which makes the
     * in-flight attempt non-current: it gives itself up at its next checkpoint instead
     * of the new event being swallowed by a busy gate.
     */
    private final AtomicInteger lastOpId = new AtomicInteger(0);
    private final AtomicInteger tagWatchGeneration = new AtomicInteger(0);
    private volatile WeakReference<Activity> readerModeActivityRef;
    private final AtomicBoolean isProcessing = new AtomicBoolean(false);
    private final AtomicBoolean activeUnlockStarted = new AtomicBoolean(false);
    private volatile long lastSuccessUptimeMs = 0L;
    private volatile int lastSuccessDeviceId = 0;

    /** Weakly held activity used for reader-mode toggles during recovery. */
    private volatile WeakReference<Activity> readerHostRef;
    /** True while the host activity is resumed; a paused host must not be toggled. */
    private volatile boolean readerHostActive = false;

    /** Armed while the recovery loop waits for the stack to re-report the tag. */
    private final AtomicReference<RecoveryWaiter> recoveryWaiter = new AtomicReference<>(null);

    /** Brief grace window for rotation / cold-start onResume to attach a reader host. */
    private static final long HOST_ATTACH_WAIT_MS = 600L;
    private static final long HOST_ATTACH_POLL_MS = 50L;

    public NfcUnlockManager(android.content.Context context, CredentialCache cache) {
        this.cache = cache;
        this.credentialApi = new CredentialApi(cache);
        this.executor = AppExecutors.nfc();
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.nfcAdapter = NfcAdapter.getDefaultAdapter(context);
    }

    public void setCallback(NfcCallback callback) {
        this.pendingCallback = callback;
    }

    /**
     * One-shot delivery keyed to an operation generation: the callback is consumed on
     * the main thread at delivery time, so the app-scoped manager never retains an
     * activity-backed callback (and through it a destroyed Activity) after a result has
     * been delivered — yet a callback re-armed by a relaunching activity mid-flight
     * still receives the result. Results of an operation superseded by a newer one are
     * dropped: the newer operation's own delivery owns the UI. isProcessing is cleared
     * BEFORE posting: the UI callback re-enables reader mode on delivery, and that
     * re-enable is skipped while isProcessing is still true.
     */
    private void releaseProcessingIfOwner(int opId, AtomicBoolean opFinished) {
        if (opFinished.compareAndSet(false, true) && opId == lastOpId.get()) {
            activeUnlockStarted.set(false);
            isProcessing.set(false);
        }
    }

    private void deliverSuccess(int opId, int deviceId, AtomicBoolean opFinished,
                                DoorResponse response, boolean credentialRefreshed) {
        if (response != null && opId == lastOpId.get()) {
            lastSuccessDeviceId = deviceId;
            lastSuccessUptimeMs = SystemClock.uptimeMillis();
        }
        releaseProcessingIfOwner(opId, opFinished);
        mainHandler.post(() -> {
            NfcCallback callback = pendingCallback;
            if (callback == null) {
                Log.d(TAG, "Dropping NFC result: no callback registered");
                return;
            }
            if (opId != lastOpId.get()) {
                Log.d(TAG, "Dropping stale NFC result: superseded by a newer operation");
                return;
            }
            pendingCallback = null;
            callback.onSuccess(response, credentialRefreshed);
        });
    }

    private void deliverError(int opId, AtomicBoolean opFinished, String message) {
        releaseProcessingIfOwner(opId, opFinished);
        mainHandler.post(() -> {
            NfcCallback callback = pendingCallback;
            if (callback == null) {
                Log.d(TAG, "Dropping NFC result: no callback registered");
                return;
            }
            if (opId != lastOpId.get()) {
                Log.d(TAG, "Dropping stale NFC result: superseded by a newer operation");
                return;
            }
            pendingCallback = null;
            callback.onError(message);
        });
    }

    public boolean isProcessing() {
        return isProcessing.get();
    }

    /** True once the current in-flight operation has been accepted as a door tag. */
    public boolean hasActiveUnlock() {
        return isProcessing.get() && activeUnlockStarted.get();
    }

    public boolean isNfcSupported() {
        return nfcAdapter != null;
    }

    public boolean isNfcEnabled() {
        return nfcAdapter != null && nfcAdapter.isEnabled();
    }

    public void enableReaderMode(Activity activity, NfcCallback callback) {
        if (nfcAdapter == null) {
            callback.onError("NFC not supported");
            return;
        }
        this.pendingCallback = callback;
        this.readerHostRef = new WeakReference<>(activity);
        this.readerHostActive = true;
        enableReaderModeNow(activity);
    }

    public void disableReaderMode(Activity activity) {
        Activity armed = readerModeActivityRef != null ? readerModeActivityRef.get() : null;
        if (nfcAdapter != null && armed == activity) {
            try {
                nfcAdapter.disableReaderMode(activity);
                Log.d(TAG, "Reader mode disabled");
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to disable reader mode", e);
            } finally {
                readerModeActivityRef = null;
            }
        }
    }

    /** Tracks the resumed activity so recovery toggles never hold a destroyed one. */
    public void attachReaderHost(Activity activity) {
        readerHostRef = new WeakReference<>(activity);
        readerHostActive = true;
    }

    public void detachReaderHost(Activity activity) {
        Activity host = readerHostRef != null ? readerHostRef.get() : null;
        if (host == activity) {
            readerHostRef = null;
            readerHostActive = false;
        }
    }

    private static int readerModeFlags() {
        return NfcAdapter.FLAG_READER_NFC_A
            | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
            | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS;
    }

    private static Bundle readerModeOptions() {
        Bundle options = new Bundle();
        // Presence checks probe the tag between commands and can disturb the custom
        // exchange while the lock acts; stretch the interval to leave the field alone.
        options.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY,
            NfcOpenPolicy.PRESENCE_CHECK_DELAY_MS);
        return options;
    }

    /**
     * Arms the reader for a screen that must not run the unlock itself (Settings). The tag
     * is only reported — on the main thread — so the screen can step aside: the main
     * screen arms its own reader on resume and the stack re-reports the tag still in the
     * field, the same re-report the recovery toggle relies on. Unlocking on the tag here
     * would be pointless: the platform drops that tag connection when this screen pauses.
     */
    public void enableTagWatch(Activity activity, Runnable onTagDiscovered) {
        if (nfcAdapter == null || !nfcAdapter.isEnabled()) return;
        final int generation = tagWatchGeneration.incrementAndGet();
        try {
            nfcAdapter.enableReaderMode(activity, tag -> {
                if (generation != tagWatchGeneration.get()) return;
                if (NfcOpenPolicy.isInPostSuccessCooldown(lastSuccessUptimeMs, SystemClock.uptimeMillis())) {
                    Log.d(TAG, "Ignoring tag watch event during post-success cooldown");
                    return;
                }
                executor.execute(() -> {
                    if (generation != tagWatchGeneration.get()) return;
                    if (isDoorLockTag(tag)) {
                        mainHandler.post(() -> {
                            if (generation == tagWatchGeneration.get()) {
                                onTagDiscovered.run();
                            }
                        });
                    }
                });
            }, readerModeFlags(), readerModeOptions());
            readerModeActivityRef = new WeakReference<>(activity);
        } catch (RuntimeException e) {
            Activity armed = readerModeActivityRef != null ? readerModeActivityRef.get() : null;
            if (armed == activity) readerModeActivityRef = null;
            Log.w(TAG, "Failed to arm the tag watch", e);
        }
    }

    public void disableTagWatch(Activity activity) {
        tagWatchGeneration.incrementAndGet();
        if (nfcAdapter == null) return;
        try {
            nfcAdapter.disableReaderMode(activity);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to disarm the tag watch", e);
        } finally {
            Activity armed = readerModeActivityRef != null ? readerModeActivityRef.get() : null;
            if (armed == activity) readerModeActivityRef = null;
        }
    }

    private boolean isDoorLockTag(Tag tag) {
        NfcA nfcA = NfcA.get(tag);
        if (nfcA == null) return false;
        try {
            nfcA.connect();
            nfcA.setTimeout(NfcOpenPolicy.INTENT_TIMEOUT_MS);
            return readDeviceIdFromTag(nfcA) != 0;
        } catch (Exception e) {
            Log.d(TAG, "Ignoring non-door tag in tag watch: " + e.getMessage());
            return false;
        } finally {
            try {
                nfcA.close();
            } catch (Exception ignored) {}
        }
    }

    private void enableReaderModeNow(Activity activity) {
        try {
            nfcAdapter.enableReaderMode(activity, this::onReaderModeTagDiscovered,
                readerModeFlags(), readerModeOptions());
            readerModeActivityRef = new WeakReference<>(activity);
            Log.d(TAG, "Reader mode enabled");
        } catch (RuntimeException e) {
            Activity armed = readerModeActivityRef != null ? readerModeActivityRef.get() : null;
            if (armed == activity) readerModeActivityRef = null;
            Log.w(TAG, "Failed to enable reader mode", e);
        }
    }

    private void onReaderModeTagDiscovered(Tag tag) {
        // While the recovery loop waits for the stack to re-report the tag, hand the
        // event straight to it instead of starting another pipeline run.
        RecoveryWaiter waiter = recoveryWaiter.get();
        if (waiter != null && waiter.offer(tag)) {
            return;
        }
        if (NfcOpenPolicy.isInPostSuccessCooldown(lastSuccessUptimeMs, SystemClock.uptimeMillis())) {
            Log.d(TAG, "Ignoring reader-mode tag during post-success cooldown");
            return;
        }
        handleTagDiscovered(tag, 0, NfcTagSource.READER_MODE);
    }

    public boolean handleIntent(Intent intent, NfcCallback callback) {
        pendingCallback = callback;
        if (intent == null) return false;
        String action = intent.getAction();
        if (NfcAdapter.ACTION_TAG_DISCOVERED.equals(action)
            || NfcAdapter.ACTION_TECH_DISCOVERED.equals(action)
            || NfcAdapter.ACTION_NDEF_DISCOVERED.equals(action)) {
            Tag tag = IntentCompat.getParcelableExtra(intent, NfcAdapter.EXTRA_TAG, Tag.class);
            if (tag != null) {
                // The NDEF dispatch already carries the parsed tag contents: resolving
                // the device id from the intent keeps the unlock command as the first
                // thing sent to the tag on this channel.
                int preParsedDeviceId = extractDeviceIdFromIntent(intent);
                if (NfcOpenPolicy.shouldIgnoreDuplicateIntent(
                        preParsedDeviceId, lastSuccessDeviceId,
                        lastSuccessUptimeMs, SystemClock.uptimeMillis())) {
                    Log.d(TAG, "Ignoring duplicate intent for recently unlocked door");
                    return false;
                }
                return handleTagDiscovered(tag, preParsedDeviceId, NfcTagSource.INTENT);
            }
        }
        return false;
    }

    private boolean handleTagDiscovered(Tag tag, int preParsedDeviceId, NfcTagSource source) {
        // One-shot delivery consumes the callback after a result; between consumption
        // and the UI-side re-arm a tap would unlock the door with no listener to show
        // the outcome. Ignore those taps instead.
        if (pendingCallback == null) {
            Log.d(TAG, "No callback registered, ignoring tag discovery");
            return false;
        }

        final int opId = lastOpId.incrementAndGet();
        // Wake any superseded recovery poll immediately so the new tag is not queued
        // behind the old timeout (and so a reader-mode tag isn't swallowed by it).
        cancelRecoveryWaiter();
        activeUnlockStarted.set(false);
        isProcessing.set(true);
        final AtomicBoolean opFinished = new AtomicBoolean(false);
        final AtomicBoolean opNotified = new AtomicBoolean(false);

        // If the intent already carried a validated door-lock device_id, notify
        // immediately so the UI switches to the NFC view without waiting for I/O.
        // For reader-mode tags, defer notification until the tag is confirmed to
        // be a door lock so unrelated NFC-A cards never flip tabs or cancel BLE.
        if (preParsedDeviceId != 0 && opNotified.compareAndSet(false, true)) {
            notifyUnlockStarted(opId);
        }
        executor.execute(() -> runTagPipeline(tag, preParsedDeviceId, source, opId, opFinished, opNotified));
        return true;
    }

    /**
     * Runs inline when the tag arrived through intent dispatch (main thread) and is
     * posted otherwise (reader mode delivers on a binder thread). A superseded
     * operation's notice is skipped; the superseding one carries its own.
     */
    private void notifyUnlockStarted(int opId) {
        if (opId == lastOpId.get()) {
            activeUnlockStarted.set(true);
        }
        Runnable notice = () -> {
            if (opId != lastOpId.get()) return;
            NfcCallback callback = pendingCallback;
            if (callback != null) callback.onUnlockStarted();
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            notice.run();
        } else {
            mainHandler.post(notice);
        }
    }

    private void runTagPipeline(Tag tag, int preParsedDeviceId, NfcTagSource source,
                                int opId, AtomicBoolean opFinished, AtomicBoolean opNotified) {
        try {
            AttemptResult first = attemptOnTag(tag, preParsedDeviceId, source, opId, opFinished, opNotified);
            if (first.delivered) return;
            if (!isCurrent(opId)) return;

            // The lock did not answer. Toggling the reader off and on forces the NFC
            // stack to re-evaluate the tag that is still in the field (most stacks do
            // not re-report a present tag on their own), yielding a clean channel to
            // retry on without the user lifting the phone.
            Tag recovered = awaitRecoveredTag(opId);
            if (recovered == null) {
                deliverError(opId, opFinished,
                    first.deviceId != 0 ? MSG_DOOR_NO_RESPONSE : MSG_TAG_UNREADABLE);
                return;
            }
            Log.d(TAG, "Tag re-reported on a clean channel, retrying");
            AttemptResult second = attemptOnTag(recovered, first.deviceId, NfcTagSource.RECOVERY,
                opId, opFinished, opNotified);
            if (!second.delivered) {
                deliverError(opId, opFinished,
                    second.deviceId != 0 ? MSG_DOOR_NO_RESPONSE : MSG_TAG_UNREADABLE);
            }
        } catch (NfcSupersedException e) {
            Log.d(TAG, "NFC attempt superseded by a newer tag event, giving up");
        } finally {
            releaseProcessingIfOwner(opId, opFinished);
        }
    }

    private AttemptResult attemptOnTag(Tag tag, int preParsedDeviceId, NfcTagSource source,
                                       int opId, AtomicBoolean opFinished, AtomicBoolean opNotified)
            throws NfcSupersedException {
        NfcA nfcA = NfcA.get(tag);
        if (nfcA == null) {
            deliverError(opId, opFinished, MSG_NOT_NFC_A);
            return new AttemptResult(true, 0);
        }
        int deviceId = 0;
        try {
            nfcA.connect();
            nfcA.setTimeout(NfcOpenPolicy.commandTimeoutMs(source, 0));
            abortIfSuperseded(opId);

            if (preParsedDeviceId != 0) {
                deviceId = preParsedDeviceId;
            } else {
                try {
                    deviceId = readDeviceIdFromTag(nfcA);
                } catch (IllegalStateException | android.nfc.FormatException e) {
                    Log.d(TAG, "Tag does not expose readable door-lock NDEF: " + e.getMessage());
                    deliverError(opId, opFinished, MSG_TAG_NOT_A_DOOR_LOCK);
                    return new AttemptResult(true, 0);
                }
            }
            abortIfSuperseded(opId);

            if (deviceId == 0) {
                deliverError(opId, opFinished, MSG_TAG_NOT_A_DOOR_LOCK);
                return new AttemptResult(true, 0);
            }

            if (opNotified.compareAndSet(false, true)) {
                notifyUnlockStarted(opId);
            }

            int cachedDeviceId = cache.getDeviceId();
            if (cachedDeviceId != 0 && cachedDeviceId != deviceId) {
                Log.w(TAG, "NFC tag device_id differs from cache: tag=" + deviceId
                    + " cache=" + cachedDeviceId);
                if (cache.requiresDigitalCredentialActivation()) {
                    deliverError(opId, opFinished, MSG_TAG_DEVICE_MISMATCH);
                    return new AttemptResult(true, 0);
                }
            }

            if (cache.requiresDigitalCredentialActivation()) {
                runActivation(nfcA, deviceId, source == NfcTagSource.INTENT, opId, opFinished);
                return new AttemptResult(true, deviceId);
            }

            String credentialHex = cache.getCredentialHex();
            if (credentialHex.isEmpty()) {
                deliverError(opId, opFinished, MSG_NO_CREDENTIALS);
                return new AttemptResult(true, deviceId);
            }

            openDoorInSession(nfcA, deviceId, credentialHex, getEffectiveProjectId(), source, opId, opFinished);
            return new AttemptResult(true, deviceId);
        } catch (NfcSupersedException e) {
            throw e;
        } catch (NfcCommException e) {
            // Communication-level failure: the lock or tag did not answer. The pipeline
            // decides whether to recover; never surfaced as a terminal error directly.
            Log.w(TAG, "Door lock did not answer: " + e.getMessage());
            return new AttemptResult(false, deviceId != 0 ? deviceId : preParsedDeviceId);
        } catch (Exception e) {
            // Connection or tag-read failures are communication-level failures too.
            Log.w(TAG, "Tag communication failed: " + e.getMessage());
            return new AttemptResult(false, deviceId != 0 ? deviceId : preParsedDeviceId);
        } finally {
            try {
                nfcA.close();
            } catch (Exception ignored) {}
        }
    }

    /**
     * Runs the open-command rounds inside one tag session. When the lock reports a
     * stale credential (24/25/27) the credential is refreshed — preferring the key the
     * lock hands over in the response frame for code 27, otherwise an online refresh —
     * and the command is re-sent within the same session, so a second tap is not
     * required.
     */
    private void openDoorInSession(NfcA nfcA, int deviceId, String credentialHex, int projectId,
                                   NfcTagSource source, int opId, AtomicBoolean opFinished)
            throws NfcCommException, NfcSupersedException {
        final long sessionRevision = cache.getSessionRevision();
        String currentCredential = credentialHex;
        boolean refreshedCredential = false;
        boolean onlineRefreshed = false;

        for (int round = 0; round < NfcOpenPolicy.MAX_OPEN_ROUNDS; round++) {
            abortIfSuperseded(opId);
            nfcA.setTimeout(NfcOpenPolicy.commandTimeoutMs(source, round));

            byte[] command = NfcCommandBuilder.buildCommand(deviceId, currentCredential, projectId);
            if (command == null) {
                deliverError(opId, opFinished, MSG_CMD_BUILD_FAILED);
                return;
            }

            DoorResponse resp = transceiveUntilValid(nfcA, deviceId, command, source, round, opId);
            if (resp == null) {
                throw new NfcCommException("no valid response after retries");
            }

            Log.d(TAG, "Round " + round + " result: " + resp.resultCode
                + " crcValid=" + resp.crcValid);

            if (resp.isSuccess()) {
                persistRotatedKey(sessionRevision, deviceId, resp.updatedCredentialHex);
                deliverSuccess(opId, deviceId, opFinished, resp, refreshedCredential);
                return;
            }

            if (resp.isStaleCredential()) {
                boolean useFrameKey = resp.resultCode == 27 && resp.updatedCredentialHex != null;
                if (!useFrameKey && onlineRefreshed) {
                    deliverError(opId, opFinished, resp.getErrorMessage());
                    return;
                }
                String next = resolveStaleCredential(sessionRevision, deviceId, resp,
                    currentCredential, opId, opFinished);
                if (next == null) return;
                if (!useFrameKey) {
                    onlineRefreshed = true;
                }
                currentCredential = next;
                refreshedCredential = true;
                continue;
            }

            if (resp.resultCode == NfcOpenPolicy.RESULT_BUSY) {
                continue;
            }

            deliverError(opId, opFinished, resp.getErrorMessage());
            return;
        }

        deliverError(opId, opFinished, MSG_COMM_FAILED);
    }

    /** Sends one command until a CRC-valid response arrives; null when attempts are spent. */
    private DoorResponse transceiveUntilValid(NfcA nfcA, int deviceId, byte[] command,
                                              NfcTagSource source, int round, int opId)
            throws NfcSupersedException {
        Exception lastFailure = null;
        int attempts = NfcOpenPolicy.attemptsFor(source, round);
        for (int attempt = 0; attempt < attempts; attempt++) {
            abortIfSuperseded(opId);
            try {
                byte[] response = nfcA.transceive(command);
                if (response != null && response.length > 0) {
                    DoorResponse resp = NfcCommandBuilder.parseResponse(deviceId, response);
                    if (resp.crcValid) return resp;
                    Log.w(TAG, "Attempt " + attempt + ": response failed the CRC check, retrying");
                } else {
                    Log.w(TAG, "Attempt " + attempt + ": empty response");
                }
            } catch (Exception e) {
                lastFailure = e;
                Log.w(TAG, "Transceive attempt " + attempt + " failed", e);
            }
            if (attempt < attempts - 1) {
                sleepQuietly(NfcOpenPolicy.RETRY_GAP_MS);
            }
        }
        if (lastFailure != null) {
            Log.w(TAG, "Door lock did not answer", lastFailure);
        }
        return null;
    }

    private String resolveStaleCredential(long sessionRevision, int deviceId, DoorResponse resp,
                                          String currentCredential, int opId, AtomicBoolean opFinished)
            throws NfcSupersedException {
        // For code 27 the lock hands over its current chain key in the same response
        // frame — retry immediately without a network round-trip.
        if (resp.resultCode == 27 && resp.updatedCredentialHex != null) {
            persistRotatedKey(sessionRevision, deviceId, resp.updatedCredentialHex);
            return resp.updatedCredentialHex;
        }
        try {
            abortIfSuperseded(opId);
            String refreshed = credentialApi.refreshCredentialSync(resp.resultCode, currentCredential);
            abortIfSuperseded(opId);
            return refreshed;
        } catch (NfcSupersedException e) {
            throw e;
        } catch (Exception e) {
            Log.w(TAG, "In-session credential refresh failed", e);
            deliverError(opId, opFinished, "Credential update failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * The lock has already rotated to this key, so it must be kept even if this attempt
     * ends up superseded — dropping it would force a refresh on the next tap.
     */
    private void persistRotatedKey(long sessionRevision, int deviceId, String credentialHex) {
        if (credentialHex == null) return;
        if (!cache.isSessionRevision(sessionRevision)) {
            Log.w(TAG, "Skipping rotated key persist: signed-in account changed");
            return;
        }
        int cachedDeviceId = cache.getDeviceId();
        if (cachedDeviceId != 0 && cachedDeviceId != deviceId) {
            Log.w(TAG, "Skipping rotated key persist: tag device_id=" + deviceId
                + " differs from cached=" + cachedDeviceId);
            return;
        }
        cache.saveDoorLock(deviceId, cache.getBleMac(), credentialHex, cache.getCredentialId());
        cache.updateTimestamp();
        Log.d(TAG, "Persisted rotated chain key");
    }

    private void cancelRecoveryWaiter() {
        RecoveryWaiter waiter = recoveryWaiter.getAndSet(null);
        if (waiter != null) {
            waiter.cancel();
        }
    }

    public void onDestroy() {
        pendingCallback = null;
        // Invalidate any in-flight attempt; its next checkpoint gives it up.
        lastOpId.incrementAndGet();
        cancelRecoveryWaiter();
        readerHostRef = null;
        readerHostActive = false;
        activeUnlockStarted.set(false);
        isProcessing.set(false);
        lastSuccessUptimeMs = 0L;
        lastSuccessDeviceId = 0;
    }

    private int readDeviceIdFromTag(NfcA nfcA) throws Exception {
        byte[] userMemory = readBytes(nfcA, USER_DATA_START_PAGE, DEFAULT_USER_BYTES);
        byte[] ndefBytes = extractNdefMessageBytes(userMemory);
        if (ndefBytes == null) return 0;

        NdefMessage message = new NdefMessage(ndefBytes);
        return deviceIdFromNdef(message);
    }

    @SuppressWarnings("deprecation")
    private static Parcelable[] getNdefMessages(Intent intent) {
        try {
            return intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES);
        } catch (Exception e) {
            return null;
        }
    }

    /** Device id from the intent's already-parsed NDEF or URI, avoiding a tag re-read. */
    static int extractDeviceIdFromIntent(Intent intent) {
        Parcelable[] messages = getNdefMessages(intent);
        if (messages != null) {
            for (Parcelable parcelable : messages) {
                if (parcelable instanceof NdefMessage) {
                    int id = deviceIdFromNdef((NdefMessage) parcelable);
                    if (id != 0) return id;
                }
            }
        }
        Uri data = intent.getData();
        if (data != null) {
            return parseDoorUriDeviceId(data);
        }
        return 0;
    }

    private static int deviceIdFromNdef(NdefMessage message) {
        if (message == null) return 0;
        for (NdefRecord record : message.getRecords()) {
            String payload = decodeRecordPayload(record).trim();
            if (payload.startsWith("http://") || payload.startsWith("https://")) {
                int id = parseDoorUriDeviceId(Uri.parse(payload));
                if (id != 0) return id;
            }
        }
        return 0;
    }

    static boolean isDoorLockUri(String scheme, String host) {
        if (scheme == null || host == null) return false;
        boolean validScheme = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        return validScheme && DOOR_URI_HOST.equalsIgnoreCase(host);
    }

    private static int parseDoorUriDeviceId(Uri uri) {
        if (uri == null || !isDoorLockUri(uri.getScheme(), uri.getHost())) {
            return 0;
        }
        String value = uri.getQueryParameter("d");
        if (value == null || value.isEmpty()) {
            value = uri.getQueryParameter("device_id");
        }
        return parsePositiveInt(value);
    }

    private static byte[] readBytes(NfcA nfcA, int startPage, int byteCount) throws Exception {
        byte[] result = new byte[byteCount];
        int copied = 0;
        int currentPage = startPage;
        while (copied < byteCount) {
            byte[] block = nfcA.transceive(new byte[]{0x30, (byte) currentPage});
            if (block == null || block.length < READ_BLOCK_PAGES * PAGE_SIZE) {
                throw new IllegalStateException("NFC read returned too few bytes at page " + currentPage);
            }
            int copySize = Math.min(block.length, byteCount - copied);
            System.arraycopy(block, 0, result, copied, copySize);
            copied += copySize;
            currentPage += READ_BLOCK_PAGES;
        }
        return result;
    }

    private static byte[] extractNdefMessageBytes(byte[] memory) {
        int i = 0;
        while (i < memory.length) {
            int type = memory[i] & 0xFF;
            if (type == 0x00) {
                i++;
            } else if (type == 0xFE) {
                return null;
            } else {
                if (i + 1 >= memory.length) return null;
                int len = memory[i + 1] & 0xFF;
                int valueStart = i + 2;
                if (len == 0xFF) {
                    if (i + 3 >= memory.length) return null;
                    len = ((memory[i + 2] & 0xFF) << 8) | (memory[i + 3] & 0xFF);
                    valueStart = i + 4;
                }
                if (len == 0 || valueStart + len > memory.length) return null;
                if (type == 0x03) {
                    return Arrays.copyOfRange(memory, valueStart, valueStart + len);
                }
                i = valueStart + len;
            }
        }
        return null;
    }

    private static String decodeRecordPayload(NdefRecord record) {
        if (record == null) return "";
        byte[] payload = record.getPayload();
        if (payload == null || payload.length == 0) return "";
        if (record.getTnf() == NdefRecord.TNF_WELL_KNOWN
            && Arrays.equals(record.getType(), NdefRecord.RTD_URI)) {
            return decodeUriPayload(payload);
        }
        if (record.getTnf() == NdefRecord.TNF_WELL_KNOWN
            && Arrays.equals(record.getType(), NdefRecord.RTD_TEXT)) {
            return decodeTextPayload(payload);
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static String decodeUriPayload(byte[] payload) {
        if (payload == null || payload.length == 0) return "";
        String prefix;
        switch (payload[0] & 0xFF) {
            case 0x01: prefix = "http://www."; break;
            case 0x02: prefix = "https://www."; break;
            case 0x03: prefix = "http://"; break;
            case 0x04: prefix = "https://"; break;
            default: prefix = ""; break;
        }
        return prefix + new String(payload, 1, payload.length - 1, StandardCharsets.UTF_8);
    }

    private static String decodeTextPayload(byte[] payload) {
        if (payload == null || payload.length == 0) return "";
        int languageLength = payload[0] & 0x3F;
        int textStart = 1 + languageLength;
        if (textStart >= payload.length) return "";
        return new String(payload, textStart, payload.length - textStart, StandardCharsets.UTF_8);
    }

    private static int parsePositiveInt(String value) {
        if (value == null || value.isEmpty()) return 0;
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Waits briefly for an active reader host during rotation or cold-start onResume
     * transitions so recovery isn't aborted unnecessarily.
     */
    private Activity awaitActiveReaderHost(int opId) {
        long deadline = System.currentTimeMillis() + HOST_ATTACH_WAIT_MS;
        while (isCurrent(opId)) {
            Activity host = readerHostRef != null ? readerHostRef.get() : null;
            if (host != null && readerHostActive && !host.isFinishing() && !host.isDestroyed()) {
                return host;
            }
            if (System.currentTimeMillis() >= deadline) {
                return null;
            }
            sleepQuietly(HOST_ATTACH_POLL_MS);
        }
        return null;
    }

    /**
     * Recovery: toggle the reader off and on to force the NFC stack to re-evaluate the
     * tag still present in the field, waiting a short window each round for the
     * re-reported tag. Returns the tag on success, or null when no round produced one.
     */
    private Tag awaitRecoveredTag(int opId) {
        for (int round = 0; round < NfcOpenPolicy.RECOVERY_ROUNDS; round++) {
            if (!isCurrent(opId)) return null;
            Activity activity = awaitActiveReaderHost(opId);
            if (activity == null) {
                return null;
            }

            RecoveryWaiter waiter = new RecoveryWaiter();
            recoveryWaiter.set(waiter);
            try {
                // Schedule the re-enable relative to when disable actually executes on
                // the main thread so a busy main loop cannot collapse the gap to 0 ms.
                mainHandler.post(() -> {
                    if (!isCurrent(opId) || !isCurrentActiveHost(activity)) return;
                    disableReaderMode(activity);
                    mainHandler.postDelayed(() -> {
                        if (isCurrent(opId) && isCurrentActiveHost(activity)) {
                            enableReaderModeNow(activity);
                        }
                    }, NfcOpenPolicy.RECOVERY_TOGGLE_GAP_MS);
                });
                Tag recovered = waiter.await(
                    NfcOpenPolicy.RECOVERY_TOGGLE_GAP_MS + NfcOpenPolicy.RECOVERY_DISCOVERY_TIMEOUT_MS);
                if (recovered != null) return recovered;
                if (!isCurrent(opId)) return null;
                Log.d(TAG, "Recovery round " + (round + 1) + ": tag not re-reported");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } finally {
                // If onTagDiscovered completes this waiter right after the give-up,
                // offer() fails and the tag falls through to a normal pipeline run.
                recoveryWaiter.compareAndSet(waiter, null);
                waiter.cancel();
            }
        }
        return null;
    }

    private boolean isCurrentActiveHost(Activity activity) {
        Activity current = readerHostRef != null ? readerHostRef.get() : null;
        return readerHostActive && current == activity
            && !activity.isFinishing() && !activity.isDestroyed();
    }

    private int getEffectiveProjectId() {
        int projectId = cache.getProjectId();
        return projectId > 0 ? projectId : ApiClient.PROJECT_ID;
    }

    private int getEffectiveAppId() {
        int appId = cache.getAppId();
        return appId > 0 ? appId : ApiClient.APP_ID;
    }

    private boolean shouldResolveProjectIds() {
        int projectId = cache.getProjectId();
        int appId = cache.getAppId();
        if (projectId <= 0 || appId <= 0) return true;
        return projectId == ApiClient.PROJECT_ID && appId == ApiClient.APP_ID
            && !cache.isProjectIdsResolved();
    }

    /**
     * Digital-key activation (command/create → transceive → command/parse) executed on
     * the already-open tag session.
     */
    private void runActivation(NfcA nfcA, int deviceId, boolean verifyTagMemory,
                               int opId, AtomicBoolean opFinished)
            throws NfcCommException, NfcSupersedException {
        CredentialApi activationApi = new CredentialApi(cache);
        final long sessionRevision = cache.getSessionRevision();
        try {
            abortIfSuperseded(opId);
            nfcA.setTimeout(ACTIVATION_TIMEOUT_MS);

            // For intent-dispatched tags the deviceId came from the intent NDEF; confirm
            // against tag memory once before activating. Reader-mode/recovery paths
            // already read tag memory in attemptOnTag().
            if (verifyTagMemory) {
                int tagDeviceId = readDeviceIdFromTag(nfcA);
                if (tagDeviceId != deviceId) {
                    deliverError(opId, opFinished, "NFC tag device_id=" + tagDeviceId
                        + " does not match cached door lock " + deviceId);
                    return;
                }
            }

            if (shouldResolveProjectIds()) {
                try {
                    activationApi.fetchProjectIdsSync(deviceId);
                } catch (Exception e) {
                    Log.w(TAG, "Project lookup failed during activation, using defaults: " + e.getMessage());
                }
            }
            int projectId = getEffectiveProjectId();
            int appId = getEffectiveAppId();

            NfcActivationStep credentialStep =
                activationApi.findOrCreateDigitalCredentialSync(deviceId, projectId, appId);
            String credentialId = credentialStep.credentialId;
            if (credentialId == null || credentialId.isEmpty()) {
                deliverError(opId, opFinished, "Server did not return credential ID");
                return;
            }

            NfcActivationStep currentStep =
                activationApi.startNfcActivationSync(deviceId, credentialId, projectId, appId);

            for (int round = 0; round < MAX_ACTIVATION_ROUNDS; round++) {
                abortIfSuperseded(opId);

                if (currentStep.isComplete()) {
                    String credentialHex = currentStep.credentialHex;
                    if (credentialHex == null || credentialHex.isEmpty()) {
                        deliverError(opId, opFinished, "Activation did not return local credential");
                        return;
                    }
                    if (cache.isSessionRevision(sessionRevision)) {
                        cache.saveDoorLock(deviceId, cache.getBleMac(), credentialHex,
                            parseCredentialId(currentStep.credentialId, cache.getCredentialId()),
                            projectId, appId);
                        cache.updateTimestamp();
                    }
                    deliverSuccess(opId, deviceId, opFinished, null, false);
                    return;
                }

                List<String> responses = new ArrayList<>();
                for (String packet : currentStep.packets) {
                    abortIfSuperseded(opId);
                    byte[] request = CryptoUtils.hexToBytes(packet);
                    byte[] response = transceiveOnce(nfcA, request);
                    responses.add(CryptoUtils.bytesToHex(response));
                }

                currentStep = activationApi.submitActivationResponsesSync(currentStep, responses,
                    "nfc", projectId, appId);
            }

            deliverError(opId, opFinished, "NFC activation round limit exceeded");
        } catch (NfcSupersedException e) {
            throw e;
        } catch (Exception e) {
            Log.e(TAG, "NFC activation error", e);
            deliverError(opId, opFinished, "NFC activation error: " + e.getMessage());
        }
    }

    private byte[] transceiveOnce(NfcA nfcA, byte[] request) throws NfcCommException {
        try {
            byte[] response = nfcA.transceive(request);
            if (response == null || response.length == 0) {
                throw new NfcCommException("Door lock returned no activation response");
            }
            return response;
        } catch (NfcCommException e) {
            throw e;
        } catch (Exception e) {
            throw new NfcCommException(e.getMessage() != null ? e.getMessage() : "transceive failed");
        }
    }

    private boolean isCurrent(int opId) {
        return opId == lastOpId.get();
    }

    private void abortIfSuperseded(int opId) throws NfcSupersedException {
        if (!isCurrent(opId)) {
            throw new NfcSupersedException();
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int parseCredentialId(String credentialId, int fallback) {
        if (credentialId == null || credentialId.isEmpty()) return fallback;
        try {
            return Integer.parseInt(credentialId);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static final class AttemptResult {
        final boolean delivered;
        final int deviceId;

        AttemptResult(boolean delivered, int deviceId) {
            this.delivered = delivered;
            this.deviceId = deviceId;
        }
    }

    /** Recoverable communication failure: the lock or tag did not answer. */
    private static final class NfcCommException extends Exception {
        NfcCommException(String message) { super(message); }
    }

    /** Cancellable one-shot handoff for the tag re-reported during reader recovery. */
    private static final class RecoveryWaiter {
        private Tag tag;
        private boolean cancelled;

        synchronized boolean offer(Tag discoveredTag) {
            if (cancelled || tag != null) return false;
            tag = discoveredTag;
            notifyAll();
            return true;
        }

        synchronized void cancel() {
            cancelled = true;
            notifyAll();
        }

        synchronized Tag await(long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (tag == null && !cancelled) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) return null;
                wait(remaining);
            }
            return cancelled ? null : tag;
        }
    }

    /** Checkpoint signal: a newer tag event superseded this attempt. */
    private static final class NfcSupersedException extends Exception {
        NfcSupersedException() { super("superseded by a newer tag event"); }
    }
}
