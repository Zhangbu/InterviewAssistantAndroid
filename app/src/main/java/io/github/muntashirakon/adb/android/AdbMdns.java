// SPDX-License-Identifier: GPL-3.0-or-later OR Apache-2.0
// Interview Assistant change: stop discovery even when the start callback arrives after cancellation.

package io.github.muntashirakon.adb.android;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.annotation.StringDef;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Automatic discovery of ADB daemons.
 */
// Copyright 2020 南宫雪珊
// Copyright 2022 Muntashir Al-Islam
// Based on https://android.googlesource.com/platform/packages/modules/adb/+/eddd2d3a386a83f5d1e14f87a318adef4c2f1a9d/adb_mdns.cpp
@RequiresApi(Build.VERSION_CODES.JELLY_BEAN)
public class AdbMdns {
    private static final String TAG = "AdbMdns";
    public static final String SERVICE_TYPE_ADB = "adb";
    public static final String SERVICE_TYPE_TLS_PAIRING = "adb-tls-pairing";
    public static final String SERVICE_TYPE_TLS_CONNECT = "adb-tls-connect";

    @StringDef({
            SERVICE_TYPE_ADB,
            SERVICE_TYPE_TLS_PAIRING,
            SERVICE_TYPE_TLS_CONNECT,
    })
    @Retention(RetentionPolicy.SOURCE)
    public @interface ServiceType {
    }

    public interface OnAdbDaemonDiscoveredListener {
        void onPortChanged(@Nullable InetAddress hostAddress, int port);
    }

    public interface OnAdbDaemonServiceListener {
        void onResolved(String name, InetAddress hostAddress, int port);
        void onLost(String name);
    }

    @NonNull
    private final String mServiceType;
    @NonNull
    private final OnAdbDaemonServiceListener mServiceListener;
    private final NsdManager mNsdManager;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger mCallbackLogs = new AtomicInteger();

    public static String serviceKindFor(String serviceType) {
        if (serviceType.contains("adb-tls-connect")) return "connect";
        if (serviceType.contains("adb-tls-pairing")) return "pairing";
        return "other";
    }

    @Nullable private DiscoveryListener mRun;

    public AdbMdns(@NonNull Context context, @ServiceType @NonNull String serviceType,
                   @NonNull OnAdbDaemonDiscoveredListener portChangeListener) {
        this(context, serviceType, new OnAdbDaemonServiceListener() {
            private String lastService;

            @Override
            public void onResolved(String name, InetAddress hostAddress, int port) {
                lastService = name;
                portChangeListener.onPortChanged(hostAddress, port);
            }

            @Override
            public void onLost(String name) {
                if (name.equals(lastService)) {
                    lastService = null;
                    portChangeListener.onPortChanged(null, -1);
                }
            }
        });
    }

    public AdbMdns(@NonNull Context context, @ServiceType @NonNull String serviceType,
                   @NonNull OnAdbDaemonServiceListener serviceListener) {
        mServiceType = String.format("_%s._tcp", Objects.requireNonNull(serviceType));
        mServiceListener = Objects.requireNonNull(serviceListener);
        mNsdManager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
    }

    public synchronized void start() {
        if (mRun != null) return;
        DiscoveryListener run = new DiscoveryListener();
        mRun = run;
        try {
            Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=START_REQUESTED");
            mNsdManager.discoverServices(mServiceType, NsdManager.PROTOCOL_DNS_SD, run);
        } catch (RuntimeException error) {
            endRun(run);
            throw error;
        }
    }

    public synchronized void stop() {
        DiscoveryListener run = mRun;
        if (run == null) return;
        endRun(run);
        Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=STOP_REQUESTED");
        if (run.started) requestStop(run);
    }

    public synchronized boolean isRunning() {
        return mRun != null;
    }

    private void endRun(DiscoveryListener run) {
        if (mRun != run) return;
        mRun = null;
        run.queue.stop();
        mHandler.removeCallbacks(run.retry);
    }

    private void requestStop(DiscoveryListener run) {
        try {
            mNsdManager.stopServiceDiscovery(run);
        } catch (RuntimeException error) {
            Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=STOP_REQUEST_FAILED error=" + error.getClass().getSimpleName());
        }
    }

    private void resolveNext(DiscoveryListener run) {
        NsdResolveQueue.Attempt<NsdServiceInfo> attempt;
        while ((attempt = run.queue.next()) != null) {
            try {
                mNsdManager.resolveService(attempt.service, new ResolveListener(run, attempt));
                logCallback("RESOLVE_REQUESTED");
                return;
            } catch (RuntimeException error) {
                logCallback("RESOLVE_REQUEST_FAILED error=" + error.getClass().getSimpleName());
                run.queue.complete(attempt, false);
            }
        }
    }

    private void publishResolved(String key, NsdServiceInfo serviceInfo) {
        InetAddress host = serviceInfo.getHost();
        if (host == null) {
            logCallback("REJECTED_NO_ADDRESS");
            return;
        }
        try {
            // The advertised address can be Wi-Fi even when nothing is listening on loopback.
            if (NetworkInterface.getByInetAddress(host) != null) {
                logCallback("RESOLVED_LOCAL");
                mServiceListener.onResolved(key, host, serviceInfo.getPort());
            } else {
                logCallback("REJECTED_NONLOCAL");
            }
        } catch (SocketException e) {
            logCallback("ADDRESS_CHECK_FAILED error=" + e.getClass().getSimpleName());
        }
    }

    private void logCallback(String event) {
        int count = mCallbackLogs.incrementAndGet();
        if (count <= 12) Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=" + event);
        if (count == 13) Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=CALLBACK_LOG_LIMIT");
    }

    private final class DiscoveryListener implements NsdManager.DiscoveryListener {
        private final NsdResolveQueue<NsdServiceInfo> queue = new NsdResolveQueue<>();
        private boolean started;
        private final Runnable retry = () -> {
            synchronized (AdbMdns.this) {
                if (mRun != this) return;
                queue.resume();
                resolveNext(this);
            }
        };

        @Override
        public void onDiscoveryStarted(String serviceType) {
            synchronized (AdbMdns.this) {
                started = true;
                boolean current = mRun == this;
                Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + (current ? " event=STARTED" : " event=STARTED_AFTER_STOP"));
                if (!current) requestStop(this);
            }
        }

        @Override
        public void onStartDiscoveryFailed(String serviceType, int errorCode) {
            Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=START_FAILED code=" + errorCode);
            synchronized (AdbMdns.this) {
                endRun(this);
            }
        }

        @Override
        public void onDiscoveryStopped(String serviceType) {
            synchronized (AdbMdns.this) {
                endRun(this);
            }
            Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=STOPPED");
        }

        @Override
        public void onStopDiscoveryFailed(String serviceType, int errorCode) {
            Log.d(TAG, "kind=" + serviceKindFor(mServiceType) + " event=STOP_FAILED code=" + errorCode);
        }

        @Override
        public void onServiceFound(NsdServiceInfo serviceInfo) {
            synchronized (AdbMdns.this) {
                if (mRun != this) {
                    logCallback("FOUND_AFTER_STOP");
                    return;
                }
                logCallback("FOUND");
                String key = serviceInfo.getServiceName();
                if (key != null && queue.offer(key, serviceInfo)) resolveNext(this);
            }
        }

        @Override
        public void onServiceLost(NsdServiceInfo serviceInfo) {
            synchronized (AdbMdns.this) {
                String key = serviceInfo.getServiceName();
                if (mRun != this || key == null) return;
                queue.remove(key);
                mServiceListener.onLost(key);
            }
        }
    }

    private final class ResolveListener implements NsdManager.ResolveListener {
        private final DiscoveryListener run;
        private final NsdResolveQueue.Attempt<NsdServiceInfo> attempt;

        private ResolveListener(DiscoveryListener run, NsdResolveQueue.Attempt<NsdServiceInfo> attempt) {
            this.run = run;
            this.attempt = attempt;
        }

        @Override
        public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
            synchronized (AdbMdns.this) {
                if (mRun != run) return;
                NsdResolveQueue.Completion completion = run.queue.complete(attempt,
                        errorCode == NsdManager.FAILURE_ALREADY_ACTIVE);
                if (completion == NsdResolveQueue.Completion.IGNORED) return;
                logCallback("RESOLVE_FAILED code=" + errorCode);
                if (completion == NsdResolveQueue.Completion.BACKOFF) {
                    logCallback("RESOLVE_RETRY_SCHEDULED");
                    mHandler.postDelayed(run.retry, 250);
                } else {
                    resolveNext(run);
                }
            }
        }

        @Override
        public void onServiceResolved(NsdServiceInfo serviceInfo) {
            synchronized (AdbMdns.this) {
                if (mRun != run) return;
                NsdResolveQueue.Completion completion = run.queue.complete(attempt, false);
                if (completion == NsdResolveQueue.Completion.IGNORED) return;
                if (completion == NsdResolveQueue.Completion.ADVANCE) publishResolved(attempt.key, serviceInfo);
                resolveNext(run);
            }
        }
    }
}
