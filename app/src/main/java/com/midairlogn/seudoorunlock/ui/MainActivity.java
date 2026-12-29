package com.midairlogn.seudoorunlock.ui;

import android.Manifest;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

import com.midairlogn.seudoorunlock.R;
import com.midairlogn.seudoorunlock.SettingsActivity;
import com.midairlogn.seudoorunlock.UnlockManagerHolder;
import com.midairlogn.seudoorunlock.api.AuthApi;
import com.midairlogn.seudoorunlock.api.CredentialApi;
import com.midairlogn.seudoorunlock.api.CredentialRefreshPolicy;
import com.midairlogn.seudoorunlock.ble.BleUnlockManager;
import com.midairlogn.seudoorunlock.model.DoorLockInfo;
import com.midairlogn.seudoorunlock.model.DoorResponse;
import com.midairlogn.seudoorunlock.nfc.NfcUnlockManager;
import com.midairlogn.seudoorunlock.storage.CredentialCache;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "ZL_Main";
    private static final String PREF_SELECTED_METHOD = "selected_method";
    private static final String PREF_LAST_AUTO_REFRESH = "last_auto_refresh_attempt";
    private static final String METHOD_NFC = "nfc";
    private static final String METHOD_BLE = "ble";
    private static final long AUTO_CLOSE_DELAY_MS = 3_000;
    private static final long STATUS_RESTORE_DELAY_MS = 10_000;
    private static final long ERROR_RESTORE_DELAY_MS = 6_000;
    private static final String STATE_AUTO_CLOSE_DEADLINE = "auto_close_deadline_uptime";
    private static final String STATE_TRANSIENT_STATUS = "transient_status";
    private static final String STATE_TRANSIENT_MESSAGE = "transient_message";
    private static final String STATE_STATUS_RESTORE_DEADLINE = "status_restore_deadline_uptime";
    private static final int TRANSIENT_NONE = 0;
    private static final int TRANSIENT_SUCCESS = 1;
    private static final int TRANSIENT_ERROR = 2;

    private static final int RESULT_NFC_SUCCESS = 1;
    private static final int RESULT_NFC_ERROR = 2;
    private static final int RESULT_BLE_SUCCESS = 4;
    private static final int RESULT_BLE_ACTIVATED = 5;
    private static final int RESULT_BLE_ERROR = 6;

    private static final class PendingUnlockResult {
        final int type;
        final DoorResponse response;
        final String message;
        final boolean credentialRefreshed;

        PendingUnlockResult(int type, DoorResponse response, String message, boolean credentialRefreshed) {
            this.type = type;
            this.response = response;
            this.message = message;
            this.credentialRefreshed = credentialRefreshed;
        }
    }

    private static volatile PendingUnlockResult pendingUnlockResult;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (!hasAllPermissions() && !shouldShowRationale()) {
                    showSettingsDialog();
                }
                updateStatusDisplay();
            });

    // Views
    private ImageButton btnRefresh;
    private ImageButton btnSettings;
    private ImageButton btnInfo;
    private StatusPulseView statusPulseView;
    private View statusIconContainer;
    private ImageView ivStatusIcon;
    private TextView tvStatusTitle;
    private TextView tvStatusDetail;
    private com.google.android.material.button.MaterialButton btnEnableNfc;
    private com.google.android.material.button.MaterialButton btnBleUnlock;
    private com.google.android.material.button.MaterialButton btnGrantPermissions;
    private com.google.android.material.button.MaterialButtonToggleGroup toggleGroup;
    private com.google.android.material.button.MaterialButton btnLogout;

    // Managers
    private CredentialCache cache;
    private NfcUnlockManager nfcManager;
    private BleUnlockManager bleManager;
    private CredentialApi credentialApi;
    private AuthApi authApi;
    private SharedPreferences prefs;
    private String selectedMethod;

    private NfcUnlockManager getNfcManager() {
        if (nfcManager == null) {
            nfcManager = UnlockManagerHolder.getInstance(this).nfcManager();
        }
        return nfcManager;
    }

    private BleUnlockManager getBleManager() {
        if (bleManager == null) {
            bleManager = UnlockManagerHolder.getInstance(this).bleManager();
        }
        return bleManager;
    }

    private CredentialApi getCredentialApi() {
        if (credentialApi == null) {
            credentialApi = new CredentialApi(cache);
        }
        return credentialApi;
    }

    private AuthApi getAuthApi() {
        if (authApi == null) {
            authApi = new AuthApi(cache);
        }
        return authApi;
    }

    // NFC state
    private BroadcastReceiver nfcStateReceiver;
    private long lastNfcStateChangeTime = 0;
    private static final long NFC_STATE_DEBOUNCE_MS = 500;
    private boolean isResumed = false;
    private boolean isBusy = false;
    private boolean isRefreshing = false;
    private boolean nfcUnlockStartedInUi = false;
    private boolean reloginPromptShowing = false;
    private boolean credentialInfoShowing = false;
    private boolean logoutDialogShowing = false;
    private boolean permissionRationaleShowing = false;
    private boolean permissionSettingsShowing = false;

    private final ClickDebounce settingsDebounce = new ClickDebounce();
    private final ClickDebounce infoDebounce = new ClickDebounce();
    private final ClickDebounce enableNfcDebounce = new ClickDebounce();
    private final ClickDebounce grantPermDebounce = new ClickDebounce();
    private final ClickDebounce bleUnlockDebounce = new ClickDebounce();
    private final ClickDebounce logoutDebounce = new ClickDebounce();

    private final NfcUnlockManager.NfcCallback nfcCallback = new NfcUnlockManager.NfcCallback() {
        @Override
        public void onUnlockStarted() {
            // Reader mode is armed on every screen, so the tag may arrive while the
            // Bluetooth tab is showing: bring the NFC view forward for the attempt.
            if (isFinishing() || isDestroyed()) return;
            beginNfcUnlock();
        }

        @Override
        public void onSuccess(DoorResponse response, boolean credentialRefreshed) {
            if (deferUnlockResult()) {
                pendingUnlockResult = new PendingUnlockResult(RESULT_NFC_SUCCESS, response, null, credentialRefreshed);
                return;
            }
            handleNfcSuccess(response, credentialRefreshed);
        }

        @Override
        public void onError(String message) {
            if (deferUnlockResult()) {
                pendingUnlockResult = new PendingUnlockResult(RESULT_NFC_ERROR, null, message, false);
                return;
            }
            handleNfcError(message);
        }
    };

    private final BleUnlockManager.BleCallback bleCallback = new BleUnlockManager.BleCallback() {
        @Override
        public void onSuccess(String message) {
            if (deferUnlockResult()) {
                pendingUnlockResult = new PendingUnlockResult(RESULT_BLE_SUCCESS, null, message, false);
                return;
            }
            handleBleSuccess(message);
        }

        @Override
        public void onActivationSuccess(String message) {
            if (deferUnlockResult()) {
                pendingUnlockResult = new PendingUnlockResult(RESULT_BLE_ACTIVATED, null, message, false);
                return;
            }
            handleBleActivation(message);
        }

        @Override
        public void onError(String message) {
            if (deferUnlockResult()) {
                pendingUnlockResult = new PendingUnlockResult(RESULT_BLE_ERROR, null, message, false);
                return;
            }
            handleBleError(message);
        }
    };

    private boolean deferUnlockResult() {
        return !isFinishing() && !isResumed;
    }

    /** Set by another screen that hands a tapped tag over; consumed in onResume. */
    private static volatile boolean nfcTabRequested;

    /** Another foreground screen saw a door tag: show the NFC view when this screen resumes. */
    public static void requestNfcTabOnResume() {
        nfcTabRequested = true;
    }

    private void handleNfcSuccess(DoorResponse response, boolean credentialRefreshed) {
        nfcUnlockStartedInUi = false;
        if (response != null) {
            showSuccessState();
            boolean autoClosing = scheduleAutoClose();
            if (!autoClosing) {
                // The auto-close toast already announces success; showing the extra
                // message alongside it would just be cancelled immediately.
                if (credentialRefreshed) {
                    showToast(R.string.credential_refreshed_auto, Toast.LENGTH_SHORT);
                } else {
                    showToast(R.string.unlock_success, Toast.LENGTH_SHORT);
                }
            }
        } else {
            // Activation completed
            cancelStatusRestore();
            updateStatusDisplay();
            showToast(R.string.activation_success, Toast.LENGTH_SHORT);
        }
        setBusy(false);
    }

    private void handleNfcError(String message) {
        boolean unlockStarted = nfcUnlockStartedInUi;
        nfcUnlockStartedInUi = false;
        // Non-door tags are rejected before any unlock begins; never flash "Unlock failed"
        // when the user only tapped an unrelated card.
        if (NfcUnlockManager.MSG_TAG_NOT_A_DOOR_LOCK.equals(message)) {
            showToast(R.string.not_a_door_tag, Toast.LENGTH_SHORT);
            setBusy(false);
            updateStatusDisplay();
            return;
        }
        if (NfcUnlockManager.MSG_TAG_UNREADABLE.equals(message)) {
            showToast(R.string.nfc_tag_unreadable, Toast.LENGTH_SHORT);
            setBusy(false);
            updateStatusDisplay();
            return;
        }
        if (NfcUnlockManager.MSG_NOT_NFC_A.equals(message)) {
            showToast(R.string.nfc_not_nfca_tag, Toast.LENGTH_SHORT);
            setBusy(false);
            updateStatusDisplay();
            return;
        }
        if (NfcUnlockManager.MSG_DOOR_NO_RESPONSE.equals(message)
                && (!unlockStarted || !METHOD_NFC.equals(selectedMethod))) {
            showToast(R.string.nfc_no_response_retap, Toast.LENGTH_SHORT);
            setBusy(false);
            updateStatusDisplay();
            return;
        }
        boolean signInRequired = isSignInRequiredMessage(message);
        if (signInRequired) {
            message = getString(R.string.session_expired_relogin_required);
        } else if (NfcUnlockManager.MSG_DOOR_NO_RESPONSE.equals(message)) {
            message = getString(R.string.nfc_no_response_retap);
        } else if (NfcUnlockManager.MSG_NO_CREDENTIALS.equals(message)) {
            message = getString(R.string.err_credential_unavailable);
        } else if (NfcUnlockManager.MSG_CMD_BUILD_FAILED.equals(message)) {
            message = getString(R.string.nfc_command_build_failed);
        } else if (NfcUnlockManager.MSG_TAG_DEVICE_MISMATCH.equals(message)) {
            message = getString(R.string.nfc_tag_device_mismatch);
        } else if (NfcUnlockManager.MSG_COMM_FAILED.equals(message)) {
            message = getString(R.string.nfc_error);
        }
        showErrorState(message);
        setBusy(false);
        if (signInRequired) {
            promptReLogin();
        }
    }

    private void handleBleSuccess(String message) {
        showSuccessState();
        btnBleUnlock.setEnabled(true);
        if (!scheduleAutoClose()) {
            if (BleUnlockManager.MSG_DOOR_OPENED_REFRESHED.equals(message)) {
                showToast(R.string.credential_refreshed_auto, Toast.LENGTH_SHORT);
            } else if (BleUnlockManager.MSG_DOOR_OPENED.equals(message)) {
                showToast(R.string.unlock_success, Toast.LENGTH_SHORT);
            } else {
                showToast(message, Toast.LENGTH_SHORT);
            }
        }
    }

    private void handleBleActivation(String message) {
        cancelStatusRestore();
        updateStatusDisplay();
        btnBleUnlock.setEnabled(true);
        showToast(R.string.activation_success, Toast.LENGTH_SHORT);
    }

    private void handleBleError(String message) {
        boolean signInRequired = isSignInRequiredMessage(message);
        if (signInRequired) {
            message = getString(R.string.session_expired_relogin_required);
        } else if (BleUnlockManager.MSG_BLE_DISABLED.equals(message)) {
            message = getString(R.string.ble_disabled);
        } else if (BleUnlockManager.MSG_NO_CREDENTIALS.equals(message)) {
            message = getString(R.string.err_credential_unavailable);
        } else if (BleUnlockManager.MSG_DEVICE_NOT_FOUND.equals(message)) {
            message = getString(R.string.ble_device_not_found);
        } else if (BleUnlockManager.MSG_CONNECT_TIMEOUT.equals(message)) {
            message = getString(R.string.ble_connect_timeout);
        }
        showErrorState(message);
        btnBleUnlock.setEnabled(true);
        if (signInRequired) {
            promptReLogin();
        }
    }

    /**
     * Refresh failures wrap the underlying reason ("Credential update failed: …"), so
     * the sign-in condition is detected by marker instead of exact match.
     */
    private static boolean isSignInRequiredMessage(String message) {
        return message != null && message.contains(CredentialApi.SIGNIN_REQUIRED_MESSAGE);
    }

    private void consumePendingUnlockResult() {
        PendingUnlockResult result = pendingUnlockResult;
        pendingUnlockResult = null;
        if (result == null) return;
        switch (result.type) {
            case RESULT_NFC_SUCCESS: handleNfcSuccess(result.response, result.credentialRefreshed); break;
            case RESULT_NFC_ERROR: handleNfcError(result.message); break;
            case RESULT_BLE_SUCCESS: handleBleSuccess(result.message); break;
            case RESULT_BLE_ACTIVATED: handleBleActivation(result.message); break;
            case RESULT_BLE_ERROR: handleBleError(result.message); break;
            default: break;
        }
    }

    // Animation
    private AnimatorSet iconAnimator;
    private ValueAnimator orbColorAnimator;
    private int currentOrbColor;
    private int currentIconResId;
    private final Handler handler = new Handler(android.os.Looper.getMainLooper());
    private Toast activeToast;
    private Runnable restoreRunnable;
    /** Delay of the currently scheduled return-to-ready, for interaction postponement. */
    private long pendingStatusRestoreDelay;
    private long statusRestoreDeadlineUptime;
    private int currentTransientStatus = TRANSIENT_NONE;
    private String currentTransientMessage;
    private Runnable autoCloseRunnable;
    private long autoCloseDeadlineUptime;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_main);

        cache = CredentialCache.getInstance(this);
        prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, MODE_PRIVATE);

        // Keystore-free check: a tag-triggered cold start must reach the unlock path
        // without blocking the main thread on keystore initialization.
        if (!cache.hasSessionFast()) {
            navigateToLogin();
            return;
        }

        initViews();
        // Register listeners before handling the tag intent: switching to the NFC tab
        // for a tag-triggered start must persist the selection like a manual toggle.
        // Listener registration is trivial and delays nothing.
        setupListeners();
        // Handle a tag intent before anything that can delay it (permission prompts,
        // credential sync) — the tag is only answerable for a short while.
        if (savedInstanceState == null) {
            handleNfcIntent(getIntent());
        }
        restoreAutoClose(savedInstanceState);
        if (isFinishing()) {
            return;
        }
        restoreTransientStatus(savedInstanceState);
        restoreBusyState(savedInstanceState);
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main_menu, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.action_settings) {
            openSettings();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void openSettings() {
        if (!settingsDebounce.allow()) return;
        Intent intent = new Intent(this, SettingsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
    }

    private void initViews() {
        btnRefresh = findViewById(R.id.btnRefresh);
        btnSettings = findViewById(R.id.btnSettings);
        btnInfo = findViewById(R.id.btnInfo);
        statusPulseView = findViewById(R.id.statusPulseView);
        statusIconContainer = findViewById(R.id.statusIconContainer);
        ivStatusIcon = findViewById(R.id.ivStatusIcon);
        currentOrbColor = ContextCompat.getColor(this, R.color.primary_container);
        statusPulseView.setInnerRadiusPx(
                getResources().getDimensionPixelSize(R.dimen.status_icon_size) * 0.5f);
        tvStatusTitle = findViewById(R.id.tvStatusTitle);
        tvStatusDetail = findViewById(R.id.tvStatusDetail);
        btnEnableNfc = findViewById(R.id.btnEnableNfc);
        btnBleUnlock = findViewById(R.id.btnBleUnlock);
        btnGrantPermissions = findViewById(R.id.btnGrantPermissions);
        toggleGroup = findViewById(R.id.toggleGroup);
        btnLogout = findViewById(R.id.btnLogout);

        selectedMethod = prefs.getString(PREF_SELECTED_METHOD, METHOD_NFC);
        updateTabSelection();
        updateStatusDisplay();
    }

    private void setupListeners() {
        btnRefresh.setOnClickListener(v -> {
            if (isRefreshing) return;
            isRefreshing = true;
            refreshCredentials();
            startRefreshAnimation();
        });

        btnSettings.setOnClickListener(v -> openSettings());

        btnInfo.setOnClickListener(v -> {
            if (!infoDebounce.allow()) return;
            showCredentialInfoDialog();
        });

        toggleGroup.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (isChecked) {
                if (checkedId == R.id.btnTabNfc) {
                    selectedMethod = METHOD_NFC;
                    enableNfcReaderModeIfIdle();
                } else if (checkedId == R.id.btnTabBle) {
                    // Reader mode stays armed: a tag tap jumps back to the NFC view.
                    selectedMethod = METHOD_BLE;
                    // Bluetooth permissions are only needed when BLE is actually used;
                    // prompting at startup would pop a dialog over a tag interaction.
                    if (!hasAllPermissions()) requestPermissions();
                }
                prefs.edit().putString(PREF_SELECTED_METHOD, selectedMethod).apply();
                updateStatusDisplay();
            }
        });

        btnBleUnlock.setOnClickListener(v -> {
            if (!bleUnlockDebounce.allow()) return;
            attemptBleUnlock();
        });

        btnEnableNfc.setOnClickListener(v -> {
            if (!enableNfcDebounce.allow()) return;
            Intent intent = new Intent(android.provider.Settings.ACTION_NFC_SETTINGS);
            startActivity(intent);
        });

        btnGrantPermissions.setOnClickListener(v -> {
            if (!grantPermDebounce.allow()) return;
            requestPermissions();
        });

        btnLogout.setOnClickListener(v -> {
            if (!logoutDebounce.allow() || logoutDialogShowing || isFinishing() || isDestroyed()) return;
            logoutDialogShowing = true;
            new AlertDialog.Builder(this)
                .setMessage(R.string.logout_confirm)
                .setPositiveButton(R.string.yes, (d, w) -> {
                    pendingUnlockResult = null;
                    cache.clear();
                    if (nfcManager != null) nfcManager.onDestroy();
                    if (bleManager != null) bleManager.onDestroy();
                    navigateToLogin();
                })
                .setNegativeButton(R.string.no, null)
                .setOnDismissListener(d -> logoutDialogShowing = false)
                .show();
        });
    }

    private void updateTabSelection() {
        switch (selectedMethod) {
            case METHOD_NFC:
                toggleGroup.check(R.id.btnTabNfc);
                break;
            case METHOD_BLE:
            default:
                toggleGroup.check(R.id.btnTabBle);
                break;
        }
    }

    private void registerNfcStateReceiver() {
        if (nfcStateReceiver != null) return;
        IntentFilter filter = new IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED);
        nfcStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int state = intent.getIntExtra(NfcAdapter.EXTRA_ADAPTER_STATE, NfcAdapter.STATE_OFF);
                if (state == NfcAdapter.STATE_ON || state == NfcAdapter.STATE_OFF) {
                    long now = System.currentTimeMillis();
                    if (now - lastNfcStateChangeTime < NFC_STATE_DEBOUNCE_MS) return;
                    lastNfcStateChangeTime = now;
                    
                    runOnUiThread(() -> {
                        updateStatusDisplay();
                        if (state == NfcAdapter.STATE_ON) {
                            enableNfcReaderModeIfIdle();
                        } else {
                            getNfcManager().disableReaderMode(MainActivity.this);
                        }
                    });
                }
            }
        };
        // Use RECEIVER_EXPORTED for system broadcasts on API 33+
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU 
                ? ContextCompat.RECEIVER_EXPORTED 
                : 0;
        ContextCompat.registerReceiver(this, nfcStateReceiver, filter, flags);
    }

    private void unregisterNfcStateReceiver() {
        if (nfcStateReceiver != null) {
            unregisterReceiver(nfcStateReceiver);
            nfcStateReceiver = null;
        }
    }

    private void updateMethodControls() {
        boolean isNfc = METHOD_NFC.equals(selectedMethod);
        if (!isNfc && !hasAllPermissions()) {
            btnEnableNfc.setVisibility(View.GONE);
            btnBleUnlock.setVisibility(View.GONE);
            btnGrantPermissions.setVisibility(View.VISIBLE);
            return;
        }

        btnGrantPermissions.setVisibility(View.GONE);
        if (isNfc) {
            btnBleUnlock.setVisibility(View.GONE);
            boolean showEnable = getNfcManager().isNfcSupported() && !getNfcManager().isNfcEnabled();
            btnEnableNfc.setVisibility(showEnable ? View.VISIBLE : View.GONE);
        } else {
            btnEnableNfc.setVisibility(View.GONE);
            btnBleUnlock.setVisibility(View.VISIBLE);
            if (!getBleManager().isProcessing()) {
                btnBleUnlock.setEnabled(true);
            }
        }
    }

    private void updateStatusDisplay() {
        // Keep an active unlock result (success/error) or confirmed in-flight attempt
        // visible when switching tabs or receiving adapter updates; only refresh
        // tab-specific buttons. Use hasActiveUnlock() instead of isProcessing() so an
        // unconfirmed NFC tag still being probed does not block a manual tab switch
        // from updating the icon and status text.
        if ((currentTransientStatus != TRANSIENT_NONE && restoreRunnable != null)
                || isBusy || getNfcManager().hasActiveUnlock() || getBleManager().isProcessing()) {
            updateMethodControls();
            return;
        }

        int primaryColor = ContextCompat.getColor(this, R.color.primary);
        animateOrbColor(ContextCompat.getColor(this, R.color.primary_container));

        updateMethodControls();

        boolean isNfc = METHOD_NFC.equals(selectedMethod);
        if (!isNfc && !hasAllPermissions()) {
            setStatusIcon(R.drawable.ic_warning, primaryColor);
            tvStatusTitle.setText(R.string.permission_required);
            tvStatusDetail.setText(R.string.permission_denied_detail);
            statusIconContainer.setAlpha(0.7f);
            stopBreathingAnimation();
            statusPulseView.setMode(StatusPulseView.Mode.IDLE);
            return;
        }

        boolean isReady = false;

        if (isNfc) {
            setStatusIcon(R.drawable.ic_nfc, primaryColor);

            if (!getNfcManager().isNfcSupported()) {
                tvStatusTitle.setText(R.string.nfc_not_supported);
                tvStatusDetail.setText("");
                statusIconContainer.setAlpha(0.5f);
            } else {
                if (!getNfcManager().isNfcEnabled()) {
                    tvStatusTitle.setText(R.string.nfc_disabled);
                    tvStatusDetail.setText(R.string.enable_nfc_prompt);
                    statusIconContainer.setAlpha(0.7f);
                } else {
                    tvStatusTitle.setText(R.string.nfc_ready);
                    tvStatusDetail.setText(R.string.main_nfc_hint);
                    statusIconContainer.setAlpha(1.0f);
                    isReady = true;
                }
            }
        } else {
            setStatusIcon(R.drawable.ic_bluetooth, primaryColor);

            if (!getBleManager().isBleSupported()) {
                tvStatusTitle.setText(R.string.ble_not_supported);
                tvStatusDetail.setText("");
                statusIconContainer.setAlpha(0.5f);
            } else {
                if (!getBleManager().isBleEnabled()) {
                    tvStatusTitle.setText(R.string.ble_disabled);
                    tvStatusDetail.setText(R.string.enable_ble_prompt);
                    statusIconContainer.setAlpha(0.7f);
                } else {
                    tvStatusTitle.setText(R.string.ble_ready);
                    tvStatusDetail.setText(R.string.main_ble_hint);
                    statusIconContainer.setAlpha(1.0f);
                    isReady = true;
                }
            }
        }

        if (isReady) {
            boolean activationPending = cache.requiresDigitalCredentialActivation();
            if (activationPending) {
                stopBreathingAnimation();
                statusPulseView.setMode(StatusPulseView.Mode.IDLE);
                if (isNfc) {
                    tvStatusTitle.setText(R.string.activation_pending);
                    tvStatusDetail.setText(R.string.activation_pending_nfc_hint);
                } else {
                    tvStatusTitle.setText(R.string.activation_pending);
                    tvStatusDetail.setText(R.string.activation_pending_ble_hint);
                    btnBleUnlock.setEnabled(true);
                }
            } else {
                if (!isNfc) {
                    btnBleUnlock.setEnabled(true);
                }
                statusPulseView.setAccentColor(primaryColor);
                statusPulseView.setMode(isNfc
                        ? StatusPulseView.Mode.NFC_READY
                        : StatusPulseView.Mode.BLE_READY);
                startBreathingAnimation();
            }
        } else {
            stopBreathingAnimation();
            statusPulseView.setMode(StatusPulseView.Mode.IDLE);
        }

        updateDetailInfo();
    }

    private void updateDetailInfo() {
        // Keep an active error reason visible if a background or manual credential
        // refresh completes while the error state is showing; the updated details
        // will appear when the status restores.
        if (currentTransientStatus == TRANSIENT_ERROR && restoreRunnable != null) {
            return;
        }
        StringBuilder detail = new StringBuilder();
        String phone = cache.getPhone();
        if (phone != null && phone.length() >= 5) {
            detail.append(getString(R.string.detail_phone, phone.substring(0, 3) + "*****" + phone.substring(phone.length() - 2)));
        } else if (phone != null) {
            detail.append(getString(R.string.detail_phone, phone));
        }

        if (cache.hasDoorLock()) {
            if (detail.length() > 0) detail.append("\n");
            if (cache.requiresDigitalCredentialActivation()) {
                detail.append(getString(R.string.activation_pending_detail));
            } else {
                detail.append(getString(R.string.detail_lock, cache.getBuildingName()));
                detail.append("\n");
                detail.append(getString(R.string.detail_battery, (int) cache.getBatteryLevel()));
            }
        }

        if (detail.length() > 0) {
            tvStatusDetail.setText(detail.toString());
        }
    }

    private void showCredentialInfoDialog() {
        if (credentialInfoShowing || isFinishing() || isDestroyed()) return;
        int credentialId = cache.getCredentialId();
        String credential = cache.getCredentialHex();

        if (credential.isEmpty() && credentialId == 0) {
            showToast(R.string.err_credential_unavailable, Toast.LENGTH_SHORT);
            return;
        }

        String message = getString(R.string.credential_info_content, credentialId,
                credential.isEmpty() ? getString(R.string.activation_pending_detail) : credential);

        credentialInfoShowing = true;
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle(R.string.credential_info_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener(d -> credentialInfoShowing = false);
        if (!credential.isEmpty()) {
            builder.setNeutralButton(R.string.btn_copy, (dialog, which) -> copyCredential(credential));
        }
        builder.show();
    }

    private void copyCredential(String credential) {
        if (credential == null || credential.isEmpty()) {
            showToast(R.string.err_credential_unavailable, Toast.LENGTH_SHORT);
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        ClipData clip = ClipData.newPlainText("credential", credential);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        showToast(R.string.copied, Toast.LENGTH_SHORT);
    }

    private void setStatusIcon(int resId, int tintColor) {
        if (currentIconResId == resId) {
            ivStatusIcon.setColorFilter(tintColor);
            return;
        }
        boolean isInitial = currentIconResId == 0;
        currentIconResId = resId;
        ivStatusIcon.animate().cancel();
        if (isInitial || !isAnimatorsEnabled()) {
            ivStatusIcon.setImageResource(resId);
            ivStatusIcon.setColorFilter(tintColor);
            ivStatusIcon.setAlpha(1.0f);
            ivStatusIcon.setScaleX(1.0f);
            ivStatusIcon.setScaleY(1.0f);
            return;
        }
        ivStatusIcon.animate()
                .alpha(0f)
                .scaleX(0.78f)
                .scaleY(0.78f)
                .setDuration(110)
                .withEndAction(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    ivStatusIcon.setImageResource(resId);
                    ivStatusIcon.setColorFilter(tintColor);
                    ivStatusIcon.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(170)
                            .setInterpolator(new OvershootInterpolator(1.2f))
                            .start();
                })
                .start();
    }

    private void animateOrbColor(int targetColor) {
        if (orbColorAnimator != null) {
            orbColorAnimator.cancel();
            orbColorAnimator = null;
        }
        android.graphics.drawable.LayerDrawable layerBg =
                (android.graphics.drawable.LayerDrawable) statusIconContainer.getBackground().mutate();
        GradientDrawable bg = (GradientDrawable) layerBg.getDrawable(0);

        if (currentOrbColor == targetColor || !isAnimatorsEnabled()) {
            currentOrbColor = targetColor;
            bg.setColor(targetColor);
            return;
        }

        orbColorAnimator = ValueAnimator.ofArgb(currentOrbColor, targetColor);
        orbColorAnimator.setDuration(240);
        orbColorAnimator.setInterpolator(new DecelerateInterpolator());
        orbColorAnimator.addUpdateListener(anim -> {
            currentOrbColor = (int) anim.getAnimatedValue();
            bg.setColor(currentOrbColor);
        });
        orbColorAnimator.start();
    }

    private void resetStatusHeroForAttempt(boolean isNfc) {
        int primaryColor = ContextCompat.getColor(this, R.color.primary);
        animateOrbColor(ContextCompat.getColor(this, R.color.primary_container));
        setStatusIcon(isNfc ? R.drawable.ic_nfc : R.drawable.ic_bluetooth, primaryColor);
        statusIconContainer.setAlpha(1.0f);
        updateDetailInfo();
        startConnectingAnimation();
    }

    private void startConnectingAnimation() {
        stopBreathingAnimation();
        if (statusPulseView != null) {
            statusPulseView.setAccentColor(ContextCompat.getColor(this, R.color.primary));
            statusPulseView.setMode(StatusPulseView.Mode.CONNECTING);
        }
    }

    private void startBreathingAnimation() {
        stopBreathingAnimation();
        if (!isAnimatorsEnabled()) {
            return;
        }
        ObjectAnimator scaleX = ObjectAnimator.ofFloat(statusIconContainer, "scaleX", 1.0f, 1.035f);
        ObjectAnimator scaleY = ObjectAnimator.ofFloat(statusIconContainer, "scaleY", 1.0f, 1.035f);
        scaleX.setRepeatCount(ValueAnimator.INFINITE);
        scaleX.setRepeatMode(ValueAnimator.REVERSE);
        scaleY.setRepeatCount(ValueAnimator.INFINITE);
        scaleY.setRepeatMode(ValueAnimator.REVERSE);
        scaleX.setDuration(1800);
        scaleY.setDuration(1800);
        iconAnimator = new AnimatorSet();
        iconAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        iconAnimator.playTogether(scaleX, scaleY);
        iconAnimator.start();
    }

    private boolean isAnimatorsEnabled() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled();
    }

    private void stopBreathingAnimation() {
        if (iconAnimator != null && iconAnimator.isRunning()) {
            iconAnimator.cancel();
        }
        statusIconContainer.setScaleX(1.0f);
        statusIconContainer.setScaleY(1.0f);
    }

    private void startRefreshAnimation() {
        ObjectAnimator rotation = ObjectAnimator.ofFloat(btnRefresh, "rotation", 0f, 360f);
        rotation.setDuration(800);
        rotation.setInterpolator(new DecelerateInterpolator());
        rotation.start();
    }

    private void showSuccessState() {
        currentTransientStatus = TRANSIENT_SUCCESS;
        currentTransientMessage = null;
        int successColor = ContextCompat.getColor(this, R.color.success);
        setStatusIcon(R.drawable.ic_check_circle, successColor);
        tvStatusTitle.setText(R.string.door_opened);
        statusIconContainer.setAlpha(1.0f);
        stopBreathingAnimation();

        animateOrbColor(ContextCompat.getColor(this, R.color.success_container));
        statusPulseView.setAccentColor(successColor);
        statusPulseView.setMode(StatusPulseView.Mode.SUCCESS);

        statusIconContainer.setScaleX(0.84f);
        statusIconContainer.setScaleY(0.84f);
        statusIconContainer.animate()
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setDuration(420)
            .setInterpolator(new OvershootInterpolator(1.6f))
            .start();

        // Refresh the credential info (a previous error left its reason here), then
        // return to the ready display after a pause (the door auto-locks; with
        // auto-close enabled the app finishes sooner).
        updateDetailInfo();
        scheduleStatusRestore(STATUS_RESTORE_DELAY_MS);
    }

    private void showErrorState(String message) {
        cancelAutoClose(false);
        currentTransientStatus = TRANSIENT_ERROR;
        currentTransientMessage = message;
        int errorColor = ContextCompat.getColor(this, R.color.error);
        setStatusIcon(R.drawable.ic_warning, errorColor);
        tvStatusTitle.setText(R.string.unlock_failed);
        // The reason owns the info line while it matters, then the ready display
        // (and the credential info) comes back on its own.
        tvStatusDetail.setText(message);
        statusIconContainer.setAlpha(1.0f);
        stopBreathingAnimation();

        animateOrbColor(ContextCompat.getColor(this, R.color.error_container));
        statusPulseView.setAccentColor(errorColor);
        statusPulseView.setMode(StatusPulseView.Mode.ERROR);

        ObjectAnimator shake = ObjectAnimator.ofFloat(statusIconContainer, "translationX", 0, 14, -14, 9, -9, 4, -4, 0);
        shake.setDuration(480);
        shake.setInterpolator(new DecelerateInterpolator());
        shake.start();

        scheduleStatusRestore(ERROR_RESTORE_DELAY_MS);
    }

    /** Returns the status card to its ready display after a transient state. */
    private void scheduleStatusRestore(long delayMs) {
        if (restoreRunnable != null) {
            handler.removeCallbacks(restoreRunnable);
        }
        pendingStatusRestoreDelay = delayMs;
        statusRestoreDeadlineUptime = SystemClock.uptimeMillis() + delayMs;
        // Self-clearing: once it has fired, touches no longer postpone anything and a
        // later schedule starts clean.
        restoreRunnable = () -> {
            restoreRunnable = null;
            pendingStatusRestoreDelay = 0;
            statusRestoreDeadlineUptime = 0;
            currentTransientStatus = TRANSIENT_NONE;
            currentTransientMessage = null;
            updateStatusDisplay();
        };
        handler.postDelayed(restoreRunnable, delayMs);
    }

    private void cancelStatusRestore() {
        if (restoreRunnable != null) {
            handler.removeCallbacks(restoreRunnable);
            restoreRunnable = null;
        }
        pendingStatusRestoreDelay = 0;
        statusRestoreDeadlineUptime = 0;
        currentTransientStatus = TRANSIENT_NONE;
        currentTransientMessage = null;
    }

    private boolean scheduleAutoClose() {
        if (!prefs.getBoolean(SettingsActivity.KEY_AUTO_CLOSE, true)) return false;
        cancelAutoClose(false);
        autoCloseDeadlineUptime = SystemClock.uptimeMillis() + AUTO_CLOSE_DELAY_MS;
        autoCloseRunnable = this::closeApp;
        handler.postDelayed(autoCloseRunnable, AUTO_CLOSE_DELAY_MS);
        showToast(R.string.unlock_success_auto_close, Toast.LENGTH_LONG,
                (int) (AUTO_CLOSE_DELAY_MS / 1000));
        return true;
    }

    private void restoreAutoClose(Bundle savedInstanceState) {
        if (savedInstanceState == null
                || !prefs.getBoolean(SettingsActivity.KEY_AUTO_CLOSE, true)) return;

        long deadline = savedInstanceState.getLong(STATE_AUTO_CLOSE_DEADLINE, 0);
        if (deadline <= 0) return;

        showSuccessState();
        autoCloseDeadlineUptime = deadline;
        long remaining = deadline - SystemClock.uptimeMillis();
        if (remaining <= 0) {
            closeApp();
            return;
        }

        autoCloseRunnable = this::closeApp;
        handler.postDelayed(autoCloseRunnable, remaining);
        showToast(R.string.auto_close_countdown, Toast.LENGTH_LONG,
                (int) Math.ceil(remaining / 1000.0));
    }

    private void restoreTransientStatus(Bundle savedInstanceState) {
        if (savedInstanceState == null || autoCloseRunnable != null) return;
        int status = savedInstanceState.getInt(STATE_TRANSIENT_STATUS, TRANSIENT_NONE);
        if (status == TRANSIENT_NONE) return;
        long deadline = savedInstanceState.getLong(STATE_STATUS_RESTORE_DEADLINE, 0);
        long remaining = deadline - SystemClock.uptimeMillis();
        if (remaining <= 0) return;

        long fullDelay;
        if (status == TRANSIENT_SUCCESS) {
            showSuccessState();
            fullDelay = STATUS_RESTORE_DELAY_MS;
        } else if (status == TRANSIENT_ERROR) {
            String message = savedInstanceState.getString(STATE_TRANSIENT_MESSAGE, "");
            showErrorState(message);
            fullDelay = ERROR_RESTORE_DELAY_MS;
        } else {
            return;
        }
        scheduleStatusRestore(remaining);
        pendingStatusRestoreDelay = fullDelay;
    }

    private void restoreBusyState(Bundle savedInstanceState) {
        if (savedInstanceState == null) return;
        // An in-flight NFC attempt is shown by onResume via beginNfcUnlock().
        if (getBleManager().isProcessing()) {
            tvStatusTitle.setText(R.string.ble_connecting);
            btnBleUnlock.setEnabled(false);
            // Symmetry with attemptBleUnlock; a fresh instance normally has nothing pending.
            cancelStatusRestore();
            resetStatusHeroForAttempt(false);
        }
    }

    private void cancelAutoClose(boolean notify) {
        if (autoCloseRunnable != null) {
            handler.removeCallbacks(autoCloseRunnable);
        }
        autoCloseRunnable = null;
        autoCloseDeadlineUptime = 0;
        if (notify) {
            showToast(R.string.auto_close_cancelled, Toast.LENGTH_SHORT);
        }
    }

    private void showToast(int messageResId, int duration, Object... formatArgs) {
        if (activeToast != null) {
            activeToast.cancel();
        }
        activeToast = Toast.makeText(this, getString(messageResId, formatArgs), duration);
        activeToast.show();
    }

    private void showToast(CharSequence message, int duration) {
        if (activeToast != null) {
            activeToast.cancel();
        }
        activeToast = Toast.makeText(this, message, duration);
        activeToast.show();
    }

    private void closeApp() {
        autoCloseRunnable = null;
        autoCloseDeadlineUptime = 0;
        if (activeToast != null) {
            activeToast.cancel();
            activeToast = null;
        }
        Log.d(TAG, "Auto-closing app after successful unlock");
        finishAndRemoveTask();
        finishAffinity();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (autoCloseRunnable != null) {
            outState.putLong(STATE_AUTO_CLOSE_DEADLINE, autoCloseDeadlineUptime);
        }
        if (restoreRunnable != null && currentTransientStatus != TRANSIENT_NONE) {
            outState.putInt(STATE_TRANSIENT_STATUS, currentTransientStatus);
            outState.putLong(STATE_STATUS_RESTORE_DEADLINE, statusRestoreDeadlineUptime);
            if (currentTransientMessage != null) {
                outState.putString(STATE_TRANSIENT_MESSAGE, currentTransientMessage);
            }
        }
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (autoCloseRunnable != null) {
            cancelAutoClose(true);
        }
        // Active reading postpones the return-to-ready instead of flipping the card mid-look.
        if (restoreRunnable != null) {
            scheduleStatusRestore(pendingStatusRestoreDelay);
        }
    }

    private void attemptBleUnlock() {
        if (!hasAllPermissions()) {
            requestPermissions();
            return;
        }
        if (!getBleManager().isBleSupported()) {
            showToast(R.string.ble_not_supported, Toast.LENGTH_SHORT);
            return;
        }
        if (!getBleManager().isBleEnabled()) {
            showToast(R.string.ble_disabled, Toast.LENGTH_SHORT);
            return;
        }

        tvStatusTitle.setText(R.string.ble_connecting);
        btnBleUnlock.setEnabled(false);
        // Starting an attempt owns the status card, like the NFC path: a pending
        // return-to-ready must not flip it back to ready mid-connect.
        cancelStatusRestore();
        resetStatusHeroForAttempt(false);

        if (getBleManager().isProcessing()) return;

        getBleManager().unlock(bleCallback);
    }

    @Override
    protected void onResume() {
        super.onResume();
        isResumed = true;
        getNfcManager().attachReaderHost(this);
        if (cache.hasSessionFast()) {
            if (nfcTabRequested) {
                // A tag tapped on the settings screen: bring the NFC view forward before
                // arming the reader, so the view is right even if the tag has left the field.
                nfcTabRequested = false;
                if (!METHOD_NFC.equals(selectedMethod)) {
                    selectedMethod = METHOD_NFC;
                    updateTabSelection();
                }
            }
            getNfcManager().setCallback(nfcCallback);
            getBleManager().setCallback(bleCallback);
            consumePendingUnlockResult();
            registerNfcStateReceiver();
            if (getNfcManager().hasActiveUnlock()) {
                // An attempt already in flight (tag intent handled before resume, or a
                // rotation mid-unlock): make sure the NFC view and busy state show it.
                beginNfcUnlock();
            }
            enableNfcReaderModeIfIdle();
            if (autoCloseRunnable == null && restoreRunnable == null && !isBusy
                    && !getNfcManager().hasActiveUnlock() && !getBleManager().isProcessing()) {
                updateStatusDisplay();
            }
            maybeAutoRefreshCredential();
        }
    }

    /**
     * Silent background refresh when the stored credential has not been confirmed with
     * the server for a full staleness window. Rate limited and skipped while an unlock
     * is in progress; failures are logged only — the in-session refresh on the next tap
     * covers the rest.
     */
    private void maybeAutoRefreshCredential() {
        if (isBusy || getNfcManager().isProcessing() || getBleManager().isProcessing()) return;
        if (!cache.hasDoorLock() || !cache.hasOfflineCredential() || cache.getSessionSecret().isEmpty()) return;

        long now = System.currentTimeMillis();
        long lastAttempt = prefs.getLong(PREF_LAST_AUTO_REFRESH, 0L);
        if (!CredentialRefreshPolicy.shouldAutoRefresh(cache.getUpdatedAt(), lastAttempt, now)) return;

        prefs.edit().putLong(PREF_LAST_AUTO_REFRESH, now).apply();
        Log.d(TAG, "Credential is stale, refreshing silently");
        getCredentialApi().refreshCredentialAsync(new CredentialApi.SyncCallback() {
            @Override
            public void onSuccess(DoorLockInfo info) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    updateDetailInfo();
                    showToast(R.string.credential_refreshed_auto, Toast.LENGTH_SHORT);
                });
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "Silent credential refresh skipped: " + message);
            }
        });
    }

    private boolean hasAllPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                   ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        } else {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
    }

    @Override
    protected void onPause() {
        isResumed = false;
        super.onPause();
        unregisterNfcStateReceiver();
        getNfcManager().detachReaderHost(this);
        getNfcManager().disableReaderMode(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNfcIntent(intent);
    }

    private void handleNfcIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (NfcAdapter.ACTION_TAG_DISCOVERED.equals(action)
            || NfcAdapter.ACTION_TECH_DISCOVERED.equals(action)
            || NfcAdapter.ACTION_NDEF_DISCOVERED.equals(action)) {

            if (!intent.hasExtra(NfcAdapter.EXTRA_TAG)) return;

            // The manager reports an accepted tag through onUnlockStarted(), which
            // switches to the NFC view and shows the in-progress state. Don't enable
            // reader mode here; it resets the NFC controller and interrupts the NfcA
            // session from the intent tag. Reader mode will be re-enabled after
            // processing completes via setBusy(false). A newer tag event preempts the
            // in-flight attempt instead of being dropped.
            getNfcManager().handleIntent(intent, nfcCallback);
        }
    }

    /** Brings the NFC view forward (whatever tab is selected) and shows the in-progress state. */
    private void beginNfcUnlock() {
        nfcUnlockStartedInUi = true;
        if (!METHOD_NFC.equals(selectedMethod)) {
            selectedMethod = METHOD_NFC;
            updateTabSelection();
        }
        // A tag tap takes the screen over: drop an in-flight BLE attempt so its late
        // failure cannot replace the NFC outcome (the error state cancels auto-close).
        getBleManager().cancel();
        btnBleUnlock.setEnabled(true);
        // Cancel any pending auto-close or return-to-ready from a previous result so
        // the active unlock attempt owns the screen state consistently.
        cancelAutoClose(false);
        cancelStatusRestore();
        // After the tab switch: its listener refreshes the status text. The credential
        // info stays visible; only the title reports the attempt.
        tvStatusTitle.setText(R.string.unlocking);
        resetStatusHeroForAttempt(true);
        setBusy(true);
    }

    private void setBusy(boolean busy) {
        isBusy = busy;
        if (!busy) enableNfcReaderModeIfIdle();
    }

    /**
     * Reader mode is armed while this screen is resumed whatever tab is selected, so a
     * tag tap opens the door from the Bluetooth tab too. The platform dispatcher (the
     * unreliable channel) is then only needed when the app is not in the foreground.
     */
    private void enableNfcReaderModeIfIdle() {
        if (!isResumed || isBusy || getNfcManager().isProcessing()) return;
        enableNfcReaderMode();
    }

    private void enableNfcReaderMode() {
        if (!getNfcManager().isNfcSupported() || !getNfcManager().isNfcEnabled()) {
            return;
        }
        getNfcManager().enableReaderMode(this, nfcCallback);
    }

    private void refreshCredentials() {
        getCredentialApi().syncDoorLockInfo(new CredentialApi.SyncCallback() {
            @Override
            public void onSuccess(DoorLockInfo info) {
                runOnUiThread(() -> {
                    isRefreshing = false;
                    if (isFinishing() || isDestroyed()) return;
                    updateDetailInfo();
                });
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "Credential refresh failed: " + message);
                if (message == null || !message.contains("api_sign_error")) {
                    runOnUiThread(() -> {
                        isRefreshing = false;
                        if (isFinishing() || isDestroyed()) return;
                        showToast(message != null ? message : "Credential refresh failed", Toast.LENGTH_SHORT);
                    });
                    return;
                }

                Log.w(TAG, "Session secret rejected after retry, trying full re-login");
                String phone = cache.getPhone();
                String password = cache.getPassword();
                if (phone.isEmpty() || password.isEmpty()) {
                    Log.w(TAG, "No stored credentials for fallback re-login");
                    runOnUiThread(() -> {
                        isRefreshing = false;
                        promptReLogin();
                    });
                    return;
                }
                getAuthApi().autoReLogin(cache, new AuthApi.AuthCallback() {
                    @Override
                    public void onSuccess(com.midairlogn.seudoorunlock.model.LoginResponse response) {
                        Log.d(TAG, "Re-login succeeded, re-syncing credentials");
                        getCredentialApi().syncDoorLockInfo(new CredentialApi.SyncCallback() {
                            @Override
                            public void onSuccess(DoorLockInfo info) {
                                runOnUiThread(() -> {
                                    isRefreshing = false;
                                    if (isFinishing() || isDestroyed()) return;
                                    updateDetailInfo();
                                });
                            }
                            @Override
                            public void onError(String msg) {
                                Log.e(TAG, "Credential sync after re-login failed: " + msg);
                                runOnUiThread(() -> {
                                    isRefreshing = false;
                                    promptReLogin();
                                });
                            }
                        });
                    }

                    @Override
                    public void onCaptchaRequired() {
                        Log.w(TAG, "Captcha required during re-login fallback");
                        runOnUiThread(() -> {
                            isRefreshing = false;
                            promptReLogin();
                        });
                    }

                    @Override
                    public void onError(String msg) {
                        Log.e(TAG, "Fallback re-login failed: " + msg);
                        runOnUiThread(() -> {
                            isRefreshing = false;
                            promptReLogin();
                        });
                    }
                });
            }
        });
    }

    private void navigateToLogin() {
        Intent intent = new Intent(this, LoginActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(intent);
        finish();
    }

    private void promptReLogin() {
        if (isFinishing() || isDestroyed() || reloginPromptShowing) return;
        cancelAutoClose(false);
        reloginPromptShowing = true;
        if (currentTransientStatus != TRANSIENT_ERROR) {
            int errorColor = ContextCompat.getColor(this, R.color.error);
            setStatusIcon(R.drawable.ic_warning, errorColor);
            statusIconContainer.setAlpha(1.0f);
            stopBreathingAnimation();
            animateOrbColor(ContextCompat.getColor(this, R.color.error_container));
            statusPulseView.setAccentColor(errorColor);
            statusPulseView.setMode(StatusPulseView.Mode.ERROR);
        }
        tvStatusTitle.setText(R.string.session_expired_relogin_required);
        tvStatusDetail.setText(R.string.session_expired_relogin_detail);
        new AlertDialog.Builder(this)
            .setTitle(R.string.session_expired_relogin_required)
            .setMessage(R.string.session_expired_relogin_detail)
            .setPositiveButton(R.string.btn_login, (dialog, which) -> {
                cache.clear();
                navigateToLogin();
            })
            .setNegativeButton(R.string.btn_cancel, (dialog, which) -> reloginPromptShowing = false)
            .setOnCancelListener(dialog -> reloginPromptShowing = false)
            .show();
    }

    private void requestPermissions() {
        if (hasAllPermissions()) return;

        if (shouldShowRationale()) {
            showPermissionRationaleDialog();
        } else {
            permissionLauncher.launch(getRequiredPermissions());
        }
    }

    private String[] getRequiredPermissions() {
        java.util.List<String> perms = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.BLUETOOTH_SCAN);
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        return perms.toArray(new String[0]);
    }

    private boolean shouldShowRationale() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.BLUETOOTH_SCAN) ||
                   ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            return ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.ACCESS_FINE_LOCATION);
        }
    }

    private void showPermissionRationaleDialog() {
        if (permissionRationaleShowing || isFinishing() || isDestroyed()) return;
        permissionRationaleShowing = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.permission_rationale_title)
                .setMessage(R.string.permission_rationale_message)
                .setPositiveButton(R.string.grant_permissions, (dialog, which) -> 
                        permissionLauncher.launch(getRequiredPermissions()))
                .setNegativeButton(R.string.btn_cancel, null)
                .setOnDismissListener(d -> permissionRationaleShowing = false)
                .show();
    }

    private void showSettingsDialog() {
        if (permissionSettingsShowing || isFinishing() || isDestroyed()) return;
        permissionSettingsShowing = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.permission_required)
                .setMessage(R.string.permission_settings_message)
                .setPositiveButton(R.string.btn_go_to_settings, (dialog, which) -> {
                    Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                })
                .setNegativeButton(R.string.btn_cancel, null)
                .setOnDismissListener(d -> permissionSettingsShowing = false)
                .show();
    }

    @Override
    protected void onDestroy() {
        if (activeToast != null) {
            activeToast.cancel();
            activeToast = null;
        }
        super.onDestroy();
        if (restoreRunnable != null) {
            handler.removeCallbacks(restoreRunnable);
        }
        cancelAutoClose(false);
        stopBreathingAnimation();
        if (orbColorAnimator != null) {
            orbColorAnimator.cancel();
            orbColorAnimator = null;
        }
        if (ivStatusIcon != null) {
            ivStatusIcon.animate().cancel();
        }
        // Managers are app-scoped; only release them when the activity is
        // really finishing (logout/auto-close/back), not on config changes,
        // so in-flight unlocks survive rotation.
        if (isFinishing()) {
            pendingUnlockResult = null;
            if (nfcManager != null) nfcManager.onDestroy();
            if (bleManager != null) bleManager.onDestroy();
        } else {
            if (nfcManager != null && !nfcManager.isProcessing()) nfcManager.setCallback(null);
            if (bleManager != null && !bleManager.isProcessing()) bleManager.setCallback(null);
        }
    }
}
