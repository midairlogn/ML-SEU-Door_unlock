package com.midairlogn.seudoorunlock.ble;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import androidx.annotation.NonNull;

import com.midairlogn.seudoorunlock.AppExecutors;
import com.midairlogn.seudoorunlock.api.ApiClient;
import com.midairlogn.seudoorunlock.api.CredentialApi;
import com.midairlogn.seudoorunlock.crypto.CryptoUtils;
import com.midairlogn.seudoorunlock.model.BleResponse;
import com.midairlogn.seudoorunlock.model.NfcActivationStep;
import com.midairlogn.seudoorunlock.storage.CredentialCache;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class BleUnlockManager {

    private static final String TAG = "ZL_BleManager";

    private static final UUID SERVICE_UUID = UUID.fromString("0000ff12-0000-1000-8000-00805f9b34fb");
    private static final UUID WRITE_UUID = UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb");
    private static final UUID READ_UUID = UUID.fromString("0000ff02-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int OPERATION_TIMEOUT_MS = 10000;
    private static final int SCAN_TIMEOUT_MS = 3000;
    private static final int CONNECT_RETRY_COUNT = 3;
    private static final int RETRY_DELAY_MS = 800;
    private static final int INTER_PACKET_DELAY_MS = 10;
    private static final int PRE_OPEN_DELAY_MS = 50;
    private static final int MAX_ACTIVATION_ROUNDS = 8;

    // Lock result codes meaning the presented credential cannot open the door as-is.
    private static final int RESULT_EXPIRED = 24;
    private static final int RESULT_OFFLINE_EXHAUSTED = 25;
    private static final int RESULT_NEED_KEY_UPDATE = 27;

    public static final String MSG_BLE_DISABLED = "zl_msg_ble_disabled";
    public static final String MSG_NO_CREDENTIALS = "zl_msg_ble_no_credentials";
    public static final String MSG_DEVICE_NOT_FOUND = "zl_msg_ble_device_not_found";
    public static final String MSG_CONNECT_TIMEOUT = "zl_msg_ble_connect_timeout";
    public static final String MSG_DOOR_OPENED = "zl_msg_ble_door_opened";
    public static final String MSG_DOOR_OPENED_REFRESHED = "zl_msg_ble_door_opened_refreshed";

    public interface BleCallback {
        void onSuccess(String message);
        void onActivationSuccess(String message);
        void onError(String message);
    }

    private final Context context;
    private final CredentialCache cache;
    private final CredentialApi credentialApi;
    private final ExecutorService executor;
    private final Handler mainHandler;
    private final Handler timeoutHandler;

    private BluetoothAdapter bluetoothAdapter;
    private volatile BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattCharacteristic readCharacteristic;
    private volatile BleCallback pendingCallback;
    /**
     * Monotonic operation id. Incremented inside unlock() after a successful
     * isProcessing CAS.
     */
    private final AtomicInteger currentOpId = new AtomicInteger(0);
    private volatile AtomicBoolean activeOpFinished = new AtomicBoolean(true);
    private volatile BluetoothDevice targetDevice;
    private volatile BluetoothLeScanner activeScanner;
    private volatile ScanCallback activeScanCallback;
    private volatile int connectAttempt;
    private volatile int activeDeviceId;
    private volatile long activeSessionRevision;
    private volatile boolean unlockFlowStarted;
    private volatile boolean scanFallbackOnConnectFailure;

    private boolean waitingForNotification = false;
    private byte[] lastNotificationData;
    private boolean waitingForWrite = false;
    private int lastWriteStatus = BluetoothGatt.GATT_FAILURE;
    private boolean waitingForDescriptor = false;
    private final AtomicBoolean isProcessing = new AtomicBoolean(false);

    public BleUnlockManager(Context context, CredentialCache cache) {
        this.context = context.getApplicationContext();
        this.cache = cache;
        this.credentialApi = new CredentialApi(cache);
        this.executor = AppExecutors.getInstance();
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.timeoutHandler = new Handler(Looper.getMainLooper());

        BluetoothManager bluetoothManager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bluetoothManager != null) {
            bluetoothAdapter = bluetoothManager.getAdapter();
        }
    }

    public boolean isBleSupported() {
        return bluetoothAdapter != null;
    }

    public boolean isBleEnabled() {
        return bluetoothAdapter != null && bluetoothAdapter.isEnabled();
    }

    public void setCallback(BleCallback callback) {
        this.pendingCallback = callback;
    }

    public boolean isProcessing() {
        return isProcessing.get();
    }

    @SuppressLint("MissingPermission")
    public void unlock(BleCallback callback) {
        if (!isProcessing.compareAndSet(false, true)) {
            Log.w(TAG, "BLE unlock already in progress, ignoring re-entrant call");
            return;
        }
        final int opId = currentOpId.incrementAndGet();
        final AtomicBoolean opFinished = new AtomicBoolean(false);
        activeOpFinished = opFinished;
        activeSessionRevision = cache.getSessionRevision();
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            opFinished.set(true);
            isProcessing.set(false);
            callback.onError(MSG_BLE_DISABLED);
            return;
        }

        this.pendingCallback = callback;
        timeoutHandler.removeCallbacksAndMessages(null);
        clearActivationState();
        unlockFlowStarted = false;
        scanFallbackOnConnectFailure = false;

        int deviceId = cache.getDeviceId();
        if (deviceId == 0) {
            opFinished.set(true);
            isProcessing.set(false);
            callback.onError(MSG_NO_CREDENTIALS);
            return;
        }

        if (cache.requiresDigitalCredentialActivation()) {
            activateDigitalCredential(opId, opFinished);
            return;
        }

        String credentialHex = cache.getCredentialHex();
        if (credentialHex.isEmpty()) {
            opFinished.set(true);
            isProcessing.set(false);
            callback.onError(MSG_NO_CREDENTIALS);
            return;
        }

        // Strategy: cached MAC direct → scan fallback
        String cachedMac = cache.getBleMac();
        if (!cachedMac.isEmpty()) {
            Log.d(TAG, "Attempting direct connect to cached MAC: " + cachedMac);
            try {
                BluetoothDevice device = bluetoothAdapter.getRemoteDevice(cachedMac);
                if (device != null) {
                    connectToDevice(opId, opFinished, device, deviceId, true);
                    return;
                }
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Cached BLE MAC is invalid, falling back to scan", e);
            }
        }

        // Fallback: scan for device
        Log.d(TAG, "Cached MAC failed or empty, starting scan");
        startScanAndConnect(opId, opFinished);
    }

    /**
     * Abandons the in-flight attempt without delivering a result. Used when a tag tap
     * takes the screen over: a late BLE failure must not replace the NFC outcome (the
     * error state would also cancel its auto-close). Runs the terminal teardown so this
     * operation's fail()/complete() becomes a no-op and the flow thread is woken and
     * gives up; a new unlock() can start immediately.
     */
    @SuppressLint("MissingPermission")
    public void cancel() {
        if (!isProcessing.get()) return;
        AtomicBoolean opFinished = activeOpFinished;
        if (!opFinished.compareAndSet(false, true)) return;
        currentOpId.incrementAndGet();
        isProcessing.set(false);
        clearActivationState();
        cleanupGatt();
        Log.d(TAG, "BLE attempt cancelled");
    }

    @SuppressLint("MissingPermission")
    private void connectToDevice(int opId, AtomicBoolean opFinished,
                                 BluetoothDevice device, int deviceId) {
        connectToDevice(opId, opFinished, device, deviceId, false);
    }

    @SuppressLint("MissingPermission")
    private void connectToDevice(int opId, AtomicBoolean opFinished,
                                 BluetoothDevice device, int deviceId, boolean allowScanFallback) {
        if (!isActiveOp(opId, opFinished)) {
            // A late scan result or activation callback landing after cancel() or a
            // delivered result must not resurrect the operation.
            Log.d(TAG, "Ignoring connect: attempt finished or cancelled");
            return;
        }
        targetDevice = device;
        activeDeviceId = deviceId;
        connectAttempt = 0;
        unlockFlowStarted = false;
        scanFallbackOnConnectFailure = allowScanFallback;
        connectNextAttempt(opId, opFinished);
    }

    private boolean isActiveOp(int opId, AtomicBoolean opFinished) {
        return isProcessing.get() && opId == currentOpId.get() && !opFinished.get();
    }

    @SuppressLint("MissingPermission")
    private void connectNextAttempt(int opId, AtomicBoolean opFinished) {
        if (!isActiveOp(opId, opFinished)) return;
        cleanupGattOnly();
        connectAttempt++;
        String address = safeDeviceAddress(targetDevice);
        Log.d(TAG, "Connecting to " + (address.isEmpty() ? "unknown" : address) + " attempt " + connectAttempt);
        scheduleTimeout(opId, opFinished, CONNECT_TIMEOUT_MS, MSG_CONNECT_TIMEOUT);
        try {
            bluetoothGatt = targetDevice.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (bluetoothGatt == null) {
                throw new IllegalStateException("connectGatt returned null");
            }
        } catch (RuntimeException e) {
            timeoutHandler.removeCallbacksAndMessages(null);
            retryOrFail(opId, opFinished, "BLE connection start failed: " + safeMessage(e));
        }
    }

    private void retryOrFail(int opId, AtomicBoolean opFinished, String message) {
        if (!isActiveOp(opId, opFinished)) return;
        timeoutHandler.removeCallbacksAndMessages(null);
        if (targetDevice != null && connectAttempt < CONNECT_RETRY_COUNT) {
            Log.w(TAG, message + ", retrying BLE connection");
            timeoutHandler.postDelayed(() -> connectNextAttempt(opId, opFinished), RETRY_DELAY_MS);
        } else if (scanFallbackOnConnectFailure) {
            Log.w(TAG, message + ", falling back to BLE scan");
            scanFallbackOnConnectFailure = false;
            targetDevice = null;
            connectAttempt = 0;
            startScanAndConnect(opId, opFinished);
        } else {
            fail(opId, opFinished, message);
        }
    }

    @SuppressLint("MissingPermission")
    private void startScanAndConnect(int opId, AtomicBoolean opFinished) {
        if (!isActiveOp(opId, opFinished)) {
            Log.d(TAG, "Ignoring BLE scan start: attempt finished or cancelled");
            return;
        }
        int cachedDeviceId = cache.getDeviceId();
        String targetName = "XN-" + cachedDeviceId;
        String targetAddress = cache.getBleMac().toUpperCase(Locale.ROOT).replace(":", "").replace("-", "");
        Log.d(TAG, "Scanning for: " + targetName + " addr=" + targetAddress);

        BluetoothLeScanner scanner = bluetoothAdapter.getBluetoothLeScanner();
        if (scanner == null) {
            fail(opId, opFinished, "Bluetooth scanner not available");
            return;
        }

        final BluetoothDevice[] fallbackDevice = new BluetoothDevice[1];
        final int[] fallbackDeviceId = new int[]{cachedDeviceId};
        final int[] fallbackRssi = new int[]{Integer.MIN_VALUE};
        final AtomicBoolean matched = new AtomicBoolean(false);

        ScanCallback scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (!isActiveOp(opId, opFinished)) {
                    return;
                }
                BluetoothDevice device = result.getDevice();
                ScanRecord scanRecord = result.getScanRecord();
                String deviceName = scanRecord != null && scanRecord.getDeviceName() != null
                    ? scanRecord.getDeviceName()
                    : safeDeviceName(device);
                String deviceAddress = safeDeviceAddress(device);
                String normalizedAddr = deviceAddress.toUpperCase(Locale.ROOT).replace(":", "").replace("-", "");
                int advertisedDeviceId = parseDeviceId(deviceName);

                boolean nameMatch = matchesTargetName(deviceName, targetName);
                boolean addrMatch = !targetAddress.isEmpty() && normalizedAddr.equals(targetAddress);
                boolean deviceIdMatch = advertisedDeviceId != 0 && advertisedDeviceId == cachedDeviceId;
                boolean serviceMatch = hasDoorService(scanRecord);

                if (serviceMatch && result.getRssi() > fallbackRssi[0]) {
                    fallbackDevice[0] = device;
                    fallbackDeviceId[0] = advertisedDeviceId != 0 ? advertisedDeviceId : cachedDeviceId;
                    fallbackRssi[0] = result.getRssi();
                }

                if ((nameMatch || addrMatch || deviceIdMatch) && matched.compareAndSet(false, true)) {
                    stopActiveScan();
                    Log.d(TAG, "Found device: " + (deviceName != null ? deviceName : deviceAddress)
                        + " match=" + (nameMatch ? "name" : addrMatch ? "address" : "deviceId"));
                    int resolvedDeviceId = advertisedDeviceId != 0 ? advertisedDeviceId : cachedDeviceId;
                    mainHandler.post(() -> {
                        if (!isActiveOp(opId, opFinished)) return;
                        connectToDevice(opId, opFinished, device, resolvedDeviceId);
                    });
                }
            }
        };

        // Register the scan before starting it: onScanResult arrives on a
        // binder thread and a matched result calls stopActiveScan(), which
        // must see the fields already assigned.
        activeScanner = scanner;
        activeScanCallback = scanCallback;

        try {
            scanner.startScan(scanCallback);
        } catch (RuntimeException e) {
            activeScanner = null;
            activeScanCallback = null;
            fail(opId, opFinished, "Failed to start BLE scan: " + safeMessage(e));
            return;
        }

        timeoutHandler.postDelayed(() -> {
            if (!isActiveOp(opId, opFinished)) return;
            stopActiveScan();
            if (bluetoothGatt == null && pendingCallback != null && matched.compareAndSet(false, true)) {
                if (fallbackDevice[0] != null) {
                    Log.d(TAG, "Using BLE service UUID fallback: " + safeDeviceAddress(fallbackDevice[0]));
                    connectToDevice(opId, opFinished, fallbackDevice[0], fallbackDeviceId[0]);
                } else {
                    fail(opId, opFinished, MSG_DEVICE_NOT_FOUND);
                }
            }
        }, SCAN_TIMEOUT_MS);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (isStaleGatt(gatt)) return;
            final int opId = currentOpId.get();
            final AtomicBoolean opFinished = activeOpFinished;
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.d(TAG, "Connected, discovering services");
                timeoutHandler.removeCallbacksAndMessages(null);
                try {
                    if (!gatt.discoverServices()) {
                        cleanupGattOnly();
                        retryOrFail(opId, opFinished, "Failed to start service discovery");
                    } else {
                        scheduleTimeout(opId, opFinished, CONNECT_TIMEOUT_MS, "Service discovery timed out");
                    }
                } catch (RuntimeException e) {
                    cleanupGattOnly();
                    retryOrFail(opId, opFinished, "Service discovery failed: " + safeMessage(e));
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.d(TAG, "Disconnected");
                cleanupGattOnly();
                if (!isActiveOp(opId, opFinished)) {
                    return;
                }
                if (!unlockFlowStarted) {
                    retryOrFail(opId, opFinished, "Disconnected");
                } else {
                    fail(opId, opFinished, "Disconnected");
                }
            }
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (isStaleGatt(gatt)) return;
            final int opId = currentOpId.get();
            final AtomicBoolean opFinished = activeOpFinished;
            timeoutHandler.removeCallbacksAndMessages(null);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Service discovery failed: " + status);
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Service discovery failed");
                return;
            }

            BluetoothGattService service = gatt.getService(SERVICE_UUID);
            if (service == null) {
                Log.e(TAG, "Door lock service not found");
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Door lock service not found");
                return;
            }

            writeCharacteristic = service.getCharacteristic(WRITE_UUID);
            readCharacteristic = service.getCharacteristic(READ_UUID);

            if (writeCharacteristic == null || readCharacteristic == null) {
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Characteristics not found");
                return;
            }

            // Enable notifications or indications on read characteristic.
            BluetoothGattDescriptor descriptor;
            try {
                if (!gatt.setCharacteristicNotification(readCharacteristic, true)) {
                    cleanupGattOnly();
                    retryOrFail(opId, opFinished, "Failed to enable notifications");
                    return;
                }
                descriptor = readCharacteristic.getDescriptor(CCCD_UUID);
            } catch (RuntimeException e) {
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Failed to enable notifications: " + safeMessage(e));
                return;
            }
            if (descriptor == null) {
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Notification descriptor not found");
                return;
            }

            int properties = readCharacteristic.getProperties();
            byte[] cccValue;
            if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                cccValue = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            } else if ((properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                cccValue = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
            } else {
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Response characteristic does not support notifications");
                return;
            }

            waitingForDescriptor = true;
            boolean writeStarted;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    writeStarted = gatt.writeDescriptor(descriptor,
                        cccValue) == BluetoothStatusCodes.SUCCESS;
                } else {
                    descriptor.setValue(cccValue);
                    writeStarted = gatt.writeDescriptor(descriptor);
                }
            } catch (RuntimeException e) {
                waitingForDescriptor = false;
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Failed to enable notifications: " + safeMessage(e));
                return;
            }
            if (!writeStarted) {
                waitingForDescriptor = false;
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Failed to enable notifications");
                return;
            }

            scheduleTimeout(opId, opFinished, OPERATION_TIMEOUT_MS, "Notification setup timed out");
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (isStaleGatt(gatt)) return;
            if (!CCCD_UUID.equals(descriptor.getUuid())) return;
            final int opId = currentOpId.get();
            final AtomicBoolean opFinished = activeOpFinished;
            waitingForDescriptor = false;
            timeoutHandler.removeCallbacksAndMessages(null);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                cleanupGattOnly();
                retryOrFail(opId, opFinished, "Notification setup failed: " + status);
                return;
            }
            Log.d(TAG, "Notifications enabled, starting unlock flow");
            mainHandler.post(() -> startUnlockFlow(opId, opFinished));
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            if (isStaleGatt(gatt)) return;
            if (WRITE_UUID.equals(characteristic.getUuid())) {
                synchronized (BleUnlockManager.this) {
                    lastWriteStatus = status;
                    waitingForWrite = false;
                    BleUnlockManager.this.notifyAll();
                }
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Write failed: " + status);
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            if (isStaleGatt(gatt)) return;
            handleCharacteristicChanged(characteristic.getUuid(), characteristic.getValue());
        }

        @Override
        public void onCharacteristicChanged(@NonNull BluetoothGatt gatt, @NonNull BluetoothGattCharacteristic characteristic, @NonNull byte[] value) {
            if (isStaleGatt(gatt)) return;
            handleCharacteristicChanged(characteristic.getUuid(), value);
        }

        private void handleCharacteristicChanged(UUID uuid, byte[] value) {
            if (uuid.equals(READ_UUID)) {
                synchronized (BleUnlockManager.this) {
                    lastNotificationData = value != null ? value.clone() : null;
                    waitingForNotification = false;
                    BleUnlockManager.this.notifyAll();
                    Log.d(TAG, "Notification received, len=" + (value != null ? value.length : 0));
                }
            }
        }
    };

    private void startUnlockFlow(int opId, AtomicBoolean opFinished) {
        // The onDescriptorWrite post can land after cancel() or a new unlock():
        // verify this callback still owns the active operation.
        if (!isActiveOp(opId, opFinished)) return;
        executor.execute(() -> {
            try {
                if (!isActiveOp(opId, opFinished)) return;
                unlockFlowStarted = true;

                if (isActivationFlow && pendingActivationStep != null) {
                    runBleActivationLoop(opId, opFinished);
                    return;
                }

                int deviceId = activeDeviceId != 0 ? activeDeviceId : cache.getDeviceId();
                String credentialHex = cache.getCredentialHex();
                int projectId = getEffectiveProjectId();

                BleResponse openResponse = performOpenSequence(opId, opFinished, deviceId, projectId, credentialHex);
                int resultCode = openResponse.getResultCode();

                if (openResponse.isSuccess()) {
                    success(opId, opFinished, MSG_DOOR_OPENED);
                } else if (resultCode == RESULT_EXPIRED || resultCode == RESULT_OFFLINE_EXHAUSTED
                        || resultCode == RESULT_NEED_KEY_UPDATE) {
                    handleStaleCredential(opId, opFinished, deviceId, projectId, resultCode, credentialHex);
                } else {
                    fail(opId, opFinished, "Open door failed: " + openResponse.getErrorMessage());
                }

            } catch (Exception e) {
                if (opFinished.get()) {
                    Log.d(TAG, "Unlock flow aborted after finish/cancel: " + e.getMessage());
                } else {
                    Log.e(TAG, "Unlock flow error", e);
                }
                fail(opId, opFinished, "Unlock error: " + e.getMessage());
            }
        });
    }

    /**
     * The lock rejected the presented credential (24 expired, 25 offline counter
     * exhausted, 27 key rotation requested). Refresh the credential — preferring the
     * lock-side refetch for 27, otherwise an online refresh — and retry the open
     * sequence once. Exactly one refresh-and-retry happens per unlock.
     */
    private void handleStaleCredential(int opId, AtomicBoolean opFinished,
                                       int deviceId, int projectId, int staleCode,
                                       String attemptedCredential) {
        Log.d(TAG, "Lock reported stale credential (code " + staleCode + "), refreshing");
        try {
            String refreshed = null;
            if (staleCode == RESULT_NEED_KEY_UPDATE) {
                try {
                    refreshed = refetchCredentialFromLock(opId, opFinished, deviceId);
                } catch (Exception lockErr) {
                    Log.w(TAG, "Lock-side credential refetch failed, refreshing online", lockErr);
                }
            }
            if (!isActiveOp(opId, opFinished)) return;
            if (refreshed == null) {
                refreshed = credentialApi.refreshCredentialSync(staleCode, attemptedCredential);
            } else {
                // The lock-provided key is authoritative; reconcile only metadata.
                credentialApi.syncCredentialMetadata(cache.getCredentialId(),
                    new CredentialApi.SyncCallback() {
                        @Override
                        public void onSuccess(com.midairlogn.seudoorunlock.model.DoorLockInfo info) {
                            Log.d(TAG, "Credential metadata re-synced with server");
                        }

                        @Override
                        public void onError(String message) {
                            Log.w(TAG, "Credential metadata re-sync failed: " + message);
                        }
                    });
            }

            if (!isActiveOp(opId, opFinished)) return;
            BleResponse retry = performOpenSequence(opId, opFinished, deviceId, projectId, refreshed);
            if (retry.isSuccess()) {
                success(opId, opFinished, MSG_DOOR_OPENED_REFRESHED);
            } else {
                fail(opId, opFinished, "Open door failed after refresh: " + retry.getErrorMessage());
            }
        } catch (Exception e) {
            Log.e(TAG, "Credential refresh failed", e);
            fail(opId, opFinished, "Credential refresh failed: " + e.getMessage());
        }
    }

    /** One full credential upload + open-door exchange; returns the open-door response. */
    private BleResponse performOpenSequence(int opId, AtomicBoolean opFinished,
                                            int deviceId, int projectId, String credentialHex)
            throws Exception {
        // Step 1: Send 0x74 credential header
        byte[] headerCmd = BleCommandBuilder.buildCredentialHeaderForDevice(deviceId, projectId, credentialHex);
        byte[] headerResp = sendAndWaitForNotification(opId, opFinished, headerCmd);
        if (headerResp == null) {
            throw new BleProtocolException("No response to credential header");
        }

        BleResponse headerResponse = BleCommandBuilder.parseResponse(deviceId, headerResp);
        String headerProblem = responseProblem(headerResponse, BleCommandBuilder.CMD_CREDENTIAL_HEADER,
            "Credential header");
        if (headerProblem != null) {
            throw new BleProtocolException(headerProblem);
        }
        if (headerResponse.getResultCode() != 0) {
            throw new BleProtocolException("Credential header rejected: " + headerResponse.getResultCode());
        }

        int ran = headerResponse.getRandom();
        Log.d(TAG, "Got random: " + ran);

        // Step 2: Send 0x75 credential packets
        byte[][] packets = BleCommandBuilder.buildCredentialPackets(deviceId, ran, projectId, credentialHex);
        for (int i = 0; i < packets.length; i++) {
            byte[] packetResp = sendAndWaitForNotification(opId, opFinished, packets[i]);
            if (packetResp == null) {
                throw new BleProtocolException("No response to credential packet " + (i + 1));
            }
            BleResponse packetResponse = BleCommandBuilder.parseResponse(deviceId, packetResp);
            String packetProblem = responseProblem(packetResponse, BleCommandBuilder.CMD_CREDENTIAL_PACKET,
                "Credential packet " + (i + 1));
            if (packetProblem != null) {
                throw new BleProtocolException(packetProblem);
            }
            // 0x75 responses acknowledge the packet frame; plainData[0] is not a result code
            // and may echo the packet index (packet 2 can report 1).
            Log.d(TAG, "Credential packet " + (i + 1) + " ack=" + packetResponse.getResultCode());
            Thread.sleep(INTER_PACKET_DELAY_MS);
        }

        // Step 3: Wait before open door
        Thread.sleep(PRE_OPEN_DELAY_MS);

        // Step 4: Send 0x78 open door
        byte[] openCmd = BleCommandBuilder.buildOpenDoor(deviceId);
        byte[] openResp = sendAndWaitForNotification(opId, opFinished, openCmd);
        if (openResp == null) {
            throw new BleProtocolException("No response to open door command");
        }

        BleResponse openResponse = BleCommandBuilder.parseResponse(deviceId, openResp);
        String openProblem = responseProblem(openResponse, BleCommandBuilder.CMD_OPEN_DOOR, "Open door");
        if (openProblem != null) {
            throw new BleProtocolException(openProblem);
        }
        return openResponse;
    }

    /**
     * Lock-side credential rotation read (0x76 request / 0x77 packet reads). Returns
     * the new 64-hex credential and persists it locally.
     */
    private String refetchCredentialFromLock(int opId, AtomicBoolean opFinished, int deviceId)
            throws Exception {
        byte[] refetchCmd = BleCommandBuilder.buildCredentialRefetch(deviceId, deviceId);
        byte[] refetchResp = sendAndWaitForNotification(opId, opFinished, refetchCmd);

        if (refetchResp == null) {
            throw new BleProtocolException("No response to credential refetch");
        }

        BleResponse refetchResponse = BleCommandBuilder.parseResponse(deviceId, refetchResp);
        String problem = responseProblem(refetchResponse, BleCommandBuilder.CMD_CREDENTIAL_REFETCH,
            "Credential refetch");
        if (problem != null) {
            throw new BleProtocolException(problem);
        }
        if (!refetchResponse.isSuccess()) {
            throw new BleProtocolException("Credential refetch rejected: " + refetchResponse.getResultCode());
        }

        if (refetchResponse.plainData.length < 4) {
            throw new BleProtocolException("Credential refetch response too short");
        }

        int packetCount = refetchResponse.plainData[1] & 0xFF;
        int credentialLength = ((refetchResponse.plainData[2] & 0xFF))
                             | ((refetchResponse.plainData[3] & 0xFF) << 8);
        int expectedCrc = refetchResponse.plainData.length > 4 ? (refetchResponse.plainData[4] & 0xFF) : -1;

        Log.d(TAG, "Refetch: packets=" + packetCount + " credLen=" + credentialLength + " expectedCrc=" + expectedCrc);

        if (packetCount <= 0 || credentialLength <= 0) {
            throw new BleProtocolException("Credential refetch returned invalid packet metadata");
        }

        byte[][] chunks = new byte[packetCount][];
        for (int i = 0; i < packetCount; i++) {
            byte[] readCmd = BleCommandBuilder.buildReadPacket(deviceId, i);
            byte[] readResp = sendAndWaitForNotification(opId, opFinished, readCmd);
            if (readResp == null) {
                throw new BleProtocolException("No response to read packet " + i);
            }
            BleResponse readResponse = BleCommandBuilder.parseResponse(deviceId, readResp);
            String readProblem = responseProblem(readResponse, BleCommandBuilder.CMD_READ_PACKET,
                "Read packet " + i);
            if (readProblem != null) {
                throw new BleProtocolException(readProblem);
            }
            if (readResponse.plainData.length <= 1) {
                throw new BleProtocolException("Read packet " + i + " response too short");
            }
            int packetIndex = readResponse.plainData[0] & 0xFF;
            if (packetIndex >= packetCount) {
                throw new BleProtocolException("Read packet index out of range: " + packetIndex);
            }
            chunks[packetIndex] = Arrays.copyOfRange(readResponse.plainData, 1, readResponse.plainData.length);
        }

        byte[] credentialBytes = new byte[0];
        for (int i = 0; i < packetCount; i++) {
            if (chunks[i] == null) {
                throw new BleProtocolException("Missing credential packet " + i);
            }
            byte[] newCred = new byte[credentialBytes.length + chunks[i].length];
            System.arraycopy(credentialBytes, 0, newCred, 0, credentialBytes.length);
            System.arraycopy(chunks[i], 0, newCred, credentialBytes.length, chunks[i].length);
            credentialBytes = newCred;
        }

        if (credentialLength > 0 && credentialBytes.length >= credentialLength) {
            byte[] trimmed = new byte[credentialLength];
            System.arraycopy(credentialBytes, 0, trimmed, 0, credentialLength);
            credentialBytes = trimmed;
        }

        if (expectedCrc >= 0) {
            int actualCrc = com.midairlogn.seudoorunlock.crypto.CRC8.compute(credentialBytes);
            if (actualCrc != expectedCrc) {
                Log.w(TAG, "Credential CRC mismatch: expected=" + expectedCrc + " actual=" + actualCrc);
                throw new BleProtocolException("Credential CRC verification failed");
            }
            Log.d(TAG, "Credential CRC verified OK");
        }

        String hex = CryptoUtils.bytesToHex(credentialBytes).toUpperCase(Locale.ROOT);
        if (!hex.matches("^[0-9A-F]{64}$")) {
            throw new BleProtocolException("Door lock returned invalid refreshed credential");
        }

        if (!cache.isSessionRevision(activeSessionRevision)) {
            throw new BleProtocolException("Signed-in account changed");
        }
        int cachedDeviceId = cache.getDeviceId();
        if (cachedDeviceId != 0 && cachedDeviceId != deviceId) {
            // Do not overwrite the cached lock's credential under the wrong BLE MAC
            // when a different lock was reached via service UUID fallback.
            Log.w(TAG, "Skipping rotated BLE key persist: device_id=" + deviceId
                + " differs from cached=" + cachedDeviceId);
            return hex;
        }
        cache.saveDoorLock(deviceId, cache.getBleMac(), hex, cache.getCredentialId());
        cache.updateTimestamp();
        return hex;
    }

    /** Describes why a response frame is invalid for the expected command, or null. */
    private static String responseProblem(BleResponse response, int expectedCommand, String stage) {
        if (response.commandType != expectedCommand) {
            return stage + " response command mismatch: " + response.commandType;
        }
        if (!response.crcValid) {
            return stage + " response CRC check failed";
        }
        return null;
    }

    private synchronized byte[] sendAndWaitForNotification(int opId, AtomicBoolean opFinished,
                                                           byte[] data) throws InterruptedException {
        if (!isActiveOp(opId, opFinished)) {
            throw new IllegalStateException("BLE operation cancelled");
        }
        waitingForWrite = true;
        lastWriteStatus = BluetoothGatt.GATT_FAILURE;
        waitingForNotification = true;
        lastNotificationData = null;

        if (!writeCharacteristic(data)) {
            waitingForWrite = false;
            waitingForNotification = false;
            throw new IllegalStateException("Failed to start BLE write");
        }

        long deadline = System.currentTimeMillis() + OPERATION_TIMEOUT_MS;
        while (waitingForWrite && isActiveOp(opId, opFinished) && System.currentTimeMillis() < deadline) {
            wait(Math.max(1, deadline - System.currentTimeMillis()));
        }
        if (!isActiveOp(opId, opFinished)) {
            waitingForWrite = false;
            waitingForNotification = false;
            throw new IllegalStateException("BLE operation cancelled");
        }
        if (waitingForWrite) {
            waitingForWrite = false;
            waitingForNotification = false;
            throw new IllegalStateException("BLE write timed out");
        }
        if (lastWriteStatus != BluetoothGatt.GATT_SUCCESS) {
            waitingForNotification = false;
            throw new IllegalStateException("BLE write failed: " + lastWriteStatus);
        }

        while (waitingForNotification && isActiveOp(opId, opFinished) && System.currentTimeMillis() < deadline) {
            wait(Math.max(1, deadline - System.currentTimeMillis()));
        }
        if (!isActiveOp(opId, opFinished)) {
            throw new IllegalStateException("BLE operation cancelled");
        }

        return lastNotificationData;
    }

    @SuppressLint("MissingPermission")
    private boolean writeCharacteristic(byte[] data) {
        if (bluetoothGatt == null || writeCharacteristic == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return bluetoothGatt.writeCharacteristic(writeCharacteristic, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                    == BluetoothStatusCodes.SUCCESS;
            } else {
                writeCharacteristic.setValue(data);
                writeCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                return bluetoothGatt.writeCharacteristic(writeCharacteristic);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to write BLE characteristic", e);
            return false;
        }
    }

    private void scheduleTimeout(int opId, AtomicBoolean opFinished, int delayMs, String message) {
        timeoutHandler.postDelayed(() -> {
            if (pendingCallback != null && isActiveOp(opId, opFinished)) {
                if (!unlockFlowStarted && targetDevice != null) {
                    cleanupGattOnly();
                    retryOrFail(opId, opFinished, message);
                } else {
                    fail(opId, opFinished, message);
                }
            }
        }, delayMs);
    }

    private boolean isStaleGatt(BluetoothGatt gatt) {
        return gatt == null || gatt != bluetoothGatt;
    }

    private void success(int opId, AtomicBoolean opFinished, String message) {
        complete(opId, opFinished, message, false);
    }

    private void activationSuccess(int opId, AtomicBoolean opFinished, String message) {
        complete(opId, opFinished, message, true);
    }

    private void complete(int opId, AtomicBoolean opFinished, String message, boolean activation) {
        if (!opFinished.compareAndSet(false, true)) return;
        if (opId == currentOpId.get()) {
            isProcessing.set(false);
            clearActivationState();
            cleanupGatt();
        }
        mainHandler.post(() -> {
            BleCallback callback = pendingCallback;
            if (callback == null) {
                Log.d(TAG, "Dropping BLE result: no callback registered");
                return;
            }
            if (opId != currentOpId.get()) {
                Log.d(TAG, "Dropping stale BLE result: superseded by a newer operation");
                return;
            }
            pendingCallback = null;
            if (activation) {
                callback.onActivationSuccess(message);
            } else {
                callback.onSuccess(message);
            }
        });
    }

    private void fail(int opId, AtomicBoolean opFinished, String message) {
        if (!opFinished.compareAndSet(false, true)) return;
        if (opId == currentOpId.get()) {
            isProcessing.set(false);
            clearActivationState();
            cleanupGatt();
        }
        mainHandler.post(() -> {
            BleCallback callback = pendingCallback;
            if (callback == null) {
                Log.d(TAG, "Dropping BLE result: no callback registered");
                return;
            }
            if (opId != currentOpId.get()) {
                Log.d(TAG, "Dropping stale BLE result: superseded by a newer operation");
                return;
            }
            pendingCallback = null;
            callback.onError(message);
        });
    }

    @SuppressLint("MissingPermission")
    private void cleanupGatt() {
        timeoutHandler.removeCallbacksAndMessages(null);
        stopActiveScan();
        cleanupGattOnly();
    }

    @SuppressLint("MissingPermission")
    private void stopActiveScan() {
        BluetoothLeScanner scanner = activeScanner;
        ScanCallback callback = activeScanCallback;
        activeScanner = null;
        activeScanCallback = null;
        if (scanner != null && callback != null) {
            stopScanQuietly(scanner, callback);
        }
    }

    @SuppressLint("MissingPermission")
    private void cleanupGattOnly() {
        BluetoothGatt gatt = bluetoothGatt;
        bluetoothGatt = null;
        if (gatt != null) {
            try {
                gatt.disconnect();
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to disconnect BLE GATT", e);
            }
            try {
                gatt.close();
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to close BLE GATT", e);
            }
        }
        writeCharacteristic = null;
        readCharacteristic = null;
        synchronized (this) {
            waitingForWrite = false;
            waitingForNotification = false;
            waitingForDescriptor = false;
            notifyAll();
        }
    }

    @SuppressLint("MissingPermission")
    private void stopScanQuietly(BluetoothLeScanner scanner, ScanCallback callback) {
        try {
            scanner.stopScan(callback);
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to stop BLE scan", e);
        }
    }

    private static String safeMessage(Throwable throwable) {
        String message = throwable.getMessage();
        return message != null && !message.isEmpty() ? message : throwable.getClass().getSimpleName();
    }

    private static boolean hasDoorService(ScanRecord scanRecord) {
        if (scanRecord == null) return false;
        List<ParcelUuid> serviceUuids = scanRecord.getServiceUuids();
        if (serviceUuids == null) return false;
        for (ParcelUuid parcelUuid : serviceUuids) {
            if (SERVICE_UUID.equals(parcelUuid.getUuid())) return true;
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    private static String safeDeviceAddress(BluetoothDevice device) {
        if (device == null) return "";
        try {
            String address = device.getAddress();
            return address != null ? address : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    @SuppressLint("MissingPermission")
    private static String safeDeviceName(BluetoothDevice device) {
        if (device == null) return null;
        try {
            return device.getName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int parseDeviceId(String deviceName) {
        if (deviceName == null || !deviceName.startsWith("XN-")) return 0;
        int start = 3;
        int end = start;
        while (end < deviceName.length() && Character.isDigit(deviceName.charAt(end))) {
            end++;
        }
        if (end == start) return 0;
        try {
            return Integer.parseInt(deviceName.substring(start, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean matchesTargetName(String deviceName, String targetName) {
        if (deviceName == null) return false;
        if (deviceName.equals(targetName)) return true;
        if (!deviceName.startsWith(targetName) || deviceName.length() == targetName.length()) {
            return false;
        }
        char delimiter = deviceName.charAt(targetName.length());
        return delimiter == '-' || delimiter == '_' || delimiter == ' ';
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

    @SuppressLint("MissingPermission")
    private void activateDigitalCredential(int opId, AtomicBoolean opFinished) {
        int deviceId = cache.getDeviceId();
        int projectId = getEffectiveProjectId();
        int appId = getEffectiveAppId();

        CredentialApi activationApi = new CredentialApi(cache);

        // Step 1: Resolve project IDs if missing or still using legacy defaults
        if (shouldResolveProjectIds()) {
            activationApi.fetchProjectByDeviceId(deviceId,
                new CredentialApi.ActivationCallback() {
                    @Override
                    public void onSuccess(com.midairlogn.seudoorunlock.model.NfcActivationStep step) {
                        if (!isActiveOp(opId, opFinished)) return;
                        int resolvedProjectId = getEffectiveProjectId();
                        int resolvedAppId = getEffectiveAppId();
                        proceedWithCredentialLookup(opId, opFinished, deviceId, resolvedProjectId, resolvedAppId, activationApi);
                    }
                    @Override
                    public void onError(String message) {
                        if (!isActiveOp(opId, opFinished)) return;
                        Log.w(TAG, "fetchProjectByDeviceId failed: " + message + ", using defaults");
                        proceedWithCredentialLookup(opId, opFinished, deviceId, projectId, appId, activationApi);
                    }
                });
        } else {
            proceedWithCredentialLookup(opId, opFinished, deviceId, projectId, appId, activationApi);
        }
    }

    private void proceedWithCredentialLookup(int opId, AtomicBoolean opFinished,
                                             int deviceId, int projectId, int appId,
                                             CredentialApi activationApi) {
        if (!isActiveOp(opId, opFinished)) return;
        // Step 2: Find or create digital credential
        activationApi.findOrCreateDigitalCredential(deviceId, projectId, appId,
            new CredentialApi.ActivationCallback() {
                @Override
                public void onSuccess(com.midairlogn.seudoorunlock.model.NfcActivationStep step) {
                    if (!isActiveOp(opId, opFinished)) return;
                    String credentialId = step.credentialId;
                    if (credentialId == null || credentialId.isEmpty()) {
                        fail(opId, opFinished, "Server did not return credential ID");
                        return;
                    }
                    proceedWithBleActivation(opId, opFinished, deviceId, credentialId, projectId, appId, activationApi);
                }
                @Override
                public void onError(String message) {
                    if (!isActiveOp(opId, opFinished)) return;
                    fail(opId, opFinished, "Credential lookup failed: " + message);
                }
            });
    }

    @SuppressLint("MissingPermission")
    private void proceedWithBleActivation(int opId, AtomicBoolean opFinished,
                                          int deviceId, String credentialId,
                                          int projectId, int appId,
                                          CredentialApi activationApi) {
        if (!isActiveOp(opId, opFinished)) return;
        // Step 3: Start BLE activation
        activationApi.startBleActivation(deviceId, credentialId, projectId, appId,
            new CredentialApi.ActivationCallback() {
                @Override
                public void onSuccess(com.midairlogn.seudoorunlock.model.NfcActivationStep step) {
                    if (!isActiveOp(opId, opFinished)) return;
                    // Store activation state for use after connection
                    pendingActivationStep = step;
                    pendingActivationApi = activationApi;
                    pendingActivationProjectId = projectId;
                    pendingActivationAppId = appId;
                    isActivationFlow = true;

                    String cachedMac = cache.getBleMac();
                    if (!cachedMac.isEmpty()) {
                        try {
                            BluetoothDevice device = bluetoothAdapter.getRemoteDevice(cachedMac);
                            if (device != null) {
                                connectToDevice(opId, opFinished, device, deviceId, true);
                                return;
                            }
                        } catch (IllegalArgumentException e) {
                            Log.w(TAG, "Cached BLE MAC is invalid during activation, falling back to scan", e);
                        }
                    }
                    startScanAndConnect(opId, opFinished);
                }
                @Override
                public void onError(String message) {
                    if (!isActiveOp(opId, opFinished)) return;
                    fail(opId, opFinished, "BLE activation start failed: " + message);
                }
            });
    }

    private void runBleActivationLoop(int opId, AtomicBoolean opFinished) {
        try {
            NfcActivationStep currentStep = pendingActivationStep;
            CredentialApi activationApi = pendingActivationApi;
            int projectId = pendingActivationProjectId;
            int appId = pendingActivationAppId;
            int deviceId = activeDeviceId != 0 ? activeDeviceId : cache.getDeviceId();

            for (int round = 0; round < MAX_ACTIVATION_ROUNDS; round++) {
                if (currentStep.isComplete()) {
                    String credentialHex = currentStep.credentialHex;
                    if (credentialHex == null || credentialHex.isEmpty()) {
                        throw new Exception("Activation did not return local credential");
                    }
                    if (!cache.isSessionRevision(activeSessionRevision)) {
                        throw new Exception("Signed-in account changed");
                    }
                    cache.saveDoorLock(deviceId, cache.getBleMac(),
                        credentialHex, parseCredentialId(currentStep.credentialId, cache.getCredentialId()),
                        projectId, appId);
                    cache.updateTimestamp();
                    activationSuccess(opId, opFinished, "Digital key activated");
                    return;
                }

                java.util.List<String> responses = new java.util.ArrayList<>();
                for (String packet : currentStep.packets) {
                    byte[] request = CryptoUtils.hexToBytes(packet);
                    byte[] resp = sendAndWaitForNotification(opId, opFinished, request);
                    if (resp == null || resp.length == 0) {
                        throw new Exception("Door lock returned no activation response");
                    }
                    responses.add(CryptoUtils.bytesToHex(resp));
                }

                currentStep = activationApi.submitActivationResponsesSync(currentStep, responses,
                    "ble", projectId, appId);
            }

            throw new Exception("BLE activation round limit exceeded");
        } catch (Exception e) {
            if (opFinished.get()) {
                Log.d(TAG, "BLE activation aborted after finish/cancel: " + e.getMessage());
            } else {
                Log.e(TAG, "BLE activation error", e);
            }
            fail(opId, opFinished, "BLE activation error: " + e.getMessage());
        }
    }

    private void clearActivationState() {
        pendingActivationStep = null;
        pendingActivationApi = null;
        pendingActivationProjectId = 0;
        pendingActivationAppId = 0;
        isActivationFlow = false;
    }

    private static int parseCredentialId(String credentialId, int fallback) {
        if (credentialId == null || credentialId.isEmpty()) return fallback;
        try { return Integer.parseInt(credentialId); } catch (NumberFormatException e) { return fallback; }
    }

    /** Terminal protocol failure: the lock answered, but the exchange is invalid. */
    private static final class BleProtocolException extends Exception {
        BleProtocolException(String message) { super(message); }
    }

    // Activation state fields
    private volatile com.midairlogn.seudoorunlock.model.NfcActivationStep pendingActivationStep;
    private volatile CredentialApi pendingActivationApi;
    private volatile int pendingActivationProjectId;
    private volatile int pendingActivationAppId;
    private volatile boolean isActivationFlow = false;

    public void onDestroy() {
        currentOpId.incrementAndGet();
        activeOpFinished.set(true);
        cleanupGatt();
        isProcessing.set(false);
        clearActivationState();
        pendingCallback = null;
    }
}
