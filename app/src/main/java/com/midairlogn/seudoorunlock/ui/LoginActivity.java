package com.midairlogn.seudoorunlock.ui;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.text.method.LinkMovementMethod;
import android.util.Log;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;

import com.google.android.material.button.MaterialButton;
import com.midairlogn.seudoorunlock.BuildConfig;
import com.midairlogn.seudoorunlock.R;
import com.midairlogn.seudoorunlock.SettingsActivity;
import com.midairlogn.seudoorunlock.alipay.AlipayAuth;
import com.midairlogn.seudoorunlock.api.AuthApi;
import com.midairlogn.seudoorunlock.api.CredentialApi;
import com.midairlogn.seudoorunlock.model.LoginResponse;
import com.midairlogn.seudoorunlock.storage.CredentialCache;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class LoginActivity extends AppCompatActivity {

    private static final String TAG = "ZL_Login";

    private MaterialButton btnAlipay;
    private MaterialButton btnPhoneLogin;
    private ImageButton btnSettings;
    private ProgressBar progressBar;

    private AuthApi authApi;
    private CredentialCache cache;
    private final ExecutorService oauthExecutor = Executors.newSingleThreadExecutor();
    private final ClickDebounce settingsDebounce = new ClickDebounce();
    private final ClickDebounce alipayDebounce = new ClickDebounce();
    private final ClickDebounce phoneLoginDebounce = new ClickDebounce();
    private boolean openidDialogShowing = false;

    private AuthApi getAuthApi() {
        if (authApi == null) {
            authApi = new AuthApi(cache);
        }
        return authApi;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_login);

        cache = CredentialCache.getInstance(this);

        initViews();
        setupListeners();
        setupVersionInfo();
    }

    private void initViews() {
        btnAlipay = findViewById(R.id.btnAlipay);
        btnPhoneLogin = findViewById(R.id.btnPhoneLogin);
        btnSettings = findViewById(R.id.btnSettings);
        progressBar = findViewById(R.id.progressBar);
    }

    private void setupListeners() {
        btnAlipay.setOnClickListener(v -> {
            if (!alipayDebounce.allow() || !btnAlipay.isEnabled()) return;
            startAlipayLogin();
        });
        btnPhoneLogin.setOnClickListener(v -> {
            if (!phoneLoginDebounce.allow()) return;
            showPhoneLoginSheet();
        });
        btnSettings.setOnClickListener(v -> {
            if (!settingsDebounce.allow()) return;
            Intent intent = new Intent(this, SettingsActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        });
    }

    private void startAlipayLogin() {
        // The executor task blocks on a binder call to the Alipay app for as
        // long as the user takes to complete authorization, and shutdownNow()
        // cannot interrupt it. Capture only app-scoped objects here so the
        // parked task never pins a (possibly rotated-away) Activity; all
        // activity work is dispatched to the main thread only after the
        // call returns.
        final Context appContext = getApplicationContext();
        final AuthApi api = getAuthApi();
        final Handler mainHandler = new Handler(Looper.getMainLooper());

        Toast.makeText(this, R.string.alipay_loading, Toast.LENGTH_SHORT).show();
        setLoading(true);

        oauthExecutor.execute(() -> {
            try {
                String authInfo = api.fetchAlipayAuthInfo();
                Log.d(TAG, "Got auth_info, launching Alipay...");

                String authCode = AlipayAuth.authorize(appContext, authInfo);
                Log.d(TAG, "Got auth_code from Alipay");

                mainHandler.post(() -> onAlipayAuthCode(api, appContext, authCode));
            } catch (AlipayAuth.AlipayAuthException e) {
                Log.e(TAG, "Alipay auth failed", e);
                mainHandler.post(() -> onAlipayFailed(appContext, e.getMessage()));
            } catch (Exception e) {
                Log.e(TAG, "Alipay login failed", e);
                mainHandler.post(() -> onAlipayFailed(appContext, "Alipay login error: " + e.getMessage()));
            }
        });
    }

    private void onAlipayAuthCode(AuthApi api, Context appContext, String authCode) {
        if (isFinishing() || isDestroyed()) return;
        Toast.makeText(appContext, "Completing login...", Toast.LENGTH_SHORT).show();

        api.oauthLogin(authCode, new AuthApi.AlipayCallback() {
            @Override
            public void onSuccess(LoginResponse response) {
                if (isFinishing() || isDestroyed()) return;
                setLoading(false);
                Toast.makeText(appContext, "Login successful", Toast.LENGTH_SHORT).show();
                syncDoorLockAndNavigate();
            }

            @Override
            public void onError(String message) {
                if (isFinishing() || isDestroyed()) return;
                setLoading(false);
                Toast.makeText(appContext, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    private void onAlipayFailed(Context appContext, String message) {
        setLoading(false);
        if (message != null && message.contains("error_invalid_openid")) {
            // The door server could not match the authorized account to a user. This is
            // an account-linking state on the server side and is never resolved here
            // automatically; phone login works regardless.
            showOpenidUnmatchedDialog(message);
            return;
        }
        Toast.makeText(appContext, message, Toast.LENGTH_LONG).show();
    }

    private void showOpenidUnmatchedDialog(String message) {
        if (isFinishing() || isDestroyed() || openidDialogShowing) return;
        openidDialogShowing = true;
        new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.alipay_openid_unmatched_title)
            .setMessage(getString(R.string.alipay_openid_unmatched_message, message))
            .setPositiveButton(R.string.btn_phone_password_login, (dialog, which) -> showPhoneLoginSheet())
            .setNegativeButton(R.string.btn_cancel, null)
            .setOnDismissListener(d -> openidDialogShowing = false)
            .show();
    }

    private void showPhoneLoginSheet() {
        if (isFinishing() || isDestroyed()) return;
        if (getSupportFragmentManager().findFragmentByTag("phone_login") != null) return;
        PhoneLoginBottomSheet sheet = new PhoneLoginBottomSheet();
        sheet.show(getSupportFragmentManager(), "phone_login");
    }

    void syncDoorLockAndNavigate() {
        CredentialApi credentialApi = new CredentialApi(cache);
        credentialApi.syncDoorLockInfo(new CredentialApi.SyncCallback() {
            @Override
            public void onSuccess(com.midairlogn.seudoorunlock.model.DoorLockInfo info) {
                navigateToMain();
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "Door lock sync failed: " + message);
                navigateToMain();
            }
        });
    }

    private void navigateToMain() {
        if (isFinishing() || isDestroyed()) return;
        Log.d(TAG, "navigateToMain called");
        Intent intent = new Intent(this, com.midairlogn.seudoorunlock.ui.MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(intent);
        finish();
        Log.d(TAG, "navigateToMain completed");
    }

    private void setupVersionInfo() {
        TextView tvVersion = findViewById(R.id.tvVersion);
        tvVersion.setMovementMethod(LinkMovementMethod.getInstance());
        String versionName = "0.0.0";
        try {
            versionName = BuildConfig.VERSION_NAME;
        } catch (Exception e) {
            // Use default
        }
        String infoText = "Version: v" + versionName + " | Author: <a href=\"https://github.com/midairlogn\">Midairlogn</a><br>" +
                "<a href=\"https://github.com/midairlogn/ML-SEU-Door_unlock\">ML-SEU-Door_unlock</a> \u00A9 2026-2027<br>GPLv3 LICENSE";
        tvVersion.setText(Html.fromHtml(infoText, Html.FROM_HTML_MODE_LEGACY));
    }

    private void setLoading(boolean loading) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            progressBar.setVisibility(loading ? View.VISIBLE : View.GONE);
            btnAlipay.setEnabled(!loading);
            btnPhoneLogin.setEnabled(!loading);
        });
    }

    @Override
    protected void onDestroy() {
        oauthExecutor.shutdownNow();
        super.onDestroy();
    }
}
