package org.telegram.ui.eve.media;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.google.firebase.FirebaseApp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import org.json.JSONObject;
import org.telegram.ui.eve.auth.EveBackendClient;

import java.io.File;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinates cloud pack catalogue browsing, offline manifest download + SHA-256 verification,
 * preview caching, and admin emoji/sticker pack management against the Cloudflare Worker API.
 * Works completely independently of Telegram MTProto login.
 */
public final class EvePackRepository {

    public interface Callback<T> {
        void onSuccess(T data);
        void onError(String message, int httpStatus, String serverCode);
    }

    public interface InstallProgressCallback {
        void onProgress(int completed, int total, EvePackModels.PackItem item);
        void onCompleted(EvePackModels.InstalledPackRecord record);
        void onError(String message, int httpStatus, String serverCode);
    }

    private static volatile EvePackRepository instance;

    private final EveBackendClient client;
    // R9/R10/R22: Bounded pool (3 daemon threads, max 32 queued tasks) caps thread/heap pressure on 3-4 GB devices.
    private final AtomicInteger packThreadSeq = new AtomicInteger(1);
    private final java.util.concurrent.atomic.AtomicLong rejectedTaskCount = new java.util.concurrent.atomic.AtomicLong(0L);
    private final ExecutorService executor = createBoundedExecutor();

    private ExecutorService createBoundedExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                3, 3, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(32),
                r -> {
                    Thread t = new Thread(r, "eve-pack-io-" + packThreadSeq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    // R22: Never spill rejected pack IO onto Utilities.globalQueue or run inline on caller/UI threads.
                    rejectedTaskCount.incrementAndGet();
                    throw new java.util.concurrent.RejectedExecutionException(
                            "eve-pack-io executor saturated (active=" + ex.getActiveCount()
                                    + ", queued=" + ex.getQueue().size() + ")");
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public static EvePackRepository getInstance() {
        EvePackRepository current = instance;
        if (current == null) {
            synchronized (EvePackRepository.class) {
                current = instance;
                if (current == null) {
                    current = new EvePackRepository(new EveBackendClient());
                    instance = current;
                }
            }
        }
        return current;
    }

    public EvePackRepository(EveBackendClient client) {
        this.client = client != null ? client : new EveBackendClient();
    }

    public void loadPackDetailAsync(String packId, Callback<EvePackModels.PackSummary> callback) {
        withOptionalToken(token -> {
            try {
                JSONObject root = client.getOptionalJsonRoot("/api/emoji/packs/" + encode(packId), token);
                postSuccess(callback, EvePackModels.PackSummary.fromJson(root.optJSONObject("data")));
            } catch (EveBackendClient.BackendException e) {
                String msg = e.httpStatus == 404
                        ? "Pack API unavailable on Worker (HTTP 404). Deploy latest EVE Worker and migration 0032."
                        : e.getMessage();
                postError(callback, msg, e.httpStatus, e.serverCode);
            } catch (Throwable t) {
                postError(callback, t.getMessage(), 0, "");
            }
        });
    }

    public void installOrUpdatePackAsync(Context context, String packId, InstallProgressCallback callback) {
        withOptionalToken(token -> {
            try {
                JSONObject root = client.getOptionalJsonRoot("/api/emoji/packs/" + encode(packId) + "/manifest", token);
                EvePackModels.PackManifest manifest = EvePackModels.PackManifest.fromJson(root.optJSONObject("data"));
                if (manifest.packId.isEmpty() || manifest.items.isEmpty()) {
                    mainHandler.post(() -> callback.onError("Pack has no downloadable items yet.", 404, "EMPTY_PACK"));
                    return;
                }
                EvePackCacheManager cache = EvePackCacheManager.getInstance(context);
                EvePackModels.InstalledPackRecord installed = cache.installPack(
                        manifest,
                        item -> {
                            String url = item.preferredDownloadUrl();
                            if (url.isEmpty()) {
                                throw new IOException("Missing asset URL for " + item.id);
                            }
                            return EveBackendClient.executeBinaryGet(url, token);
                        },
                        (completed, total, item) -> mainHandler.post(() -> callback.onProgress(completed, total, item))
                );
                mainHandler.post(() -> callback.onCompleted(installed));
            } catch (EveBackendClient.BackendException e) {
                mainHandler.post(() -> callback.onError(e.getMessage(), e.httpStatus, e.serverCode));
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "Pack download failed.";
                mainHandler.post(() -> callback.onError(msg, 0, "INSTALL_FAILED"));
            }
        });
    }

    public void loadOrFetchPreviewFileAsync(
            Context context,
            EvePackModels.PackItem item,
            Callback<File> callback) {
        if (item == null || context == null) {
            postError(callback, "Invalid pack item", 400, "");
            return;
        }
        EvePackCacheManager cache = EvePackCacheManager.getInstance(context);
        File existing = cache.getLocalAssetFile(item.packId, item);
        if (existing != null && existing.exists() && existing.length() > 0) {
            postSuccess(callback, existing);
            return;
        }
        String url = item.preferredDownloadUrl();
        if (url.isEmpty() || url.startsWith("res:raw/")) {
            postError(callback, "No remote asset URL", 404, "");
            return;
        }
        withOptionalToken(token -> {
            try {
                byte[] bytes = EveBackendClient.executeBinaryGet(url, token);
                File cached = cache.writePreviewFile(item, bytes);
                postSuccess(callback, cached);
            } catch (Throwable t) {
                postError(callback, t.getMessage(), 0, "PREVIEW_FAILED");
            }
        });
    }

    public void loadAdminPackDetailAsync(String packId, Callback<EvePackModels.PackSummary> callback) {
        withRequiredAdminToken(callback, token -> {
            JSONObject root = client.getJsonRoot("/api/admin/emoji/packs/" + encode(packId), token);
            postSuccess(callback, EvePackModels.PackSummary.fromJson(root.optJSONObject("data")));
        });
    }

    private interface TokenTask {
        void run(String token) throws Exception;
    }

    private interface TokenConsumer {
        void onToken(String token);
    }

    private void executeSafely(Runnable task, @Nullable Runnable onOverload) {
        try {
            executor.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            if (onOverload != null) {
                mainHandler.post(onOverload);
            }
        }
    }

    private void withOptionalToken(TokenConsumer consumer, @Nullable Runnable onOverload) {
        getFreshIdToken(true, token -> executeSafely(() -> consumer.onToken(token), onOverload));
    }

    private void withOptionalToken(TokenConsumer consumer) {
        withOptionalToken(consumer, null);
    }

    private <T> void withRequiredAdminToken(Callback<T> callback, TokenTask task) {
        getFreshIdToken(false, token -> {
            if (token == null || token.trim().isEmpty()) {
                postError(callback, "Sign in with an authorized EVE admin Google account first.", 401, "UNAUTHORIZED");
                return;
            }
            executeSafely(() -> {
                try {
                    task.run(token);
                } catch (EveBackendClient.BackendException e) {
                    postError(callback, e.getMessage(), e.httpStatus, e.serverCode);
                } catch (Throwable t) {
                    postError(callback, t.getMessage(), 0, "");
                }
            }, () -> postError(callback, "Media pack service busy — please retry.", 429, "EXECUTOR_BUSY"));
        });
    }

    private void getFreshIdToken(boolean optional, TokenConsumer consumer) {
        try {
            if (FirebaseApp.getApps(org.telegram.messenger.ApplicationLoader.applicationContext).isEmpty()) {
                consumer.onToken(optional ? "" : null);
                return;
            }
            org.telegram.ui.eve.auth.EveAuthManager auth = org.telegram.ui.eve.auth.EveAuthManager.getInstance();
            if (!auth.isFirebaseGoogleMatchedForAccount(org.telegram.messenger.UserConfig.selectedAccount)) {
                consumer.onToken(optional ? "" : null);
                return;
            }
            FirebaseUser user = FirebaseAuth.getInstance().getCurrentUser();
            if (user == null || user.isAnonymous()) {
                consumer.onToken(optional ? "" : null);
                return;
            }
            user.getIdToken(false)
                    .addOnSuccessListener(result -> consumer.onToken(result != null && result.getToken() != null ? result.getToken() : (optional ? "" : null)))
                    .addOnFailureListener(e -> consumer.onToken(optional ? "" : null));
        } catch (Throwable ignored) {
            consumer.onToken(optional ? "" : null);
        }
    }

    private <T> void postSuccess(Callback<T> callback, T data) {
        mainHandler.post(() -> callback.onSuccess(data));
    }

    private <T> void postError(Callback<T> callback, String message, int httpStatus, String serverCode) {
        mainHandler.post(() -> callback.onError(message != null ? message : "Request failed.", httpStatus, serverCode != null ? serverCode : ""));
    }

    private static String encode(String value) {
        if (value == null) return "";
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return value;
        }
    }
}
