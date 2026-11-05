/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.internal.gmscompat.sysservice;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.SuppressLint;
import android.app.ActivityThread;
import android.app.Application;
import android.app.ApplicationPackageManager;
import android.app.compat.gms.GmsCompat;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.FeatureInfo;
import android.content.pm.IPackageDataObserver;
import android.content.pm.IPackageDeleteObserver;
import android.content.pm.IPackageInstaller;
import android.content.pm.IPackageManager;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.SharedLibraryInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.pm.VersionedPackage;
import android.ext.PackageId;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Base64;
import android.util.Log;
import android.util.PackageUtils;

import com.android.internal.gmscompat.GmsHooks;
import com.android.internal.gmscompat.GmsInfo;
import com.android.internal.gmscompat.PlayStoreHooks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@SuppressLint("WrongConstant") // lint doesn't like "flags & ~" expressions
public class GmcPackageManager extends ApplicationPackageManager {
    private static final String TAG = GmcPackageManager.class.getSimpleName();
    private static final String GOOGLE_PLATFORM_CERTIFICATE =
            "MIIFyTCCA7GgAwIBAgIVALyxxl+zDS9SL68SzOr48309eAZyMA0GCSqGSIb3DQEBCwUAMHQxCzAJBgNVBAYTAlVTMRMwEQYDVQQI" +
            "EwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1Nb3VudGFpbiBWaWV3MRQwEgYDVQQKEwtHb29nbGUgSW5jLjEQMA4GA1UECxMHQW5kcm9p" +
            "ZDEQMA4GA1UEAxMHQW5kcm9pZDAgFw0yMjExMDExODExMzVaGA8yMDUyMTEwMTE4MTEzNVowdDELMAkGA1UEBhMCVVMxEzARBgNV" +
            "BAgTCkNhbGlmb3JuaWExFjAUBgNVBAcTDU1vdW50YWluIFZpZXcxFDASBgNVBAoTC0dvb2dsZSBJbmMuMRAwDgYDVQQLEwdBbmRy" +
            "b2lkMRAwDgYDVQQDEwdBbmRyb2lkMIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAsqtalIy/nctKlrhd1UVoDffFGnDf" +
            "9GLi0QQhsVoJkfF16vDDydZJOycG7/kQziRZhFdcoMrIYZzzw0ppBjsSe1AiWMuKXwTBaEtxN99S1xsJiW4/QMI6N6kMunydWRMs" +
            "bJ6aAxi1lVq0bxSwr8Sg/8u9HGVivfdG8OpUM+qjuV5gey5xttNLK3BZDrAlco8RkJZryAD40flmJZrWXJmcr2HhJJUnqG4Z3MSz" +
            "iEgW1u1JnnY3f/BFdgYsA54SgdUGdQP3aqzSjIpGK01/vjrXvifHazSANjvl0AUE5i6AarMw2biEKB2ySUDp8idC5w12GpqDrhZ/" +
            "QkW8yBSa87KbkMYXuRA2Gq1fYbQx3YJraw0UgZ4M3fFKpt6raxxM5j0sWHlULD7dAZMERvNESVrKG3tQ7B39WAD8QLGYc45DFEGO" +
            "hKv5Fv8510h5sXK502IvGpI4FDwz2rbtAgJ0j+16db5wCSW5ThvNPhCheyciajc8dU1B5tJzZN/ksBpzne4Xf9gOLZ9ZU0+3Z5gH" +
            "VvTS/YpxBFwiFpmL7dvGxew0cXGSsG5UTBlgr7i0SX0WhY4Djjo8IfPwrvvA0QaCFamdYXKqBsSHgEyXS9zgGIFPt2jWdhaS+sAa" +
            "//5SXcWro0OdiKPuwEzLgj759ke1sHRnvO735dYn5whVbzlGyLBh3L0CAwEAAaNQME4wDAYDVR0TBAUwAwEB/zAdBgNVHQ4EFgQU" +
            "U1eXQ7NoYKjvOQlh5V8jHQMoxA8wHwYDVR0jBBgwFoAUU1eXQ7NoYKjvOQlh5V8jHQMoxA8wDQYJKoZIhvcNAQELBQADggIBAHFI" +
            "azRLs3itnZKllPnboSd6sHbzeJURKehx8GJPvIC+xWlwWyFO5+GHmgc3yh/SVd3Xja/k8Ud59WEYTjyJJWTw0Jygx37rHW7VGn2H" +
            "Duy/x0D+els+S8HeLD1toPFMepjIXJn7nHLhtmzTPlDWDrhiaYsls/k5Izf89xYnI4euuOY2+1gsweJqFGfbznqyqy8xLyzoZ6bv" +
            "BJtgeY+G3i/9Be14HseSNa4FvI1Oze/l2gUu1IXzN6DGWR/lxEyt+TncJfBGKbjafYrfSh3zsE4N3TU7BeOL5INirOMjre/jVgB1" +
            "YQG5qLVaPoz6mdn75AbBBm5a5ahApLiKqzy/hP+1rWgw8Ikb7vbUqov/bnY3IlIU6XcPJTCDb9aRZQkStvYpQd82XTyxD/T0GgRL" +
            "nUj5Uv6iZlikFx1KNj0YNS2T3gyvL++J9B0Y6gAkiG0EtNplz7Pomsv5pVdmHVdKMjqWw5/6zYzVmu5cXFtR384Ti1qwML1xkD6T" +
            "C3VIv88rKIEjrkY2c+v1frh9fRJ2OmzXmML9NgHTjEiJR2Ib2iNrMKxkuTIs9oxKZgrJtJKvdU9qJJKM5PnZuNuHhGs6A/9gt9Oc" +
            "cetYeQvVSqeEmQluWfcunQn9C9Vwi2BJIiVJh4IdWZf5/e2PlSSQ9CJjz2bKI17pzdxOmjQfE0JSF7Xt";
    private static final Signature GOOGLE_PLATFORM_SIGNATURE = new Signature(
            Base64.decode(GOOGLE_PLATFORM_CERTIFICATE, Base64.DEFAULT));
    private static final String VANADIUM_TRICHROME_LIBRARY = "app.vanadium.trichromelibrary";
    private static final String GOOGLE_TRICHROME_LIBRARY = "com.google.android.trichromelibrary";
    private static final String[] STOCK_SHARED_LIBRARIES = {
            "com.android.hotwordenrollment.common.util",
            "com.android.omadm.radioconfig",
            "com.google.android.dialer.support",
            "com.google.android.hardwareinfo",
            "com.vzw.apnlib",
            "org.carconnectivity.android.digitalkey.timesync",
    };
    private static final String[] GRAPHENE_FEATURES = {
            "grapheneos.package_update_preserves_package_enabled_setting",
            "grapheneos.priv_installer_can_use_getSharedLibraries_MATCH_ANY_USER",
            "grapheneos.version",
    };
    private static final String[] STOCK_FEATURES = {
            "android.hardware.biometrics.face",
            "android.hardware.telephony.satellite",
            "com.google.android.apps.stargate.SUPPORTED",
    };

    public GmcPackageManager(Context context, IPackageManager pm) {
        super(context, pm);
    }

    public static void init(Context ctx) {
        initPseudoDisabledPackages();
        initForceDisabledComponents(ctx);
        if (GmsCompat.isPlayStore()) {
            ArraySet<String> hiddenPkgs = HIDDEN_PACKAGES;

            if (Application.getProcessName().equals(PackageId.PLAY_STORE_NAME)) {
                // PackageInstaller.abandonSession() calls are conditionally stubbed out to prevent
                // Play Store from destroying sessions that are waiting for confirmation from the
                // user.
                //
                // To avoid having too many pending sessions, clean them up when the main Play Store
                // process starts up, before any of its code is executed.
                PackageInstaller installerWrapper = ctx.getPackageManager().getPackageInstaller();
                IPackageInstaller installer = installerWrapper.getIPackageInstaller();

                for (PackageInstaller.SessionInfo si : installerWrapper.getAllSessions()) {
                    try {
                        // PackageInstaller.abandonSession() is conditionally stubbed out, call
                        // the binder method directly
                        installer.abandonSession(si.sessionId);
                    } catch (RemoteException | SecurityException e) {
                        // confusingly, SecurityException is thrown when session is already racily
                        // abandoned
                        Log.e(TAG, "", e);
                    }
                    Log.d(TAG, "abandoned session " + si.sessionId);
                }
            }
        }
    }

    public static void maybeAdjustPackageInfo(PackageInfo pi) {
        if (shouldSpoofPlatformSignature(pi)) {
            if (pi.signatures != null && pi.signatures.length != 0) {
                pi.signatures[0] = new Signature(GOOGLE_PLATFORM_SIGNATURE);
            }
            if (pi.signingInfo != null) {
                Signature[] signatures = pi.signingInfo.getApkContentsSigners();
                if (signatures != null && signatures.length != 0) {
                    signatures[0] = new Signature(GOOGLE_PLATFORM_SIGNATURE);
                }
            }
        }

        ApplicationInfo ai = pi.applicationInfo;
        if (ai != null) {
            maybeAdjustApplicationInfo(ai);
        }
    }

    private static boolean shouldSpoofPlatformSignature(PackageInfo pi) {
        return GmsCompat.isGmsCore()
                && "android".equals(pi.packageName)
                && SystemProperties.getBoolean("ro.mystic.google_platform_signature", false);
    }

    private static boolean shouldSpoofInstallSource(String packageName) {
        return GmsCompat.isGmsCore()
                && SystemProperties.getBoolean("ro.mystic.google_install_source", false)
                && (PackageId.GMS_CORE_NAME.equals(packageName)
                        || PackageId.PLAY_STORE_NAME.equals(packageName));
    }

    public static void maybeAdjustApplicationInfo(ApplicationInfo ai) {
        String packageName = ai.packageName;

        if (GmsInfo.PACKAGE_GMS_CORE.equals(packageName)) {
            // Checked before accessing com.google.android.gms.phenotype content provider
            // in com.google.android.libraries.phenotype.client
            // .PhenotypeClientHelper#validateContentProvider() -> isGmsCorePreinstalled()
            // PhenotypeFlags will always return their default values if these flags aren't set.
            //
            // Also need to be set to allow updates of GmsCore through Play Store without a
            // logged-in Google account
            if (GmsCompat.isGmsCore() || GmsCompat.isClientOfGmsCore(ai)) {
                ai.flags |= ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
            }
        }

        if (!ai.enabled) {
            if (shouldHideDisabledState(packageName)) {
                ai.enabled = true;
            }
        }
    }

    @Override
    public void deletePackage(String packageName, IPackageDeleteObserver observer, int flags) {
        if (GmsCompat.isPlayStore()) {
            PlayStoreHooks.deletePackage(this, packageName, observer, flags);
            return;
        }

        super.deletePackage(packageName, observer, flags);
    }

    @Override
    public void freeStorageAndNotify(String volumeUuid, long idealStorageSize, IPackageDataObserver observer) {
        if (GmsCompat.isPlayStore()) {
            PlayStoreHooks.freeStorageAndNotify(volumeUuid, idealStorageSize, observer);
            return;
        }

        super.freeStorageAndNotify(volumeUuid, idealStorageSize, observer);
    }

    @Override
    public void setApplicationEnabledSetting(String packageName, int newState, int flags) {
        if (GmsCompat.isPlayStore()) {
            if (isPseudoDisabledPackage(packageName)) {
                try {
                    // check whether this package is actually absent
                    super.getApplicationInfoAsUser(packageName, ApplicationInfoFlags.of(0L), getUserId());
                } catch (NameNotFoundException e) {
                    // package state tracking happens in the same process that tries to enable
                    // the package, no need to sync this across all processes, at least for now
                    GmsCompat.appContext().getMainThreadHandler().post(() -> {
                        PlayStoreHooks.InternalBroadcastReceiver.removePseudoDisabledPackage(GmsCompat.appContext(), packageName);
                        PlayStoreHooks.updatePackageState(packageName, Intent.ACTION_PACKAGE_CHANGED, Intent.ACTION_PACKAGE_REMOVED);
                    });
                    return;
                }
            }
            PlayStoreHooks.setApplicationEnabledSetting(packageName, newState);
            return;
        }

        try {
            super.setApplicationEnabledSetting(packageName, newState, flags);
        } catch (SecurityException e) {
            Log.d(TAG, "", e);
        }
    }

    @Override
    public boolean hasSystemFeature(String name) {
        if (shouldSpoofStockDroidGuardEnvironment()) {
            Boolean availability = getStockFeatureAvailability(name);
            if (availability != null) {
                return availability;
            }
        }

        switch (name) {
            // checked before accessing privileged UwbManager
            case "android.hardware.uwb":
                return false;
        }

        return super.hasSystemFeature(name);
    }

    @Override
    public boolean hasSystemFeature(String name, int version) {
        if (shouldSpoofStockDroidGuardEnvironment()) {
            Boolean availability = getStockFeatureAvailability(name);
            if (availability != null) {
                return availability;
            }
        }
        return super.hasSystemFeature(name, version);
    }

    @Override
    public FeatureInfo[] getSystemAvailableFeatures() {
        FeatureInfo[] features = super.getSystemAvailableFeatures();
        if (features == null || !shouldSpoofStockDroidGuardEnvironment()) {
            return features;
        }

        ArrayList<FeatureInfo> adjustedFeatures = new ArrayList<>(
                features.length + STOCK_FEATURES.length);
        FeatureInfo openGlFeature = null;
        for (FeatureInfo feature : features) {
            if (feature.name == null) {
                openGlFeature = feature;
                continue;
            }

            boolean include = true;
            for (String grapheneFeature : GRAPHENE_FEATURES) {
                if (grapheneFeature.equals(feature.name)) {
                    include = false;
                    break;
                }
            }
            if (include) {
                adjustedFeatures.add(feature);
            }
        }

        for (String stockFeature : STOCK_FEATURES) {
            boolean present = false;
            for (FeatureInfo feature : adjustedFeatures) {
                if (stockFeature.equals(feature.name)) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                FeatureInfo feature = new FeatureInfo();
                feature.name = stockFeature;
                adjustedFeatures.add(feature);
            }
        }

        adjustedFeatures.sort((left, right) -> Integer.compare(
                left.name.hashCode(), right.name.hashCode()));
        if (openGlFeature != null) {
            adjustedFeatures.add(openGlFeature);
        }
        return adjustedFeatures.toArray(FeatureInfo[]::new);
    }

    // requires privileged OBSERVE_GRANT_REVOKE_PERMISSIONS permission
    @Override
    public void addOnPermissionsChangeListener(OnPermissionsChangedListener listener) {
        synchronized (onPermissionsChangedListeners) {
            onPermissionsChangedListeners.add(listener);
        }
    }

    @Override
    public void removeOnPermissionsChangeListener(OnPermissionsChangedListener listener) {
        synchronized (onPermissionsChangedListeners) {
            onPermissionsChangedListeners.remove(listener);
        }
    }

    public static void notifyPermissionsChangeListeners() {
        Log.d("GmcPackageManager", "notifyPermissionsChangeListeners");
        int myUid = Process.myUid();
        synchronized (onPermissionsChangedListeners) {
            for (OnPermissionsChangedListener l : onPermissionsChangedListeners) {
                l.onPermissionsChanged(myUid);
            }
        }
    }

    private static final ArrayList<OnPermissionsChangedListener> onPermissionsChangedListeners =
            new ArrayList<>();

    // MATCH_ANY_USER flag requires privileged INTERACT_ACROSS_USERS permission

    private static PackageInfoFlags filterFlags(PackageInfoFlags flags) {
        long v = flags.getValue();

        if ((v & MATCH_ANY_USER) != 0) {
            return PackageInfoFlags.of(v & ~MATCH_ANY_USER);
        }

        return flags;
    }

    @Override
    public @NonNull List<SharedLibraryInfo> getSharedLibraries(PackageInfoFlags flags) {
        return super.getSharedLibraries(filterFlags(flags));
    }

    @Override
    public String[] getSystemSharedLibraryNames() {
        String[] libraries = super.getSystemSharedLibraryNames();
        if (libraries == null || !shouldSpoofStockDroidGuardEnvironment()) {
            return libraries;
        }

        ArrayList<String> adjustedLibraries = new ArrayList<>(libraries.length
                + STOCK_SHARED_LIBRARIES.length);
        boolean changed = false;
        for (String library : libraries) {
            if (VANADIUM_TRICHROME_LIBRARY.equals(library)) {
                library = GOOGLE_TRICHROME_LIBRARY;
                changed = true;
            }
            if (!adjustedLibraries.contains(library)) {
                adjustedLibraries.add(library);
            }
        }
        for (String library : STOCK_SHARED_LIBRARIES) {
            if (!adjustedLibraries.contains(library)) {
                adjustedLibraries.add(library);
                changed = true;
            }
        }
        if (!changed) {
            return libraries;
        }
        adjustedLibraries.sort((left, right) -> Integer.compare(
                left.hashCode(), right.hashCode()));
        return adjustedLibraries.toArray(String[]::new);
    }

    private static boolean shouldSpoofStockDroidGuardEnvironment() {
        return GmsCompat.isDroidGuardCall()
                && SystemProperties.getBoolean("ro.mystic.google_platform_signature", false);
    }

    private static @Nullable Boolean getStockFeatureAvailability(String name) {
        for (String feature : GRAPHENE_FEATURES) {
            if (feature.equals(name)) {
                return false;
            }
        }
        for (String feature : STOCK_FEATURES) {
            if (feature.equals(name)) {
                return true;
            }
        }
        return null;
    }

    private static final ArraySet<String> HIDDEN_PACKAGES = new ArraySet<>(new String[] {
            "app.attestation.auditor",
    });

    private static void throwIfHidden(String pkgName) throws NameNotFoundException {
        if (HIDDEN_PACKAGES.contains(pkgName)) {
            throw new NameNotFoundException();
        }
    }

    @Override
    public PackageInfo getPackageInfo(VersionedPackage versionedPackage, PackageInfoFlags flags) throws NameNotFoundException {
        throwIfHidden(versionedPackage.getPackageName());
        flags = filterFlags(flags);
        try {
            PackageInfo pi = super.getPackageInfo(versionedPackage, flags);
            maybeAdjustPackageInfo(pi);
            return pi;
        } catch (NameNotFoundException e) {
            return makePseudoDisabledPackageInfoOrThrow(versionedPackage.getPackageName(), flags);
        }
    }

    @Override
    public PackageInfo getPackageInfoAsUser(String packageName, PackageInfoFlags flags, int userId) throws NameNotFoundException {
        throwIfHidden(packageName);
        flags = filterFlags(flags);
        try {
            PackageInfo pi = super.getPackageInfoAsUser(packageName, flags, userId);
            maybeAdjustPackageInfo(pi);
            return pi;
        } catch (NameNotFoundException e) {
            return makePseudoDisabledPackageInfoOrThrow(packageName, flags);
        }
    }

    @Override
    public ApplicationInfo getApplicationInfoAsUser(String packageName, ApplicationInfoFlags flags, int userId) throws NameNotFoundException {
        try {
            ApplicationInfo ai = super.getApplicationInfoAsUser(packageName, flags, userId);
            maybeAdjustApplicationInfo(ai);
            return ai;
        } catch (NameNotFoundException e) {
            return makePseudoDisabledApplicationInfoOrThrow(packageName, flags);
        }
    }

    @Override
    public List<ApplicationInfo> getInstalledApplicationsAsUser(ApplicationInfoFlags flags, int userId) {
        List<ApplicationInfo> ret = super.getInstalledApplicationsAsUser(flags, userId);
        List<ApplicationInfo> res = new ArrayList<>(ret.size());

        ArraySet<String> pseudoDisabledPackages = clonePseudoDisabledPackages();

        for (ApplicationInfo ai : ret) {
            String pkgName = ai.packageName;
            if (HIDDEN_PACKAGES.contains(pkgName)) {
                continue;
            }
            pseudoDisabledPackages.remove(pkgName);
            maybeAdjustApplicationInfo(ai);
            res.add(ai);
        }

        for (String pkg : pseudoDisabledPackages) {
            ApplicationInfo ai = maybeMakePseudoDisabledApplicationInfo(pkg, flags);
            if (ai != null) {
                res.add(ai);
            }
        }

        return res;
    }

    @Override
    public List<PackageInfo> getInstalledPackagesAsUser(PackageInfoFlags flags, int userId) {
        flags = filterFlags(flags);
        List<PackageInfo> ret = super.getInstalledPackagesAsUser(flags, userId);
        List<PackageInfo> res = new ArrayList<>(ret.size());

        ArraySet<String> pseudoDisabledPackages = clonePseudoDisabledPackages();

        for (PackageInfo pi : ret) {
            String pkgName = pi.packageName;
            if (HIDDEN_PACKAGES.contains(pkgName)) {
                continue;
            }
            pseudoDisabledPackages.remove(pkgName);
            maybeAdjustPackageInfo(pi);
            res.add(pi);
        }

        for (String pkg : pseudoDisabledPackages) {
            PackageInfo pi = maybeMakePseudoDisabledPackageInfo(pkg, flags);
            if (pi != null) {
                res.add(pi);
            }
        }

        return res;
    }

    @Override
    public String[] getPackagesForUid(int uid) {
        int userId = UserHandle.getUserId(uid);
        int myUserId = UserHandle.myUserId();

        if (userId != myUserId) {
            if (userId != 0) {
                throw new IllegalArgumentException("uid from unexpected userId: " + uid);
            }
            // querying uids from other userIds requires a privileged permission
            uid = UserHandle.getUid(myUserId, UserHandle.getAppId(uid));
        }

        return super.getPackagesForUid(uid);
    }

    @SuppressLint("SwitchIntDef")
    @Override
    public int getApplicationEnabledSetting(String packageName) {
        try {
            int res = super.getApplicationEnabledSetting(packageName);

            switch (res) {
                case COMPONENT_ENABLED_STATE_DISABLED:
                case COMPONENT_ENABLED_STATE_DISABLED_USER:
                case COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED:
                    if (shouldHideDisabledState(packageName)) {
                        res = COMPONENT_ENABLED_STATE_DEFAULT;
                    }
            }

            return res;
        } catch (Exception e) {
            if (isPseudoDisabledPackage(packageName)) {
                return COMPONENT_ENABLED_STATE_DISABLED_USER;
            }
            throw e;
        }
    }

    @Override
    public String getInstallerPackageName(String packageName) {
        if (shouldSpoofInstallSource(packageName)) {
            return PackageId.PLAY_STORE_NAME;
        }

        try {
            return super.getInstallerPackageName(packageName);
        } catch (Exception e) {
            if (isPseudoDisabledPackage(packageName)) {
                return PackageId.PLAY_STORE_NAME;
            }
            throw e;
        }
    }

    @NonNull
    @Override
    public InstallSourceInfo getInstallSourceInfo(String packageName) throws NameNotFoundException {
        InstallSourceInfo res;
        try {
            res = super.getInstallSourceInfo(packageName);
        } catch (NameNotFoundException e) {
            if (isPseudoDisabledPackage(packageName)) {
                String installer = PackageId.PLAY_STORE_NAME;
                var isi = new InstallSourceInfo(installer, null, null, installer);
                return isi;
            }
            throw e;
        }

        if (shouldSpoofInstallSource(packageName)) {
            PackageInfo installerInfo = getPackageInfoAsUser(
                    PackageId.PLAY_STORE_NAME,
                    PackageInfoFlags.of(GET_SIGNING_CERTIFICATES),
                    getUserId());
            SigningInfo signingInfo = installerInfo.signingInfo;
            return new InstallSourceInfo(
                    PackageId.PLAY_STORE_NAME,
                    signingInfo,
                    null,
                    PackageId.PLAY_STORE_NAME,
                    PackageId.PLAY_STORE_NAME,
                    PackageInstaller.PACKAGE_SOURCE_STORE);
        }

        switch (packageName) {
            case PackageId.ANDROID_AUTO_NAME:
            case PackageId.PIXEL_HEALTH_NAME:
            case PackageId.GMS_CORE_NAME:
                // These packages need to be exempted from updates via Play Store to prevent breaking the
                // compatibility layer.
                //
                // Play Store respects the value of InstallSourceInfo#getUpdateOwnerPackageName():
                // packages that have non-Play Store update owners are not updated by Play Store
                ContentResolver cr = GmsCompat.appContext().getContentResolver();
                String updateOwnerPackage = PlayStoreHooks.isInstallAllowed(packageName, cr) ?
                        // Play Store tries to use installer session preapporaval when update ownership is
                        // set and Play Store is not the update owner. Installer session preapproval is
                        // disabled on GrapheneOS, which leads to installation failure. As a workaround,
                        // unconditionally return to Play Store that it's already the update owner. OS
                        // will handle update ownership change confirmation itself.
                        PackageId.PLAY_STORE_NAME :
                        PackageUtils.getFirstPartyAppSourcePackageName(GmsCompat.appContext());
                res = new InstallSourceInfo(
                        res.getInitiatingPackageName(),
                        res.getInitiatingPackageSigningInfo(),
                        res.getOriginatingPackageName(),
                        res.getInstallingPackageName(),
                        updateOwnerPackage,
                        res.getPackageSource()
                );
                break;
        }

        return res;
    }

    private PackageInfo makePseudoDisabledPackageInfoOrThrow(String pkgName, PackageInfoFlags flags) throws NameNotFoundException {
        if (!isPseudoDisabledPackage(pkgName)) {
            throw new NameNotFoundException();
        }
        PackageInfo pi = maybeMakePseudoDisabledPackageInfo(pkgName, flags);
        if (pi == null) {
            throw new NameNotFoundException();
        }
        return pi;
    }

    private ApplicationInfo makePseudoDisabledApplicationInfoOrThrow(String pkgName, ApplicationInfoFlags flags) throws NameNotFoundException {
        if (!isPseudoDisabledPackage(pkgName)) {
            throw new NameNotFoundException();
        }
        ApplicationInfo ai = maybeMakePseudoDisabledApplicationInfo(pkgName, flags);
        if (ai == null) {
            throw new NameNotFoundException();
        }
        return ai;
    }

    @Nullable
    private PackageInfo maybeMakePseudoDisabledPackageInfo(String pkgName, PackageInfoFlags flags) {
        PackageInfo pi;
        try {
            pi = super.getPackageInfoAsUser(selfPkgName(), flags, getUserId());
        } catch (NameNotFoundException e) {
            return null;
        }
        pi = cloneViaParcel(pi, PackageInfo.CREATOR);
        pi.packageName = pkgName;
        writePseudoDisabledAppInfo(pkgName, pi.applicationInfo);
        pi.setLongVersionCode(Integer.MAX_VALUE);
        return pi;
    }

    @Nullable
    private ApplicationInfo maybeMakePseudoDisabledApplicationInfo(String pkgName, ApplicationInfoFlags flags) {
        ApplicationInfo ai;
        try {
            ai = super.getApplicationInfoAsUser(selfPkgName(), flags, getUserId());
        } catch (NameNotFoundException e) {
            return null;
        }
        ai = cloneViaParcel(ai, ApplicationInfo.CREATOR);
        writePseudoDisabledAppInfo(pkgName, ai);
        return ai;
    }

    private static <T extends Parcelable> T cloneViaParcel(T obj, Parcelable.Creator<T> creator) {
        Parcel p = Parcel.obtain();
        obj.writeToParcel(p, 0);
        p.setDataPosition(0);
        T res = creator.createFromParcel(p);
        p.recycle();
        return res;
    }

    private static void writePseudoDisabledAppInfo(String pkgName, ApplicationInfo ai) {
        ai.packageName = pkgName;
        ai.enabled = false;
        ai.longVersionCode = Integer.MAX_VALUE;
        ai.versionCode = Integer.MAX_VALUE;
    }

    private static String selfPkgName() {
        return GmsCompat.appContext().getPackageName();
    }

    // Pseudo-disabled PackageInfo/ApplicationInfo is used to prevent Play Store from auto-installing
    // optional packages, such as "Play Services for AR". It's returned only when the package is
    // not installed.
    // When Play Store tries to enable a pseudo-disabled package, it receives a callback that
    // the package was uninstalled. This allows the user to install a pseudo-disabled package
    // by pressing the "Enable" button, which reveals the "Install" button.

    // important to have it static: there are multiple instances of enclosing class in the same process
    private static final ArraySet<String> pseudoDisabledPackages = new ArraySet<>();

    private static void initPseudoDisabledPackages() {
        if (GmsCompat.isPlayStore()) {
            // "Play Services for AR"
            pseudoDisabledPackages.add("com.google.ar.core");
            // "Device configuration"
            pseudoDisabledPackages.add("android.autoinstalls.config.google.nexus");
        }

        if (GmsCompat.isAndroidAuto()) {
            pseudoDisabledPackages.add(PackageId.G_SEARCH_APP_NAME);
            pseudoDisabledPackages.add("com.google.android.apps.maps");
            pseudoDisabledPackages.add("com.google.android.tts");
        }
    }

    private static boolean isPseudoDisabledPackage(String pkgName) {
        synchronized (pseudoDisabledPackages) {
            return pseudoDisabledPackages.contains(pkgName);
        }
    }

    private static ArraySet<String> clonePseudoDisabledPackages() {
        synchronized (pseudoDisabledPackages) {
            return new ArraySet<>(pseudoDisabledPackages);
        }
    }

    public static boolean removePseudoDisabledPackage(String pkgName) {
        synchronized (pseudoDisabledPackages) {
            return pseudoDisabledPackages.remove(pkgName);
        }
    }

    private static boolean shouldHideDisabledState(String pkgName) {
        if (!GmsCompat.isPlayStore()) {
            return false;
        }

        switch (pkgName) {
            case GmsInfo.PACKAGE_GMS_CORE:
                return false;
            default:
                return true;
        }
    }

    private static ArraySet<ComponentName> componentsWithForcedEnabledSetting;

    private static void initForceDisabledComponents(Context ctx) {
        final String pkgName = ctx.getPackageName();
        ArrayMap<String, Integer> forcedCes = GmsHooks.config().forceComponentEnabledSettingsMap.get(pkgName);

        if (forcedCes == null) {
            return;
        }

        final int cnt = forcedCes.size();

        var components = new ArraySet<ComponentName>(cnt);
        var settings = new ArrayList<ComponentEnabledSetting>(cnt);
        for (int i = 0; i < cnt; ++i) {
            var name = new ComponentName(ctx, forcedCes.keyAt(i));
            components.add(name);
            int state = forcedCes.valueAt(i).intValue();
            var ces = new ComponentEnabledSetting(name, state, DONT_KILL_APP | SKIP_IF_MISSING);
            settings.add(ces);
        }

        componentsWithForcedEnabledSetting = components;

        // Don't repeat setComponentEnabledSettings() in all processes
        boolean shouldUpdate;
        if (GmsCompat.isGmsCore()) {
            shouldUpdate = GmsHooks.inMainGmsCoreProcess;
        } else if (GmsCompat.isPlayStore()) {
            shouldUpdate = GmsInfo.PACKAGE_PLAY_STORE.equals(Application.getProcessName());
        } else {
            shouldUpdate = true;
        }

        if (shouldUpdate) {
            try {
                ActivityThread.getPackageManager().setComponentEnabledSettings(settings, ctx.getUserId(), pkgName);
            } catch (Exception e) {
                Log.d(TAG, "", e);
            }
        }
    }

    private static boolean isSetComponentEnabledSettingAllowed(@Nullable ComponentName cn, int newState, int flags) {
        if (cn == null) {
            return true;
        }

        ArraySet<ComponentName> set = componentsWithForcedEnabledSetting;
        if (set != null && set.contains(cn)) {
            Log.d(TAG, "skipped setComponentEnabledSetting for " + cn + ", newState " + newState
                    + ", flags " + flags);
            return false;
        }

        return true;
    }

    @Override
    public void setComponentEnabledSetting(ComponentName componentName,
                                           int newState, int flags) {
        if (!isSetComponentEnabledSettingAllowed(componentName, newState, flags)) {
            return;
        }

        try {
            super.setComponentEnabledSetting(componentName, newState, flags);
        } catch (SecurityException e) {
            Log.d(TAG, "", e);
        }
    }

    @Override
    public void setComponentEnabledSettings(List<ComponentEnabledSetting> settings) {
        settings = settings.stream()
                .filter(s -> isSetComponentEnabledSettingAllowed(s.getComponentName(),
                        s.getEnabledState(), s.getEnabledFlags()))
                .collect(Collectors.toUnmodifiableList());
        if (settings.isEmpty()) {
            return;
        }

        try {
            super.setComponentEnabledSettings(settings);
        } catch (SecurityException e) {
            Log.d(TAG, "", e);
        }
    }

    /** @see android.app.ContextImpl#createPackageContext */
    @Nullable
    public static Context maybeOverrideGsfPackageContext(String packageName) {
        if (!GmsCompat.isGmsCore()) {
            return null;
        }

        if (!PackageId.GSF_NAME.equals(packageName)) {
            return null;
        }

        // On first launch, GmsCore attempts to migrate GSF databases into itself. GSF is a
        // hasCode=false package since Android 15 and is not needed for fresh installs of GmsCore.
        // If GSF is absent, GmsCore crashes when it tries to create package context for GSF as
        // part of database migration. To prevent this crash, return GmsCore app context instead
        // of GSF package context, which turns database migration into a no-op.

        Context ctx = GmsCompat.appContext();
        PackageManager pkgManager = ctx.getPackageManager();

        try {
            pkgManager.getApplicationInfo(packageName, 0);
        } catch (PackageManager.NameNotFoundException e) {
            Log.d(TAG, "replacing GSF package context with GmsCore app context", new Throwable());
            return ctx;
        }

        try {
            PackageInfo pi = pkgManager.getPackageInfo(PackageId.GMS_CORE_NAME, 0);
            if (pi.sharedUserId == null) {
                // GmsCore has left the GSF sharedUid but GSF is still present
                Log.d(TAG, "maybeReplaceGsfPackageName: sharedUserId is null, ignoring GSF", new Throwable());
                return ctx;
            }
            return null;
        } catch (NameNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @NonNull
    @Override
    public List<ResolveInfo> queryBroadcastReceiversAsUser(@NonNull Intent intent, @NonNull ResolveInfoFlags flags, @NonNull UserHandle userHandle) {
        if ("android.autoinstalls.config.action.PLAY_AUTO_INSTALL".equals(intent.getAction())) {
            // Play Store reads list of apps to auto-install from APK that matches this filter
            return Collections.emptyList();
        }

        return super.queryBroadcastReceiversAsUser(intent, flags, userHandle);
    }
}
