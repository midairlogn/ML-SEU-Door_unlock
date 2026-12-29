package com.midairlogn.seudoorunlock.api;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.midairlogn.seudoorunlock.AppExecutors;
import com.midairlogn.seudoorunlock.model.LoginResponse;
import com.midairlogn.seudoorunlock.storage.CredentialCache;

import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.ExecutorService;

import okhttp3.HttpUrl;

public class AuthApi {

    private static final String TAG = "ZL_AuthApi";

    /**
     * Official 住理生活 client version reported to the auth server in the OAuth login flow
     * (base64_systemInfo.appVersion / app_version query param). Verified against official
     * app v3.12.11 (versionCode 664) — update when the server enforces a newer minimum.
     */
    private static final String OFFICIAL_APP_VERSION = "3.12.11";

    public interface AuthCallback {
        void onSuccess(LoginResponse response);
        void onCaptchaRequired();
        void onError(String message);
    }

    public interface SimpleCallback {
        void onSuccess(String data);
        void onError(String message);
    }

    public interface AlipayCallback {
        void onSuccess(LoginResponse response);
        void onError(String message);
    }

    private final ApiClient api;
    private final CredentialCache cache;
    private final ExecutorService executor;
    private final Handler mainHandler;

    public AuthApi(CredentialCache cache) {
        this.api = ApiClient.getInstance();
        this.cache = cache;
        this.executor = AppExecutors.getInstance();
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    /** Thrown by loginSync when the server demands a captcha instead of logging in. */
    public static class CaptchaRequiredException extends Exception {
        public CaptchaRequiredException() { super("Captcha required"); }
    }

    /** Wraps non-network login failures so the async wrapper reports them verbatim. */
    private static class LoginFailureException extends RuntimeException {
        LoginFailureException(String message) { super(message); }
    }

    public void login(String phone, String pwd, String captcha, AuthCallback callback) {
        executor.execute(() -> {
            try {
                LoginResponse loginResponse = loginSync(phone, pwd, captcha);
                Log.d(TAG, "Session saved, navigating to main");
                mainHandler.post(() -> callback.onSuccess(loginResponse));
            } catch (CaptchaRequiredException e) {
                Log.d(TAG, "Captcha required");
                mainHandler.post(callback::onCaptchaRequired);
            } catch (LoginFailureException e) {
                mainHandler.post(() -> callback.onError(e.getMessage()));
            } catch (IOException e) {
                Log.e(TAG, "Login network error", e);
                mainHandler.post(() -> callback.onError("Network error: " + e.getMessage()));
            } catch (Exception e) {
                Log.e(TAG, "Login error", e);
                mainHandler.post(() -> callback.onError("Error: " + e.getMessage()));
            }
        });
    }

    /**
     * Runs a full login on the calling thread and persists the fresh session
     * (including the rotated session_secret). Used for silent session recovery
     * when the cached secret is rejected with api_sign_error.
     */
    public LoginResponse loginSync(String phone, String pwd, String captcha) throws Exception {
        HttpUrl httpUrl = HttpUrl.parse(api.getAuthBaseUrl() + "/webapi/users/login");
        if (httpUrl == null) {
            throw new LoginFailureException("Invalid Auth URL");
        }
        HttpUrl.Builder urlBuilder = httpUrl.newBuilder()
            .addQueryParameter("phone", phone)
            .addQueryParameter("pwd", pwd);

        if (captcha != null && !captcha.isEmpty()) {
            urlBuilder.addQueryParameter("code", captcha);
        }

        String responseJson = api.executeAuthRequest(urlBuilder);
        Log.d(TAG, "Login response length: " + responseJson.length());

        if (ApiClient.isCaptchaRequired(responseJson)) {
            throw new CaptchaRequiredException();
        }

        String dataStr;
        try {
            dataStr = ApiClient.extractDataField(responseJson);
        } catch (Exception e) {
            Log.e(TAG, "Failed to extract data field from response", e);
            throw new LoginFailureException("Server response error: " + e.getMessage());
        }

        LoginResponse loginResponse;
        try {
            loginResponse = LoginResponse.fromJson(dataStr);
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse login response from data", e);
            throw new LoginFailureException("Failed to parse server response: " + e.getMessage());
        }

        if (loginResponse.userInfo == null || loginResponse.userInfo.id.isEmpty()) {
            Log.e(TAG, "Login response missing user info");
            throw new LoginFailureException("Server did not return user info");
        }

        if (loginResponse.serverInfo == null || loginResponse.serverInfo.serverAddr.isEmpty()) {
            Log.e(TAG, "Login response missing server info");
            throw new LoginFailureException("Server did not return server info");
        }

        cache.saveSession(
            phone, pwd,
            loginResponse.userInfo.id,
            loginResponse.userInfo.identityCode,
            loginResponse.platformToken,
            loginResponse.serverInfo.sessionSecret,
            loginResponse.serverInfo.serverAddr,
            loginResponse.serverInfo.projectId,
            loginResponse.serverInfo.appId
        );
        return loginResponse;
    }

    public void login(String phone, String pwd, AuthCallback callback) {
        login(phone, pwd, null, callback);
    }

    public void getLoginCaptcha(String phone, SimpleCallback callback) {
        executor.execute(() -> {
            try {
                String svgCode = fetchLoginCaptchaSvg(phone);
                mainHandler.post(() -> callback.onSuccess(svgCode));
            } catch (Exception e) {
                Log.e(TAG, "Captcha error", e);
                mainHandler.post(() -> callback.onError("Failed to get captcha: " + e.getMessage()));
            }
        });
    }

    private String fetchLoginCaptchaSvg(String phone) throws Exception {
        int maxAttempts = 2;
        long retryDelayMs = 200;
        Exception lastError = null;

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                return fetchLoginCaptchaSvgOnce(phone);
            } catch (Exception e) {
                lastError = e;
                if (attempt + 1 < maxAttempts) {
                    try { Thread.sleep(retryDelayMs); } catch (InterruptedException ignored) {}
                }
            }
        }
        throw lastError != null ? lastError : new Exception("验证码获取失败");
    }

    private String fetchLoginCaptchaSvgOnce(String phone) throws Exception {
        HttpUrl httpUrl = HttpUrl.parse(api.getAuthBaseUrl() + "/webapi/users/get_login_code");
        if (httpUrl == null) throw new Exception("Invalid Auth URL");
        HttpUrl.Builder urlBuilder = httpUrl
            .newBuilder()
            .addQueryParameter("phone", phone);

        String responseJson = api.executeAuthRequest(urlBuilder);
        String dataStr = ApiClient.extractDataField(responseJson);

        JSONObject data = new JSONObject(dataStr);
        String codeImg = data.optString("codeImg", "");
        if (codeImg.isEmpty()) {
            throw new Exception("验证码获取失败");
        }

        int svgStart = codeImg.indexOf("<svg");
        if (svgStart < 0) throw new Exception("验证码获取失败");
        int svgEnd = codeImg.toLowerCase(java.util.Locale.ROOT).lastIndexOf("</svg>");
        if (svgEnd <= svgStart) throw new Exception("验证码获取失败");
        return codeImg.substring(svgStart, svgEnd + 6);
    }

    public void autoReLogin(CredentialCache cache, AuthCallback callback) {
        String phone = cache.getPhone();
        String password = cache.getPassword();
        if (phone.isEmpty() || password.isEmpty()) {
            mainHandler.post(() -> callback.onError("No stored credentials"));
            return;
        }
        login(phone, password, callback);
    }

    public String fetchAlipayAuthInfo() throws Exception {
        HttpUrl httpUrl = HttpUrl.parse(api.getAuthBaseUrl() + "/webapi/oauth/alipay/auth_info");
        if (httpUrl == null) throw new Exception("Invalid Auth URL");
        HttpUrl.Builder urlBuilder = httpUrl
            .newBuilder();

        String responseJson = api.executeAuthRequest(urlBuilder);

        // Parse raw response manually (like reference app's authGetRaw)
        org.json.JSONObject outer = new org.json.JSONObject(responseJson);
        if (!ApiClient.isSuccess(outer)) {
            String msg = ApiClient.extractServerMessage(outer);
            throw new Exception(msg != null ? msg : "Failed to fetch Alipay auth_info");
        }

        String dataRaw = outer.optString("data", "");
        if (dataRaw.isEmpty()) {
            throw new Exception("Server returned empty auth_info data");
        }

        // data is base64-encoded, decode it
        String decoded = ApiClient.base64Decode(dataRaw).trim();
        if (decoded.isEmpty()) {
            throw new Exception("Failed to decode auth_info");
        }

        // decoded is a JSON string literal (with quotes), strip them
        String authInfo = unquoteJsonString(decoded);
        if (authInfo.isEmpty()) {
            throw new Exception("Server returned empty auth_info");
        }
        return authInfo;
    }

    private static String unquoteJsonString(String value) {
        String trimmed = value.trim();
        if (!trimmed.startsWith("\"")) return trimmed;
        try {
            org.json.JSONArray arr = new org.json.JSONArray("[" + trimmed + "]");
            return arr.getString(0);
        } catch (Exception e) {
            return trimmed.replaceAll("^\"|\"$", "");
        }
    }

    public void oauthLogin(String authCode, AlipayCallback callback) {
        executor.execute(() -> {
            try {
                String systemInfoJson = new org.json.JSONObject()
                    .put("appVersion", OFFICIAL_APP_VERSION)
                    .put("systemType", "Android")
                    .put("deviceToken", "")
                    .toString();

                String authInfoJson = new org.json.JSONObject()
                    .put("auth_code", authCode)
                    .put("oauth_type", "alipay_app")
                    .put("sign_type", "RSA")
                    .toString();

                String b64Sys = ApiClient.base64UrlEncode(systemInfoJson);
                String b64Auth = ApiClient.base64UrlEncode(authInfoJson);

                HttpUrl httpUrl = HttpUrl.parse(api.getAuthBaseUrl() + "/webapi/oauth/login");
                if (httpUrl == null) { mainHandler.post(() -> callback.onError("Invalid Auth URL")); return; }
                HttpUrl.Builder urlBuilder = httpUrl
                    .newBuilder()
                    .addQueryParameter("base64_systemInfo", b64Sys)
                    .addQueryParameter("base64_authInfo", b64Auth)
                    .addQueryParameter("app_version", OFFICIAL_APP_VERSION);

                String responseJson = api.executeAuthRequest(urlBuilder);
                Log.d(TAG, "OAuth login response length: " + responseJson.length());

                if (ApiClient.isCaptchaRequired(responseJson)) {
                    mainHandler.post(() -> callback.onError("Captcha required for OAuth login"));
                    return;
                }

                String dataStr;
                try {
                    dataStr = ApiClient.extractDataField(responseJson);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to extract data from OAuth response", e);
                    mainHandler.post(() -> callback.onError("Server response error: " + e.getMessage()));
                    return;
                }

                LoginResponse loginResponse;
                try {
                    loginResponse = LoginResponse.fromJson(dataStr);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to parse OAuth login response", e);
                    mainHandler.post(() -> callback.onError("Failed to parse server response: " + e.getMessage()));
                    return;
                }

                if (loginResponse.userInfo == null || loginResponse.userInfo.id.isEmpty()) {
                    mainHandler.post(() -> callback.onError("Server did not return user info"));
                    return;
                }

                if (loginResponse.serverInfo == null || loginResponse.serverInfo.serverAddr.isEmpty()) {
                    mainHandler.post(() -> callback.onError("Server did not return server info"));
                    return;
                }

                String phone = loginResponse.userInfo.phone != null ? loginResponse.userInfo.phone : "";

                // OAuth does not provide a password. Preserve it only when the
                // OAuth account matches the cached phone number.
                String cachedPhone = cache.getPhone();
                String cachedPassword = cache.getPassword();
                String savedPassword = !phone.isEmpty() && phone.equals(cachedPhone) ? cachedPassword : "";
                cache.saveSession(
                    phone, savedPassword,
                    loginResponse.userInfo.id,
                    loginResponse.userInfo.identityCode,
                    loginResponse.platformToken,
                    loginResponse.serverInfo.sessionSecret,
                    loginResponse.serverInfo.serverAddr,
                    loginResponse.serverInfo.projectId,
                    loginResponse.serverInfo.appId
                );

                Log.d(TAG, "OAuth session saved");
                mainHandler.post(() -> callback.onSuccess(loginResponse));

            } catch (Exception e) {
                Log.e(TAG, "OAuth login error", e);
                mainHandler.post(() -> callback.onError("Error: " + e.getMessage()));
            }
        });
    }
}
