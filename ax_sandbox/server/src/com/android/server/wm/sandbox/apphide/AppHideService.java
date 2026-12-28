package com.android.server.wm.sandbox.apphide;

import android.content.Context;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.os.UserHandle;
import android.text.TextUtils;

import com.android.internal.app.HiddenNotificationInfo;
import com.android.internal.app.IHiddenNotificationListener;
import com.android.server.wm.AppLockService;
import com.android.server.wm.sandbox.applist.AppListService;

import java.util.Collections;
import java.util.List;

public class AppHideService {
    private static volatile AppHideService sInstance;

    public static AppHideService getInstance() {
        return sInstance;
    }

    private final Context mContext;
    private final AppHideRepository mRepository;
    private final HiddenNotificationController mNotificationController;
    private LauncherApps mLauncherApps;

    public AppHideService(Context context, AppHideRepository repository, HiddenNotificationController notificationController) {
        mContext = context;
        mRepository = repository;
        mNotificationController = notificationController;
        if (mNotificationController != null) {
            mNotificationController.setPackageHiddenChecker((pkg, userId) ->
                    (mRepository.getFlags(pkg, userId)
                            & android.app.AxSandboxManager.HIDE_NOTIFICATIONS) != 0);
        }
        sInstance = this;
    }

    private LauncherApps getLauncherApps() {
        if (mLauncherApps == null && mContext != null) {
            mLauncherApps = mContext.getSystemService(LauncherApps.class);
        }
        return mLauncherApps;
    }

    public boolean isPackageHidden(String packageName, int userId) {
        return mRepository.isPackageHidden(packageName, userId);
    }

    public boolean isHiddenFromApps(String packageName, int userId) {
        return mRepository.isPackageHidden(packageName, userId)
                && !AppListService.isProtectedPackage(packageName);
    }

    public boolean canSeeHiddenPackages(String callingPackage) {
        return AppLockService.BLACKLISTED_PACKAGES.contains(callingPackage)
                || AppListService.isProtectedPackage(callingPackage);
    }

    public boolean isPackageHiddenFromLauncher(String packageName, int userId) {
        return mRepository.isPackageHiddenFromLauncher(packageName, userId);
    }

    public void setPackageHidden(String packageName, boolean hidden, int userId) {
        if (hidden && !isPackageLockable(packageName, userId)) return;
        if (mRepository.setPackageHidden(packageName, hidden, userId)) {
            AppListService.invalidatePackageCaches();
        }
    }

    public void setPackageHiddenFromLauncher(String packageName, boolean hidden, int userId) {
        if (hidden && !isPackageLockable(packageName, userId)) return;
        mRepository.setPackageHiddenFromLauncher(packageName, hidden, userId);
    }

    public List<String> getHiddenPackages(int userId) {
        return mRepository.getHiddenPackages(userId);
    }

    public List<String> getHiddenFromLauncherPackages(int userId) {
        return mRepository.getHiddenFromLauncherPackages(userId);
    }

    public void registerHiddenNotificationListener(IHiddenNotificationListener listener) {
        if (mNotificationController != null) mNotificationController.registerListener(listener);
    }

    public void unregisterHiddenNotificationListener(IHiddenNotificationListener listener) {
        if (mNotificationController != null) mNotificationController.unregisterListener(listener);
    }

    public List<HiddenNotificationInfo> getHiddenNotifications() {
        return mNotificationController != null ? mNotificationController.getHiddenNotifications() : Collections.emptyList();
    }

    public void onHiddenNotificationPosted(HiddenNotificationInfo info) {
        if (mNotificationController != null) mNotificationController.onHiddenNotificationPosted(info);
    }

    public void onHiddenNotificationRemoved(String key) {
        if (mNotificationController != null) mNotificationController.onHiddenNotificationRemoved(key);
    }

    public void clearNotificationsForPackage(String packageName, int userId) {
        if (mNotificationController != null) {
            mNotificationController.clearNotificationsForPackage(packageName, userId);
        }
    }

    public boolean isPackageLockable(String packageName, int userId) {
        if (TextUtils.isEmpty(packageName) || AppLockService.BLACKLISTED_PACKAGES.contains(packageName)) {
            return false;
        }
        if (mRepository.getFlags(packageName, userId) != 0) {
            return true;
        }
        LauncherApps launcherApps = getLauncherApps();
        if (launcherApps != null) {
            try {
                List<LauncherActivityInfo> activities = launcherApps.getActivityList(
                        packageName, UserHandle.of(userId));
                if (activities != null && !activities.isEmpty()) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        try {
            PackageManager pm = mContext.getPackageManager();
            return pm != null && pm.getLaunchIntentForPackage(packageName) != null;
        } catch (Exception e) {
            return false;
        }
    }
}
