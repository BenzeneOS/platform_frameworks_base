/*
 * Copyright (C) 2021 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.internal.gmscompat;

import android.Manifest;
import android.annotation.Nullable;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityManager.RunningAppProcessInfo;
import android.app.Application;
import android.app.ApplicationErrorReport;
import android.app.BroadcastOptions;
import android.app.PendingIntent;
import android.app.Service;
import android.app.compat.gms.GmsCompat;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteDatabase;
import android.ext.PackageId;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.DeadSystemRuntimeException;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.IDeviceIdentifiersPolicyService;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.PowerExemptionManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Downloads;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Log;
import android.util.SparseArray;
import android.webkit.WebView;

import com.android.internal.gmscompat.client.GmsCompatClientService;
import com.android.internal.gmscompat.client.GmsCorePersistentService;
import com.android.internal.gmscompat.fileservice.GmsCoreFileProxyService;
import com.android.internal.gmscompat.flags.GmsFlag;
import com.android.internal.gmscompat.flags.GmsFlagOverrides;
import com.android.internal.gmscompat.gcarriersettings.GCarrierSettingsApp;
import com.android.internal.gmscompat.gcarriersettings.TestCarrierConfigService;
import com.android.internal.gmscompat.sysservice.GmcPackageManager;
import com.android.internal.os.BackgroundThread;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import static com.android.internal.gmscompat.GmsInfo.PACKAGE_GMS_CORE;

public final class GmsHooks {
    private static final String TAG = "GmsCompat/Hooks";

    private static volatile Object configUpdateLock;
    private static volatile GmsCompatConfig config;
    public static boolean inMainGmsCoreProcess;

    public static GmsCompatConfig config() {
        // thread-safe: immutable after publication
        return config;
    }

    public static void init(Context ctx, String packageName, String processName) {
        backgroundThread = new HandlerThread("gmscompat");
        backgroundThread.start();

        if (!packageName.equals(processName)) {
            // Fix RuntimeException: Using WebView from more than one process at once with the same data
            // directory is not supported. https://crbug.com/558377
            WebView.setDataDirectorySuffix("process-shim--" + processName);
        }

        if (GmsCompat.isGmsCore()) {
            String mainProcessName = mainGmsCoreProcessName(ctx.getApplicationInfo().longVersionCode);
            inMainGmsCoreProcess = processName.equals(mainProcessName);
        }

        GmsCompatLib.init(ctx, processName);

        if (GmsCompat.isPlayStore()) {
            PlayStoreHooks.init();
        }

        if (GmsCompat.isGCarrierSettings()) {
            GCarrierSettingsApp.init();
        }

        tlPermissionsToSpoof = new ThreadLocal<>();

        configUpdateLock = new Object();
        synchronized (configUpdateLock) {
            config = GmsCompatApp.connect(ctx, processName);
        }

        Thread.setUncaughtExceptionPreHandler(new UncaughtExceptionPreHandler());

        if (inMainGmsCoreProcess) {
            GmsFlagOverrides.init(ctx);
            // The main GmsCore process can get frozen if it's not being used by any
            // non-background process. AlarmManager alarms are dropped for frozen processes,
            // which breaks FCM notifications.
            //
            // Bind to GmsCore main process from the never-background GmsCompat app to avoid
            // this issue.
            //
            // It's important to use a non-main thread for this call to prevent a deadlock since
            // both GmsHooks.init() and GmsCorePersistentService.onCreate() run on the main thread
            // of the com.google.android.gms process.
            BackgroundThread.getHandler().post(() ->
                    GmsCompatApp.raisePackageToForeground(PackageId.GMS_CORE_NAME, 0L,
                    "GmsCore main process startup", PowerExemptionManager.REASON_OTHER,
                    GmsCorePersistentService.class.getName()));
        }

        GmcPackageManager.init(ctx);
    }

    public static String mainGmsCoreProcessName(long gmsCoreVersion) {
        return gmsCoreVersion < 26_33_31_000 ?
                PackageId.GMS_CORE_NAME + ".persistent" :
                PackageId.GMS_CORE_NAME;
    }

    static void setConfig(GmsCompatConfig newConfig) {
        synchronized (configUpdateLock) {
            config = newConfig;
        }
    }

    static class UncaughtExceptionPreHandler implements Thread.UncaughtExceptionHandler {
        final Thread.UncaughtExceptionHandler orig = Thread.getUncaughtExceptionPreHandler();

        @Override
        public void uncaughtException(Thread t, Throwable e) {
            Log.e(TAG, "", e);
            Context ctx = GmsCompat.appContext();

            ApplicationErrorReport aer = new ApplicationErrorReport();
            aer.type = ApplicationErrorReport.TYPE_CRASH;
            aer.crashInfo = new ApplicationErrorReport.ParcelableCrashInfo(e);

            ApplicationInfo ai = ctx.getApplicationInfo();
            aer.packageName = ai.packageName;
            aer.applicationInfo = ai;
            aer.processName = Application.getProcessName();

            // In some cases, GMS kills its process when it receives an uncaught exception, which
            // bypasses the standard crash handling infrastructure.
            // Send the report to GmsCompatApp before GMS receives the uncaughtException() callback.

            if (!shouldSkipException(e)) {
                try {
                    GmsCompatApp.gms2GcaBinding().voidCall(i -> i.onUncaughtException(aer));
                } catch (RemoteException re) {
                    Log.e(TAG, "", re);
                }
            }

            if (orig != null) {
                orig.uncaughtException(t, e);
            }
        }

        private static boolean shouldSkipException(Throwable e) {
            for (;;) {
                if (e == null) {
                    return false;
                }

                boolean skip =
    // in some cases a DeadSystemRuntimeException is thrown despite the system being actually
    // still alive, likely when the Binder buffer space is full and a binder transaction with
    // system_server fails.
    // See https://cs.android.com/android/platform/superproject/+/android-13.0.0_r3:frameworks/base/core/jni/android_util_Binder.cpp;l=894
    // (DeadObjectException is rethrown as DeadSystemRuntimeException by
    // android.os.RemoteException#rethrowFromSystemServer())
                    e instanceof DeadSystemRuntimeException
                ;

                if (skip) {
                    return true;
                }

                e = e.getCause();
            }
        }
    }

    // ContextImpl#getSystemService(String)
    public static boolean isHiddenSystemService(String name) {
        // return true only for services that are null-checked
        switch (name) {
            case Context.WIFI_SCANNING_SERVICE:
                return !GmsCompat.isAndroidAuto();
            case Context.CONTEXTHUB_SERVICE:
            case Context.APP_INTEGRITY_SERVICE:
            // used for factory reset protection
            case Context.PERSISTENT_DATA_BLOCK_SERVICE:
            // used for updateable fonts
            case Context.FONT_SERVICE:
                return true;
        }
        return false;
    }

    /**
     * Use the per-app SSAID as a random serial number for SafetyNet. This doesn't necessarily make
     * pass, but at least it retusn a valid "failed" response and stops spamming device key
     * requests.
     *
     * This isn't a privacy risk because all unprivileged apps already have access to random SSAIDs.
     */
    // Build#getSerial()
    @SuppressLint("HardwareIds")
    public static String getSerial() {
        IDeviceIdentifiersPolicyService service = IDeviceIdentifiersPolicyService.Stub.asInterface(
                ServiceManager.getService(Context.DEVICE_IDENTIFIERS_SERVICE));
        if (service != null) {
            try {
                String serial = service.getSandboxedGmsSerial();
                if (serial != null && !serial.isEmpty()) {
                    return serial;
                }
            } catch (RemoteException e) {
                Log.w(TAG, "Unable to read the GMS hardware serial", e);
            }
        }

        String ssaid = Settings.Secure.getString(GmsCompat.appContext().getContentResolver(),
                Settings.Secure.ANDROID_ID);
        String serial = ssaid.toUpperCase();
        Log.d(TAG, "Generating serial number from SSAID: " + serial);
        return serial;
    }

    static class RecentBinderPid implements Comparable<RecentBinderPid> {
        int pid;
        int uid;
        long lastSeen;
        volatile String[] packageNames; // lazily inited

        static final int MAX_MAP_SIZE = 50;
        static final int MAP_SIZE_TRIM_TO = 40;
        static final SparseArray<RecentBinderPid> map = new SparseArray(MAX_MAP_SIZE + 1);

        public int compareTo(RecentBinderPid b) {
            return Long.compare(b.lastSeen, lastSeen); // newest come first
        }
    }

    // Remember recent Binder peers to include them in the result of ActivityManager.getRunningAppProcesses()
    // Binder#execTransact(int, long, long, int)
    public static void onBinderTransaction(int pid, int uid) {
        SparseArray<RecentBinderPid> map = RecentBinderPid.map;
        synchronized (map) {
            RecentBinderPid rbp = map.get(pid);
            if (rbp != null) {
                if (rbp.uid != uid) { // pid was reused
                    rbp = null;
                }
            }
            if (rbp == null) {
                rbp = new RecentBinderPid();
                rbp.pid = pid;
                rbp.uid = uid;
                map.put(pid, rbp);
            }
            rbp.lastSeen = SystemClock.uptimeMillis();

            int mapSize = map.size();
            if (mapSize <= RecentBinderPid.MAX_MAP_SIZE) {
                return;
            }
            RecentBinderPid[] arr = new RecentBinderPid[mapSize];
            for (int i = 0; i < mapSize; ++i) {
                arr[i] = map.valueAt(i);
            }
            // sorted by lastSeen field in reverse order
            Arrays.sort(arr);
            map.clear();
            for (int i = 0; i < RecentBinderPid.MAP_SIZE_TRIM_TO; ++i) {
                RecentBinderPid e = arr[i];
                map.put(e.pid, e);
            }
        }
    }

    // In some cases (Play Games Services, Play {Asset, Feature} Delivery)
    // GMS relies on getRunningAppProcesses() to figure out whether its client is running.
    // This workaround is racy, because unprivileged apps can't know whether an arbitrary pid is alive.
    // ActivityManager#getRunningAppProcesses()
    public static ArrayList<RunningAppProcessInfo> addRecentlyBoundPids(Context context,
                                                                        List<RunningAppProcessInfo> orig) {
        final RecentBinderPid[] binderPids;
        final int binderPidsCount;
        // copy to array to avoid long lock contention with Binder.execTransact(),
        // there are expensive getPackagesForUid() calls below
        {
            SparseArray<RecentBinderPid> map = RecentBinderPid.map;
            synchronized (map) {
                binderPidsCount = map.size();
                binderPids = new RecentBinderPid[binderPidsCount];
                for (int i = 0; i < binderPidsCount; ++i) {
                    binderPids[i] = map.valueAt(i);
                }
            }
        }
        PackageManager pm = context.getPackageManager();
        ArrayList<RunningAppProcessInfo> res = new ArrayList<>(orig.size() + binderPidsCount);
        res.addAll(orig);
        for (int i = 0; i < binderPidsCount; ++i) {
            RecentBinderPid rbp = binderPids[i];
            String[] pkgs = rbp.packageNames;
            if (pkgs == null) {
                if (UserHandle.getUserId(rbp.uid) != UserHandle.myUserId()) {
                    // SystemUI from userId 0 sends callbacks to apps from all userIds via
                    // android.window.IOnBackInvokedCallback.
                    // getPackagesForUid() will fail due to missing privileged
                    // INTERACT_ACROSS_USERS permission
                    continue;
                }

                pkgs = pm.getPackagesForUid(rbp.uid);
                if (pkgs == null || pkgs.length == 0) {
                    continue;
                }
                // this field is volatile
                rbp.packageNames = pkgs;
            }
            RunningAppProcessInfo pi = new RunningAppProcessInfo();
            // these fields are immutable after publication
            pi.pid = rbp.pid;
            pi.uid = rbp.uid;
            pi.processName = pkgs[0];
            pi.pkgList = pkgs;
            pi.importance = RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
            res.add(pi);
        }
        return res;
    }

    // ContentResolver#query(Uri, String[], Bundle, CancellationSignal)
    public static Cursor maybeModifyQueryResult(Uri uri,
            @Nullable String[] projection, @Nullable Bundle queryArgs, @Nullable Cursor origCursor) {
        String uriString = uri.toString();
        Log.d(TAG, "maybeModifyQueryResult for " + uriString);

        Consumer<ArrayMap<String, String>> mutator = null;
        if (uriString.startsWith(GmsFlag.PHENOTYPE_URI_PREFIX)) {
            List<String> path = uri.getPathSegments();
            if (path.size() != 1) {
                Log.e(TAG, "unknown phenotype uri " + uriString, new Throwable());
                return null;
            }

            String namespace = path.get(0);

            GmsCompatConfig config = config();

            ArrayList<String> forceDefaultFlagsRegexes = config.forceDefaultFlagsMap.get(namespace);

            if (forceDefaultFlagsRegexes == null) {
                return null;
            }

            mutator = map -> {
                if (forceDefaultFlagsRegexes != null) {
                    int patternCnt = forceDefaultFlagsRegexes.size();
                    Pattern[] patterns = new Pattern[patternCnt];
                    for (int i = 0; i < patternCnt; ++i) {
                        patterns[i] = Pattern.compile(forceDefaultFlagsRegexes.get(i));
                    }
                    ArrayMap filteredMap = new ArrayMap<>(map.size());

                    outer:
                    for (int entryIdx = 0, entryCnt = map.size(); entryIdx < entryCnt; ++entryIdx) {
                        String key = map.keyAt(entryIdx);
                        for (int patternIdx = 0; patternIdx < patternCnt; ++patternIdx) {
                            if (patterns[patternIdx].matcher(key).matches()) {
                                continue outer;
                            }
                        }
                        filteredMap.put(key, map.valueAt(entryIdx));
                    }
                    map.clear();
                    map.putAll(filteredMap);
                }
            };
        }

        if (mutator != null) {
            return modifyKvCursor(origCursor, projection, mutator);
        }

        return null;
    }

    private static Cursor modifyKvCursor(@Nullable Cursor origCursor, @Nullable String[] projection,
                                         Consumer<ArrayMap<String, String>> mutator) {
        final int keyIndex = 0;
        final int valueIndex = 1;
        final int projectionLength = 2;

        if (origCursor != null) {
            projection = origCursor.getColumnNames();
        }

        boolean expectedProjection = projection != null && projection.length == projectionLength
                && "key".equals(projection[keyIndex]) && "value".equals(projection[valueIndex]);

        if (!expectedProjection) {
            Log.e(TAG, "unexpected projection " + Arrays.toString(projection), new Throwable());
            return null;
        }

        final ArrayMap<String, String> map;
        if (origCursor == null) {
            map = new ArrayMap<>();
        } else {
            map = new ArrayMap<>(origCursor.getColumnCount() + 10);
            try (Cursor orig = origCursor) {
                while (orig.moveToNext()) {
                    String key = orig.getString(keyIndex);
                    String value = orig.getString(valueIndex);

                    map.put(key, value);
                }
            }
        }

        mutator.accept(map);

        final int mapSize = map.size();
        MatrixCursor result = new MatrixCursor(projection, mapSize);

        for (int i = 0; i < mapSize; ++i) {
            Object[] row = new Object[projectionLength];
            row[keyIndex] = map.keyAt(i);
            row[valueIndex] = map.valueAt(i);

            result.addRow(row);
        }

        return result;
    }

    // Instrumentation#execStartActivity(Context, IBinder, IBinder, Activity, Intent, int, Bundle)
    public static void onActivityStart(int resultCode, Intent intent, int requestCode, Bundle options) {
        if (resultCode != ActivityManager.START_ABORTED) {
            return;
        }

        // handle background activity starts, which normally require a privileged permission

        if (requestCode >= 0) {
            Log.d(TAG, "attempt to call startActivityForResult() from the background " + intent, new Throwable());
            return;
        }

        // needed to prevent invalid reuse of PendingIntents, see PendingIntent doc
        intent.setIdentifier(UUID.randomUUID().toString());

        Context ctx = GmsCompat.appContext();
        PendingIntent pendingIntent = PendingIntent.getActivity(ctx, 0, intent,
                PendingIntent.FLAG_IMMUTABLE, options);

        GmsCompatApp.voidCall(i -> i.startActivityFromTheBackground(ctx.getPackageName(), pendingIntent));
    }

    // Activity#onCreate(Bundle)
    public static void activityOnCreate(Activity activity) {

    }

    // ContentResolver#insert(Uri, ContentValues, Bundle)
    public static void filterContentValues(Uri url, ContentValues values) {
        if (values != null && Downloads.Impl.CONTENT_URI.equals(url)) {
            Integer otherUid = values.getAsInteger(Downloads.Impl.COLUMN_OTHER_UID);
            if (otherUid != null) {
                if (otherUid.intValue() != Process.SYSTEM_UID) {
                    throw new IllegalStateException("unexpected COLUMN_OTHER_UID " + otherUid);
                }
                // gated by the privileged ACCESS_DOWNLOAD_MANAGER_ADVANCED permission
                values.remove(Downloads.Impl.COLUMN_OTHER_UID);
            }
        }
    }

    private static boolean hasNearbyDevicesPermission() {
        // "Nearby devices" user-facing permission grants multiple underlying permissions,
        // checking one is enough
        return GmsCompat.hasPermission(Manifest.permission.BLUETOOTH_SCAN);
    }

    // ContextImpl#sendBroadcast
    // ContextImpl#sendOrderedBroadcast
    // ContextImpl#sendBroadcastAsUser
    // ContextImpl#sendOrderedBroadcastAsUser
    public static Bundle filterBroadcastOptions(Intent intent, Bundle options) {
        if (options == null) {
            return null;
        }

        String targetPkg = intent.getPackage();

        if (targetPkg == null) {
            ComponentName cn = intent.getComponent();
            if (cn != null) {
                targetPkg = cn.getPackageName();
            }
        }

        if (targetPkg == null) {
            return options;
        }

        return filterBroadcastOptions(options, targetPkg);
    }

    // PendingIntent#send
    public static Bundle filterBroadcastOptions(Bundle options, String targetPkg) {
        BroadcastOptions bo = new BroadcastOptions(options);

        if (bo.getTemporaryAppAllowlistType() == PowerExemptionManager.TEMPORARY_ALLOW_LIST_TYPE_NONE) {
            return options;
        }
        // handle privileged BroadcastOptions#setTemporaryAppAllowlist() that is used for
        // high-priority FCM pushes, location updates via PendingIntent,
        // geofencing and activity detection notifications etc

        long duration = bo.getTemporaryAppAllowlistDuration();

        if (duration <= 0) {
            return options;
        }

        GmsCompatApp.raisePackageToForeground(targetPkg, duration,
                bo.getTemporaryAppAllowlistReason(), bo.getTemporaryAppAllowlistReasonCode());

        bo.setTemporaryAppAllowlist(0, PowerExemptionManager.TEMPORARY_ALLOW_LIST_TYPE_NONE,
                PowerExemptionManager.REASON_UNKNOWN, null);
        return bo.toBundle();
    }

    // Parcel#readException
    public static boolean interceptException(Exception e, Parcel p) {
        if (!(e instanceof SecurityException)) {
            return false;
        }

        if (p.dataAvail() != 0) {
            Log.w(TAG, "malformed Parcel: dataAvail() " + p.dataAvail() + " after exception", e);
            return false;
        }

        StubDef stub = StubDef.find(e.getStackTrace(), config(), StubDef.FIND_MODE_Parcel);

        if (stub == null) {
            return false;
        }

        boolean res = stub.stubOutMethod(p);

        String logTag = "GmcDynStub";
        if (GmsCompat.isDevBuild() || Log.isLoggable(logTag, Log.DEBUG)) {
            Log.d(logTag, res ? "intercepted" : "stubOut failed", e);
        }

        return res;
    }

    public static void onSQLiteOpenHelperConstructed(SQLiteOpenHelper h, @Nullable Context context) {
        if (context == null) {
            return;
        }

        if (GmsCompat.isGmsCore()) {
            if (inMainGmsCoreProcess) {
                if ("phenotype.db".equals(h.getDatabaseName()) && !context.isDeviceProtectedStorage()) {
                    if (phenotypeDb != null) {
                        Log.w(TAG, "reassigning phenotypeDb", new Throwable());
                    }
                    phenotypeDb = h;
                }
            }
        }
    }

    @Nullable
    public static Service maybeInstantiateService(String className) {
        if (GmsCompatClientService.class.getName().equals(className)) {
            return new GmsCompatClientService();
        }

        if (GmsCompat.isEnabled()) {
            if (GmsCompat.isGmsCore()) {
                if (GmsCorePersistentService.class.getName().equals(className)) {
                    return new GmsCorePersistentService();
                }
                if (GmcMediaProjectionService.class.getName().equals(className)) {
                    return new GmcMediaProjectionService();
                }
                if (GmsCoreFileProxyService.class.getName().equals(className)) {
                    return new GmsCoreFileProxyService();
                }
            }
            if (GmsCompat.isGCarrierSettings()) {
                if (TestCarrierConfigService.class.getName().equals(className)) {
                    return new TestCarrierConfigService();
                }
            }
        }

        return null;
    }

    private static volatile SQLiteOpenHelper phenotypeDb;
    public static SQLiteOpenHelper getPhenotypeDb() { return phenotypeDb; }

    private static ThreadLocal<ArraySet<String>> tlPermissionsToSpoof;

    public static boolean shouldSpoofSelfPermissionCheck(String perm) {
        ArraySet<String> set = tlPermissionsToSpoof.get();
        if (set == null) {
            return false;
        }

        return set.contains(perm);
    }

    public static final String GMS_SERVICE_BROKER_INTERFACE_DESCRIPTOR =
            "com.google.android.gms.common.internal.IGmsServiceBroker";
    private static final AtomicBoolean sTapAndPayDeviceInfoSyncScheduled = new AtomicBoolean();
    private static final AtomicBoolean sTapAndPaySecurityCheckInScheduled = new AtomicBoolean();
    private static final AtomicBoolean sTapAndPayStorageKeySeedScheduled = new AtomicBoolean();

    public static boolean onBeginGmsServiceBrokerCall(int transactionCode, Parcel data) {
        if (transactionCode != 46) { // getService() method
            return false;
        }

        try {
            data.enforceInterface(GMS_SERVICE_BROKER_INTERFACE_DESCRIPTOR);
            // IGmsCallbacks binder
            data.readStrongBinder();

            if (data.readInt() == 1) { // GetServiceRequest is present
                // GetServiceRequest object header
                data.readInt();
                data.readInt();

                // version
                data.readInt();
                data.readInt();

                // id of serviceId property
                data.readInt();

                int serviceId = data.readInt();

                if (serviceId == DROID_GUARD_SERVICE_ID) {
                    maybeScheduleTapAndPayStorageKeySeed();
                }

                ArraySet<String> permsToSpoof = config().gmsServiceBrokerPermissionBypasses.get(serviceId);
                if (permsToSpoof != null) {
                    Log.d(TAG, "start spoofing self permission checks for getService() call for API "
                            + serviceId + ", perms: " + Arrays.toString(permsToSpoof.toArray()));
                    tlPermissionsToSpoof.set(permsToSpoof);
                    // there's a second layer of caching inside GmsCore, need to notify permission
                    // change listener used by that cache
                    GmcPackageManager.notifyPermissionsChangeListeners();
                    return true;
                }
            }
        } finally {
            data.setDataPosition(0);
        }

        return false;
    }

    public static void maybeScheduleTapAndPayDiagnostics(IBinder service) {
        if (!sTapAndPayDeviceInfoSyncScheduled.get()
                && android.os.SystemProperties.getBoolean(
                        "persist.mystic.tapandpay_sync_direct", false)
                && sTapAndPayDeviceInfoSyncScheduled.compareAndSet(false, true)) {
            BackgroundThread.getHandler().postDelayed(
                    () -> runTapAndPayDeviceInfoSync(service), 500L);
        }

        if (!sTapAndPaySecurityCheckInScheduled.get()
                && android.os.SystemProperties.getBoolean(
                        "persist.mystic.tapandpay_checkin_direct", false)
                && sTapAndPaySecurityCheckInScheduled.compareAndSet(false, true)) {
            BackgroundThread.getHandler().postDelayed(
                    GmsHooks::runTapAndPaySecurityCheckIn, 500L);
        }

    }

    private static void maybeScheduleTapAndPayStorageKeySeed() {
        if (!sTapAndPayStorageKeySeedScheduled.get()
                && android.os.SystemProperties.getBoolean(
                        "persist.mystic.tapandpay_storage_key_seed", false)
                && sTapAndPayStorageKeySeedScheduled.compareAndSet(false, true)) {
            BackgroundThread.getHandler().postDelayed(
                    GmsHooks::runTapAndPayStorageKeySeed, 500L);
        }
    }

    private static void runTapAndPayDeviceInfoSync(IBinder service) {
        try {
            Context appContext = GmsCompat.appContext();
            if (appContext == null) {
                throw new IllegalStateException("missing app context");
            }

            String accountName = readActiveTapAndPayAccount(appContext);
            Parcelable metadata = readTapAndPayApiMetadata(appContext);
            Binder callback = new TapAndPayDeviceInfoSyncCallback();
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(TAP_AND_PAY_SERVICE_INTERFACE_DESCRIPTOR);
                writeTapAndPaySyncRequest(data, accountName);
                data.writeStrongBinder(callback);
                data.writeInt(1);
                metadata.writeToParcel(data, 0);
                if (!service.transact(65, data, reply, 0)) {
                    throw new RemoteException("TapAndPay sync transaction rejected");
                }
                reply.readException();
                Log.i(TAG, "TapAndPay device-info sync dispatched");
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (ReflectiveOperationException | RemoteException | RuntimeException e) {
            Log.w(TAG, "TapAndPay device-info sync failed, cause "
                    + e.getClass().getSimpleName());
        }
    }

    private static void runTapAndPaySecurityCheckIn() {
        try {
            Context appContext = GmsCompat.appContext();
            if (appContext == null) {
                throw new IllegalStateException("missing app context");
            }

            Binder callback = new TapAndPayTaskCallback();
            Class<?> pendingCallbackClass = appContext.getClassLoader().loadClass(
                    "com.google.android.gms.libs.scheduler.PendingCallback");
            Parcelable pendingCallback = (Parcelable) pendingCallbackClass
                    .getConstructor(IBinder.class).newInstance(callback);
            Intent intent = new Intent("com.google.android.gms.gcm.ACTION_TASK_READY")
                    .setClassName(PACKAGE_GMS_CORE,
                            "com.google.android.gms.tapandpay.gcmtask.TapAndPayGcmTaskService")
                    .putExtra("tag", "checkin_task")
                    .putExtra("callback", pendingCallback);
            if (appContext.startService(intent) == null) {
                throw new IllegalStateException("TapAndPay check-in service unavailable");
            }
            Log.i(TAG, "TapAndPay security check-in dispatched");
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "TapAndPay security check-in failed, cause "
                    + e.getClass().getSimpleName());
        }
    }

    private static void runTapAndPayStorageKeySeed() {
        byte[] storageKey = new byte[32];
        try {
            Context appContext = GmsCompat.appContext();
            if (appContext == null) {
                throw new IllegalStateException("missing app context");
            }

            new SecureRandom().nextBytes(storageKey);
            SecretKey wrappingKey = getOrCreateTapAndPayStorageWrappingKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey);
            byte[] encryptedKey = cipher.doFinal(storageKey);
            String keyId = UUID.randomUUID().toString();

            try (SQLiteDatabase database = SQLiteDatabase.openDatabase(
                    appContext.getDatabasePath("android_pay").getPath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
                 Cursor cursor = database.rawQuery(
                         "SELECT environment, account_id FROM Wallets "
                                 + "WHERE wallet_id IS NOT NULL AND is_active_wallet = 1 LIMIT 1",
                         null)) {
                if (!cursor.moveToFirst()) {
                    throw new IllegalStateException("missing active TapAndPay wallet");
                }

                ContentValues keyValues = new ContentValues();
                keyValues.put("environment", cursor.getString(0));
                keyValues.put("account_id", cursor.getString(1));
                keyValues.put("storage_key_id", keyId);
                keyValues.put("storage_key_encrypted_key", encryptedKey);
                keyValues.put("iv", cipher.getIV());
                ContentValues walletValues = new ContentValues();
                walletValues.put("fails_attestation", 0);

                database.beginTransaction();
                try {
                    long row = database.insertWithOnConflict("StorageKeys", null, keyValues,
                            SQLiteDatabase.CONFLICT_REPLACE);
                    int updated = database.update("Wallets", walletValues,
                            "is_active_wallet = 1", null);
                    if (row == -1 || updated != 1) {
                        throw new IllegalStateException("TapAndPay storage key update failed");
                    }
                    database.setTransactionSuccessful();
                } finally {
                    database.endTransaction();
                }
            }
            Log.i(TAG, "TapAndPay local storage key seeded");
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            sTapAndPayStorageKeySeedScheduled.set(false);
            Log.w(TAG, "TapAndPay local storage key seed failed, cause "
                    + e.getClass().getSimpleName());
        } finally {
            Arrays.fill(storageKey, (byte) 0);
        }
    }

    private static SecretKey getOrCreateTapAndPayStorageWrappingKey()
            throws GeneralSecurityException, IOException {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias("storage_key_alias_2")) {
            SecretKey existing = (SecretKey) keyStore.getKey("storage_key_alias_2", null);
            if (existing != null) {
                return existing;
            }
            keyStore.deleteEntry("storage_key_alias_2");
        }

        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder("storage_key_alias_2",
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(3600,
                        KeyProperties.AUTH_DEVICE_CREDENTIAL
                                | KeyProperties.AUTH_BIOMETRIC_STRONG)
                .build());
        return generator.generateKey();
    }

    private static String readActiveTapAndPayAccount(Context context) {
        try (SQLiteDatabase database = SQLiteDatabase.openDatabase(
                context.getDatabasePath("android_pay").getPath(), null,
                SQLiteDatabase.OPEN_READONLY);
             Cursor cursor = database.rawQuery(
                     "SELECT account_name FROM Wallets WHERE wallet_id IS NOT NULL "
                             + "AND is_active_wallet = 1 LIMIT 1", null)) {
            if (!cursor.moveToFirst()) {
                throw new IllegalStateException("missing active TapAndPay account");
            }
            return cursor.getString(0);
        }
    }

    private static Parcelable readTapAndPayApiMetadata(Context context)
            throws ReflectiveOperationException {
        Class<?> metadataClass = context.getClassLoader().loadClass(
                "com.google.android.gms.common.api.ApiMetadata");
        return (Parcelable) metadataClass.getField("a").get(null);
    }

    private static void writeTapAndPaySyncRequest(Parcel parcel, String accountName) {
        parcel.writeInt(1);
        int objectStart = beginTapAndPayVariableData(parcel, 20293);
        int fieldStart = beginTapAndPayVariableData(parcel, 1);
        parcel.writeString(accountName);
        finishTapAndPayVariableData(parcel, fieldStart);
        finishTapAndPayVariableData(parcel, objectStart);
    }

    private static int beginTapAndPayVariableData(Parcel parcel, int fieldId) {
        parcel.writeInt(0xffff0000 | fieldId);
        parcel.writeInt(0);
        return parcel.dataPosition();
    }

    private static void finishTapAndPayVariableData(Parcel parcel, int start) {
        int end = parcel.dataPosition();
        parcel.setDataPosition(start - 4);
        parcel.writeInt(end - start);
        parcel.setDataPosition(end);
    }

    private static final class TapAndPayDeviceInfoSyncCallback extends Binder {
        TapAndPayDeviceInfoSyncCallback() {
            attachInterface(null, TAP_AND_PAY_CALLBACKS_INTERFACE_DESCRIPTOR);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code != 9) {
                return super.onTransact(code, data, reply, flags);
            }

            data.enforceInterface(TAP_AND_PAY_CALLBACKS_INTERFACE_DESCRIPTOR);
            Log.i(TAG, "TapAndPay device-info sync callback received");
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
    }

    private static final class TapAndPayTaskCallback extends Binder {
        private static final String DESCRIPTOR =
                "com.google.android.gms.libs.scheduler.IGmsTaskCallback";

        TapAndPayTaskCallback() {
            attachInterface(null, DESCRIPTOR);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code != 2) {
                return super.onTransact(code, data, reply, flags);
            }

            data.enforceInterface(DESCRIPTOR);
            Log.i(TAG, "TapAndPay security check-in callback " + data.readInt());
            if (reply != null) {
                reply.writeNoException();
            }
            return true;
        }
    }

    public static void onEndGmsServiceBrokerCall() {
        Log.d(TAG, "end self permission check spoofing");
        tlPermissionsToSpoof.set(null);
        // invalidate the cache of permission state inside GmsCore
        GmcPackageManager.notifyPermissionsChangeListeners();
    }

    public static final String GMS_CONSTELLATION_SERVICE_INTERFACE_DESCRIPTOR =
            "com.google.android.gms.constellation.internal.IConstellationApiService";

    // IDroidGuardHandle transaction codes (GMS 26.29): 1 = c(flow) remote-start, 2 = snapshot -> byte[],
    // 5 = init(flow, request) -> DroidGuardInitReply. None reach the BaseBundle capture.
    public static final String DROID_GUARD_HANDLE_INTERFACE_DESCRIPTOR =
            "com.google.android.gms.droidguard.internal.IDroidGuardHandle";
    public static final String TAP_AND_PAY_SERVICE_INTERFACE_DESCRIPTOR =
            "com.google.android.gms.tapandpay.internal.ITapAndPayService";
    public static final String TAP_AND_PAY_CALLBACKS_INTERFACE_DESCRIPTOR =
            "com.google.android.gms.tapandpay.internal.ITapAndPayServiceCallbacks";
    private static final int DROID_GUARD_SERVICE_ID = 25;
    private static final int DG_TXN_REMOTE_INIT = 1;
    private static final int DG_TXN_SNAPSHOT = 2;
    private static final int DG_TXN_INIT = 5;
    private static final int DG_MAX_RELAY_BYTES = 1024 * 1024;
    private static final int TAP_AND_PAY_TXN_OPERATION_RESULT = 52;
    private static final String BENDER_REQUEST_CONTEXT = "requestContextActionResponse";
    private static final String BENDER_ERROR_ORCHESTRATION =
            "actionResponseErrorOrchestrationPayload";
    private static final String BENDER_ERROR_PAYMENTS = "actionResponseErrorPaymentsError";
    private static final String BENDER_ACTION_REQUEST_TYPE = "actionRequestType";
    private static final String BENDER_ACTION_ERROR_TYPE = "actionResponseErrorType";
    private static final String BENDER_BODY_BYTES = "bodyBytes";
    private static final String BENDER_BODY_BYTES_FILENAME = "bodyBytesfilename";
    private static final String BENDER_SECURE_DATA_HEADER = "secureDataHeader";
    private static final String BENDER_INITIALIZE_TOKEN =
            "com.google.android.gms.wallet.firstparty.EXTRA_INITIALIZE_TOKEN";
    private static final String BENDER_INTEGRATOR_CALLBACK_TOKEN =
            "com.google.android.gms.wallet.firstparty.EXTRA_INTEGRATOR_CALLBACK_DATA_TOKEN";
    private static final String BENDER_O2_ACTION_TOKEN = "o2ActionToken";
    private static final String BENDER_ACTION_TOKEN = "actionToken";
    private static final String BENDER_PRODUCT_AUTH_TOKEN = "productAuthToken";
    private static final String BENDER_SESSION_DATA = "sessionData";
    private static final String BENDER_HTTP_STATUS_CODE = "httpStatusCode";
    private static final String BENDER_PROTO_PARSERS_KEY = "protoparsers";
    private static final String BENDER_PROTO_PARSERS_CLASS =
            "com.google.protobuf.contrib.android.ProtoParsers$InternalDontUse";
    private static final int BENDER_MAX_CAPTURE_BYTES = 1024 * 1024;
    private static final int BENDER_MAX_CAPTURE_FILES = 64;
    private static final ThreadLocal<Boolean> sBenderCaptureInProgress =
            ThreadLocal.withInitial(() -> false);

    public static boolean droidGuardCaptureEnabled() {
        return android.os.SystemProperties.getBoolean("persist.mystic.dg_capture", false);
    }

    public static boolean droidGuardRelayEnabled() {
        return android.os.SystemProperties.getBoolean("persist.mystic.dg_relay", false);
    }

    public static boolean droidGuardMutationEnabled() {
        return android.os.SystemProperties.getBoolean("persist.mystic.dg_mutate", false);
    }

    public static void captureTapAndPayCallbackData(int code, Parcel data) {
        if (code != TAP_AND_PAY_TXN_OPERATION_RESULT
                || !android.os.SystemProperties.getBoolean(
                        "persist.mystic.tapandpay_capture", false)) {
            return;
        }
        writeTapAndPayCapture(copyParcelBytes(data));
    }

    public static void captureBenderIntentExtra(String name, @Nullable Bundle value) {
        boolean requestContext = BENDER_REQUEST_CONTEXT.equals(name);
        boolean secureDataHeader = BENDER_SECURE_DATA_HEADER.equals(name);
        if (value == null
                || (!requestContext && !secureDataHeader)
                || sBenderCaptureInProgress.get()) {
            return;
        }
        boolean captureEnabled = benderCaptureEnabled();
        boolean mutationEnabled = requestContext && benderMutationEnabled();
        if (!captureEnabled && !mutationEnabled) {
            return;
        }

        sBenderCaptureInProgress.set(true);
        try {
            if (mutationEnabled) {
                mutateBenderRequestContext(value);
            }
            if (captureEnabled) {
                Parcel parcel = Parcel.obtain();
                try {
                    parcel.writeBundle(value);
                    if (!parcel.hasFileDescriptors()
                            && !parcel.hasBinders()
                            && parcel.dataSize() <= BENDER_MAX_CAPTURE_BYTES) {
                        writeBenderCapture(
                                requestContext ? "request-context" : "secure-data-header",
                                parcel.marshall());
                    }
                } finally {
                    parcel.recycle();
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Bender Bundle hook failed", e);
        } finally {
            sBenderCaptureInProgress.remove();
        }
    }

    public static void captureBenderIntentByteArrayExtra(
            String name, @Nullable byte[] value) {
        boolean bodyBytes = BENDER_BODY_BYTES.equals(name);
        boolean orchestrationError = BENDER_ERROR_ORCHESTRATION.equals(name);
        boolean paymentsError = BENDER_ERROR_PAYMENTS.equals(name);
        boolean initializeToken = BENDER_INITIALIZE_TOKEN.equals(name);
        boolean integratorCallbackToken = BENDER_INTEGRATOR_CALLBACK_TOKEN.equals(name);
        boolean o2ActionToken = BENDER_O2_ACTION_TOKEN.equals(name);
        if (value != null && value.length <= BENDER_MAX_CAPTURE_BYTES
                && (bodyBytes || orchestrationError || paymentsError
                        || initializeToken || integratorCallbackToken || o2ActionToken)
                && benderCaptureEnabled()) {
            if (bodyBytes) {
                writeBenderCapture("body-bytes", value);
            } else if (orchestrationError) {
                writeBenderCapture("error-orchestration", value);
            } else if (paymentsError) {
                writeBenderCapture("error-payments", value);
            } else if (initializeToken) {
                writeBenderCapture("initialize-token", value);
            } else if (integratorCallbackToken) {
                writeBenderCapture("integrator-callback-token", value);
            } else {
                writeBenderCapture("o2-action-token", value);
            }
        }
    }

    public static boolean processBenderBundleByteArrayExtra(
            String name, @Nullable byte[] value) {
        boolean productAuthToken = BENDER_PRODUCT_AUTH_TOKEN.equals(name);
        boolean sessionData = BENDER_SESSION_DATA.equals(name);
        boolean actionToken = BENDER_ACTION_TOKEN.equals(name);
        if (value != null && value.length <= BENDER_MAX_CAPTURE_BYTES
                && (productAuthToken || sessionData || actionToken)
                && benderCaptureEnabled()) {
            String kind;
            if (productAuthToken) {
                kind = "product-auth-token";
            } else if (sessionData) {
                kind = "session-data";
            } else {
                kind = "action-token";
            }
            writeBenderCapture(kind, value);
        }

        return productAuthToken
                && android.os.SystemProperties.getBoolean(
                        "persist.mystic.bender_drop_product_auth", false);
    }

    public static void captureBenderIntentExtra(String name, @Nullable String value) {
        if (value == null
                || !BENDER_BODY_BYTES_FILENAME.equals(name)
                || !benderCaptureEnabled()) {
            return;
        }

        byte[] bytes = null;
        try {
            Context context = GmsCompat.appContext();
            if (context == null) {
                return;
            }
            java.io.File file = new java.io.File(value);
            String path = file.getCanonicalPath();
            String cachePath = context.getCacheDir().getCanonicalPath()
                    + java.io.File.separator;
            String deviceCachePath = context.createDeviceProtectedStorageContext()
                    .getCacheDir().getCanonicalPath() + java.io.File.separator;
            long length = file.length();
            if ((!path.startsWith(cachePath) && !path.startsWith(deviceCachePath))
                    || !file.isFile()
                    || length > BENDER_MAX_CAPTURE_BYTES) {
                return;
            }

            bytes = new byte[(int) length];
            try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
                int offset = 0;
                while (offset < bytes.length) {
                    int count = input.read(bytes, offset, bytes.length - offset);
                    if (count < 0) {
                        return;
                    }
                    offset += count;
                }
                if (input.read() != -1) {
                    return;
                }
            }
            writeBenderCapture("body-bytes", bytes);
        } catch (Exception e) {
            Log.w(TAG, "Bender file-backed body capture failed");
        } finally {
            if (bytes != null) {
                java.util.Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    public static void captureBenderIntentExtra(String name, int value) {
        boolean requestType = BENDER_ACTION_REQUEST_TYPE.equals(name);
        boolean errorType = BENDER_ACTION_ERROR_TYPE.equals(name);
        boolean httpStatus = BENDER_HTTP_STATUS_CODE.equals(name);
        if ((!requestType && !errorType && !httpStatus) || !benderCaptureEnabled()) {
            return;
        }

        byte[] bytes = {
                (byte) value,
                (byte) (value >>> 8),
                (byte) (value >>> 16),
                (byte) (value >>> 24)
        };
        String kind;
        if (requestType) {
            kind = "request-type";
        } else if (errorType) {
            kind = "error-type";
        } else {
            kind = "http-status";
        }
        writeBenderCapture(kind, bytes);
    }

    private static boolean benderCaptureEnabled() {
        return GmsCompat.isGmsCore()
                && android.os.SystemProperties.getBoolean(
                        "persist.mystic.bender_capture", false);
    }

    private static boolean benderMutationEnabled() {
        return GmsCompat.isGmsCore()
                && android.os.SystemProperties.getBoolean(
                        "persist.mystic.bender_mutate", false);
    }

    private static void mutateBenderRequestContext(Bundle value) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return;
        }
        try {
            Parcelable wrapper = value.getParcelable(BENDER_PROTO_PARSERS_KEY);
            if (wrapper == null
                    || !BENDER_PROTO_PARSERS_CLASS.equals(wrapper.getClass().getName())) {
                return;
            }
            Parcel serialized = Parcel.obtain();
            try {
                wrapper.writeToParcel(serialized, 0);
            } finally {
                serialized.recycle();
            }
            Class<?> wrapperClass = wrapper.getClass();
            java.lang.reflect.Field bytesField = wrapperClass.getDeclaredField("a");
            java.lang.reflect.Field messageField = wrapperClass.getDeclaredField("b");
            if (bytesField.getType() != byte[].class) {
                return;
            }
            bytesField.setAccessible(true);
            byte[] original = (byte[]) bytesField.get(wrapper);
            if (original == null
                    || original.length == 0
                    || original.length > BENDER_MAX_CAPTURE_BYTES) {
                return;
            }
            byte[] replacement = exchangeBenderForMutation(original.clone());
            if (replacement == null
                    || replacement.length == 0
                    || replacement.length > BENDER_MAX_CAPTURE_BYTES) {
                return;
            }
            java.lang.reflect.Constructor<?> constructor = wrapperClass.getDeclaredConstructor(
                    byte[].class, messageField.getType());
            constructor.setAccessible(true);
            Object replacementWrapper = constructor.newInstance(replacement.clone(), null);
            if (!(replacementWrapper instanceof Parcelable)) {
                return;
            }
            value.putParcelable(BENDER_PROTO_PARSERS_KEY, (Parcelable) replacementWrapper);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Bender request context mutation failed", e);
        }
    }

    private static @Nullable byte[] exchangeBenderForMutation(byte[] original) {
        Context context = GmsCompat.appContext();
        if (context == null) {
            return null;
        }
        java.io.File pending = null;
        java.io.File result = null;
        java.io.File temporary = null;
        try {
            java.io.File dir = new java.io.File(
                    context.getNoBackupFilesDir(), "bender-mutate");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new java.io.IOException("Bender mutation directory creation failed");
            }
            android.system.Os.chmod(dir.getPath(), 0700);
            String id = Long.toString(System.nanoTime());
            result = new java.io.File(dir, id + ".result");
            temporary = new java.io.File(dir, id + ".pending.tmp");
            pending = new java.io.File(dir, id + ".pending");
            String encoded = android.util.Base64.encodeToString(
                    original, android.util.Base64.NO_WRAP);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(temporary)) {
                android.system.Os.chmod(temporary.getPath(), 0600);
                out.write(encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            android.system.Os.rename(temporary.getPath(), pending.getPath());
            temporary = null;
            long deadline = System.currentTimeMillis()
                    + android.os.SystemProperties.getInt(
                            "persist.mystic.bender_mutate_timeout_ms", 10000);
            while (System.currentTimeMillis() < deadline) {
                if (result.exists()) {
                    String encodedReplacement = new String(
                            readAllBytes(result), java.nio.charset.StandardCharsets.UTF_8).trim();
                    result.delete();
                    byte[] replacement = android.util.Base64.decode(
                            encodedReplacement, android.util.Base64.DEFAULT);
                    return replacement.length > 0 ? replacement : null;
                }
                Thread.sleep(100);
            }
            Log.w(TAG, "Bender request context mutation timed out");
            return null;
        } catch (Exception e) {
            Log.w(TAG, "Bender request context mutation exchange failed", e);
            return null;
        } finally {
            if (pending != null) {
                pending.delete();
            }
            if (temporary != null) {
                temporary.delete();
            }
            if (result != null) {
                result.delete();
            }
        }
    }

    private static final ThreadLocal<byte[]> sRelayedSnapshot = new ThreadLocal<>();

    public static void captureDroidGuardHandleData(int code, Parcel data) {
        if (droidGuardCaptureEnabled()
                && (code == DG_TXN_INIT || code == DG_TXN_SNAPSHOT || code == DG_TXN_REMOTE_INIT)) {
            writeDroidGuardCapture(code, "data", copyParcelBytes(data));
        }
        if (code == DG_TXN_SNAPSHOT && droidGuardRelayEnabled()) {
            prepareRelayedSnapshot(data);
        }
    }

    public static void captureDroidGuardHandleReply(int code, Parcel reply) {
        if (code == DG_TXN_SNAPSHOT) {
            byte[] relayed = sRelayedSnapshot.get();
            sRelayedSnapshot.remove();
            if (relayed != null) {
                substituteSnapshotReply(reply, relayed);
                return;
            }
            if (droidGuardMutationEnabled()) {
                mutateSnapshotReply(reply);
            }
        }
        if (!droidGuardCaptureEnabled()) {
            return;
        }
        if (code == DG_TXN_SNAPSHOT) {
            writeDroidGuardCapture(code, "reply", copyParcelBytes(reply));
        } else if (code == DG_TXN_INIT
                && android.os.SystemProperties.getBoolean("persist.mystic.dg_capture_program", false)) {
            captureInitReplyProgram(reply);
        }
    }

    // The init reply is DroidGuardInitReply { ParcelFileDescriptor program, Parcelable }. marshall()
    // rejects the FD, so read it out of a dup at offset 0 and never touch GMS's own descriptor.
    private static void captureInitReplyProgram(Parcel reply) {
        // When the reply carries no file descriptors (field a null and the bundle's optional "g" fd
        // absent, the tapandpay case) the whole parcel marshals; bundle key "b" is parsed offline.
        byte[] raw = copyParcelBytes(reply);
        if (raw != null) {
            writeDroidGuardCapture(DG_TXN_INIT, "reply", raw);
            return;
        }
        // Reply holds a descriptor: read field a's fd out of a dup and leave GMS's primary alone.
        int pos = reply.dataPosition();
        try {
            reply.setDataPosition(0);
            reply.readException();
            if (reply.readInt() == 0) {
                return;
            }
            String aClass = reply.readString();
            if (aClass != null) {
                int hasComm = reply.readInt();
                java.io.FileDescriptor fd = reply.readRawFileDescriptor();
                if (hasComm != 0) {
                    reply.readRawFileDescriptor();
                }
                if (fd != null && fd.valid()) {
                    writeDroidGuardCapture(DG_TXN_INIT, "program", readSeekableFd(fd));
                }
            }
            android.os.Bundle b = reply.readParcelable(
                    GmsHooks.class.getClassLoader(), android.os.Bundle.class);
            if (b != null) {
                b.setClassLoader(GmsHooks.class.getClassLoader());
                for (String key : b.keySet()) {
                    Object value = b.get(key);
                    if (value instanceof byte[]) {
                        writeDroidGuardCapture(DG_TXN_INIT, "b-" + key, (byte[]) value);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "DroidGuard init-reply capture failed", e);
        } finally {
            reply.setDataPosition(pos);
        }
    }

    // Reads via a dup + pread so GMS's fd is untouched; null for pipes/sockets to avoid consuming them.
    private static @Nullable byte[] readSeekableFd(java.io.FileDescriptor fd) throws Exception {
        android.system.StructStat st = android.system.Os.fstat(fd);
        if (!android.system.OsConstants.S_ISREG(st.st_mode)) {
            return null;
        }
        long size = st.st_size;
        if (size <= 0 || size > 8 * 1024 * 1024) {
            return null;
        }
        java.io.FileDescriptor dup = android.system.Os.dup(fd);
        try {
            byte[] buf = new byte[(int) size];
            int off = 0;
            while (off < buf.length) {
                int n = android.system.Os.pread(dup, buf, off, buf.length - off, off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            return java.util.Arrays.copyOf(buf, off);
        } finally {
            android.system.Os.close(dup);
        }
    }

    // Copies the parcel bytes without disturbing the transaction; null if it holds fds or on error.
    private static @Nullable byte[] copyParcelBytes(Parcel parcel) {
        int pos = parcel.dataPosition();
        try {
            parcel.setDataPosition(0);
            return parcel.marshall();
        } catch (RuntimeException e) {
            return null;
        } finally {
            parcel.setDataPosition(pos);
        }
    }

    private static void writeDroidGuardCapture(int code, String kind, @Nullable byte[] bytes) {
        if (bytes == null) {
            return;
        }
        try {
            Context ctx = GmsCompat.appContext();
            if (ctx == null) {
                return;
            }
            java.io.File dir = new java.io.File(ctx.getNoBackupFilesDir(), "droidguard-handle-capture");
            dir.mkdirs();
            String name = code + "-" + kind + "-" + System.nanoTime() + ".bin";
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(dir, name))) {
                out.write(bytes);
            }
        } catch (Exception e) {
            Log.w(TAG, "DroidGuard handle capture failed", e);
        }
    }

    private static void writeTapAndPayCapture(@Nullable byte[] bytes) {
        if (bytes == null || bytes.length > DG_MAX_RELAY_BYTES) {
            return;
        }
        try {
            Context context = GmsCompat.appContext();
            if (context == null) {
                return;
            }
            java.io.File dir = new java.io.File(
                    context.getNoBackupFilesDir(), "tapandpay-callback-capture");
            dir.mkdirs();
            java.io.File file = new java.io.File(
                    dir, "52-data-" + System.nanoTime() + ".bin");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                out.write(bytes);
            }
            android.system.Os.chmod(file.getPath(), 0600);
        } catch (Exception e) {
            Log.w(TAG, "TapAndPay callback capture failed", e);
        }
    }

    private static void writeBenderCapture(String kind, byte[] bytes) {
        if (bytes.length > BENDER_MAX_CAPTURE_BYTES) {
            return;
        }
        java.io.File temporary = null;
        try {
            Context context = GmsCompat.appContext();
            if (context == null) {
                return;
            }
            java.io.File dir = new java.io.File(
                    context.getNoBackupFilesDir(), "bender-capture");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            android.system.Os.chmod(dir.getPath(), 0700);
            String[] existing = dir.list();
            if (existing != null && existing.length >= BENDER_MAX_CAPTURE_FILES) {
                return;
            }
            String name = kind + "-" + Process.myPid() + "-" + System.nanoTime();
            java.io.File file = new java.io.File(dir, name + ".bin");
            temporary = new java.io.File(dir, name + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(temporary)) {
                android.system.Os.chmod(temporary.getPath(), 0600);
                out.write(bytes);
            }
            android.system.Os.rename(temporary.getPath(), file.getPath());
            temporary = null;
        } catch (Exception e) {
            Log.w(TAG, "Bender capture failed", e);
        } finally {
            if (temporary != null) {
                temporary.delete();
            }
        }
    }

    private static void prepareRelayedSnapshot(Parcel data) {
        try {
            String nonce = extractSnapshotNonce(copyParcelBytes(data));
            if (nonce == null) {
                Log.w(TAG, "DroidGuard relay: no nonce in snapshot data");
                return;
            }
            byte[] result = relaySnapshotNonce(nonce);
            if (result != null) {
                sRelayedSnapshot.set(result);
            }
        } catch (Exception e) {
            Log.w(TAG, "DroidGuard relay prepare failed", e);
        }
    }

    // The snapshot request marshals as the IDroidGuardHandle interface token followed by the input
    // map; GMS 26.29 lays the nonce down as a UTF-16 map value under the literal key "nonce". Scan for
    // the key bytes then take the next length-prefixed UTF-16 string of base64 shape rather than assume
    // field offsets, which drift between the map/value type tags across builds.
    private static @Nullable String extractSnapshotNonce(@Nullable byte[] p) {
        if (p == null) {
            return null;
        }
        byte[] key = "nonce".getBytes(java.nio.charset.StandardCharsets.UTF_16LE);
        int at = indexOf(p, key, 0);
        if (at < 0) {
            return null;
        }
        for (int i = at + key.length; i + 4 <= p.length; i += 4) {
            int len = (p[i] & 0xff) | ((p[i + 1] & 0xff) << 8)
                    | ((p[i + 2] & 0xff) << 16) | ((p[i + 3] & 0xff) << 24);
            if (len >= 16 && len <= 512 && i + 4 + len * 2 <= p.length) {
                String s = new String(p, i + 4, len * 2, java.nio.charset.StandardCharsets.UTF_16LE);
                if (isBase64(s)) {
                    return s;
                }
            }
        }
        return null;
    }

    private static boolean isBase64(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    // File handshake with a host-driven relay: drop the nonce, block for the oracle's base64 result.
    // All device-side IO stays local so no new socket or SELinux surface is added in the sandboxed
    // unstable process; the host reads the pending file, calls the genuine-device oracle, writes back.
    private static @Nullable byte[] relaySnapshotNonce(String nonce) {
        Context ctx = GmsCompat.appContext();
        if (ctx == null) {
            return null;
        }
        java.io.File pending = null;
        try {
            java.io.File dir = new java.io.File(ctx.getNoBackupFilesDir(), "droidguard-relay");
            dir.mkdirs();
            String id = Long.toString(System.nanoTime());
            java.io.File result = new java.io.File(dir, id + ".result");
            java.io.File tmp = new java.io.File(dir, id + ".pending.tmp");
            pending = new java.io.File(dir, id + ".pending");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(nonce.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            tmp.renameTo(pending);
            long deadline = System.currentTimeMillis()
                    + android.os.SystemProperties.getInt("persist.mystic.dg_relay_timeout_ms", 25000);
            while (System.currentTimeMillis() < deadline) {
                if (result.exists()) {
                    String b64 = new String(readAllBytes(result),
                            java.nio.charset.StandardCharsets.UTF_8).trim();
                    result.delete();
                    byte[] bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT);
                    return bytes.length > 0 ? bytes : null;
                }
                Thread.sleep(100);
            }
            Log.w(TAG, "DroidGuard relay timed out for " + pending.getName());
            return null;
        } catch (Exception e) {
            Log.w(TAG, "DroidGuard relay io failed", e);
            return null;
        } finally {
            if (pending != null) {
                pending.delete();
            }
        }
    }

    private static byte[] readAllBytes(java.io.File f) throws java.io.IOException {
        if (f.length() > DG_MAX_RELAY_BYTES) {
            throw new java.io.IOException("DroidGuard relay response is too large");
        }
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() > DG_MAX_RELAY_BYTES - n) {
                    throw new java.io.IOException("DroidGuard relay response is too large");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private static void mutateSnapshotReply(Parcel reply) {
        byte[] original = extractSnapshotReply(reply);
        if (original == null || original.length == 0) {
            return;
        }
        byte[] replacement = exchangeSnapshotForMutation(original);
        if (replacement != null && replacement.length > 0) {
            substituteSnapshotReply(reply, replacement);
        }
    }

    private static @Nullable byte[] extractSnapshotReply(Parcel reply) {
        int pos = reply.dataPosition();
        try {
            reply.setDataPosition(0);
            reply.readException();
            return reply.createByteArray();
        } catch (RuntimeException e) {
            Log.w(TAG, "DroidGuard mutation could not read snapshot reply", e);
            return null;
        } finally {
            reply.setDataPosition(pos);
        }
    }

    private static @Nullable byte[] exchangeSnapshotForMutation(byte[] original) {
        Context ctx = GmsCompat.appContext();
        if (ctx == null) {
            return null;
        }
        java.io.File pending = null;
        java.io.File result = null;
        java.io.File tmp = null;
        try {
            java.io.File dir = new java.io.File(ctx.getNoBackupFilesDir(), "droidguard-mutate");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new java.io.IOException("DroidGuard mutation directory creation failed");
            }
            String id = Long.toString(System.nanoTime());
            result = new java.io.File(dir, id + ".result");
            tmp = new java.io.File(dir, id + ".pending.tmp");
            pending = new java.io.File(dir, id + ".pending");
            String encoded = android.util.Base64.encodeToString(
                    original, android.util.Base64.NO_WRAP);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(pending)) {
                throw new java.io.IOException("DroidGuard mutation request publication failed");
            }
            long deadline =
                    System.currentTimeMillis()
                            + android.os.SystemProperties.getInt(
                                    "persist.mystic.dg_mutate_timeout_ms", 25000);
            while (System.currentTimeMillis() < deadline) {
                if (result.exists()) {
                    String replacement = new String(readAllBytes(result),
                            java.nio.charset.StandardCharsets.UTF_8).trim();
                    result.delete();
                    byte[] bytes = android.util.Base64.decode(
                            replacement, android.util.Base64.DEFAULT);
                    return bytes.length > 0 ? bytes : null;
                }
                Thread.sleep(100);
            }
            Log.w(TAG, "DroidGuard mutation timed out for " + pending.getName());
            return null;
        } catch (Exception e) {
            Log.w(TAG, "DroidGuard mutation exchange failed", e);
            return null;
        } finally {
            if (pending != null) {
                pending.delete();
            }
            if (tmp != null) {
                tmp.delete();
            }
            if (result != null) {
                result.delete();
            }
        }
    }

    // Snapshot reply framing is writeNoException() then writeByteArray(result); rewrite both so the
    // caller reads the relayed genuine result in place of this device's own snapshot output.
    private static void substituteSnapshotReply(Parcel reply, byte[] bytes) {
        try {
            reply.setDataSize(0);
            reply.setDataPosition(0);
            reply.writeInt(0);
            reply.writeByteArray(bytes);
        } catch (Exception e) {
            Log.w(TAG, "DroidGuard reply substitution failed", e);
        }
    }

    public static void onBeginGmsConstellationServiceCall(int transactionCode, Parcel data) {
        if (transactionCode != 3) { // verifyPhoneNumber V2 method
            return;
        }

        try {
            final var ctx = GmsCompat.appContext();
            if (ctx == null) return;
            final var callingPkg = ctx.getPackageManager().getNameForUid(Binder.getCallingUid());
            // Ensure we're only sending RCS permission notifications for Bugle phone number
            // verification attempts.
            //
            // GmsServiceBroker also does validation of allowed packages, but it doesn't seem it's
            // restricted to only Bugle. For the Constellation service (155), the
            // VerifyPhoneNumberApi__packages_allowed_to_call flag (proto list) also includes other
            // apps like com.google.android.dialer, etc. in its default value.
            if (!PackageId.BUGLE_NAME.equals(callingPkg)) {
                Log.d(TAG, "onBeginGmsConstellationServiceCall code " + transactionCode + ", unexpected callingPkg " + callingPkg);
                return;
            }

            data.enforceInterface(GMS_CONSTELLATION_SERVICE_INTERFACE_DESCRIPTOR);
            // IConstellationCallbacks binder
            data.readStrongBinder();

            if (data.readInt() == 1) { // VerifyPhoneNumberRequest is present
                IGmsCompatLib lib = GmsCompatLib.get();
                final String policyId = lib.parseVerifyPhoneNumberRequestForPolicy(data);
                final boolean isTs43Verification = policyId != null &&
                        policyId.startsWith("upi-") &&
                        policyId.contains("ts43");
                Log.d(TAG, "onBeginGmsConstellationServiceCall: policyId " + policyId);
                // We could also decode the Bundle field in VerifyPhoneNumberRequest which
                // stores the key-value "required_consumer_consent" -> "RCS", and check
                // for this. However, this is set as an "API param", so it's not as backwards
                // compatible or guaranteed as the String property in the VerifyPhoneNumberRequest
                // class
                GmsCompatApp.voidCall(i ->
                        i.maybeShowRcsRequirementsNotification(isTs43Verification));
            }
        } catch (Exception e) {
            Log.e(TAG, "onBeginGmsConstellationServiceCall: failed", e);
        } finally {
            data.setDataPosition(0);
        }
    }

    public static IBinder maybeOverrideBinder(IBinder binder) {
        boolean proceed = GmsCompat.isEnabled() || GmsCompat.isClientOfGmsCore();
        if (!proceed) {
            return null;
        }

        String ifaceName = null;
        try {
            ifaceName = binder.getInterfaceDescriptor();
        } catch (RemoteException e) {
            Log.d(TAG, "", e);
        }

        if (ifaceName == null) {
            return null;
        }

        return GmcBinderDefs.maybeOverrideBinder(binder, ifaceName);
    }

    private static HandlerThread backgroundThread;

    public static Handler getBackgroundHandler() {
        return backgroundThread.getThreadHandler();
    }

    public static Executor getBackgroundExecutor() {
        return backgroundThread.getThreadExecutor();
    }

    private GmsHooks() {}
}
