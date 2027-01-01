/*
 * Copyright (C) 2026 Lunaris AOSP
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
package com.android.server.wm.sandbox.applist;

import android.app.ApplicationPackageManager;
import android.content.pm.PackageManager;
import android.content.pm.PackageManagerInternal;
import android.text.TextUtils;

import com.android.internal.app.AppListRule;
import com.android.internal.app.AppListTemplate;
import com.android.server.LocalServices;
import com.android.server.pm.pkg.PackageStateInternal;
import com.android.server.wm.AxSandboxService;

import java.util.List;
import java.util.Set;

public class AppListService {
    private static final String GMS_PACKAGE = "com.google.android.gms";
    private static final String GSF_PACKAGE = "com.google.android.gsf";
    private static final String GMS_MODULE_PREFIX = GMS_PACKAGE + ".";

    private static final Set<String> PROTECTED_PACKAGES = Set.of(
            "android",
            "android.media",
            "android.uid.system",
            "android.uid.shell",
            "android.uid.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.providers.downloads",
            "com.android.providers.downloads.ui",
            "com.android.providers.media",
            "com.android.providers.media.module",
            "com.google.android.providers.media.module",
            "com.android.providers.settings",
            "com.android.webview",
            "com.google.android.webview"
    );

    private static volatile AppListService sInstance;

    public static AppListService getInstance() {
        return sInstance;
    }

    public static boolean isProtectedPackage(String packageName) {
        return packageName != null && PROTECTED_PACKAGES.contains(packageName);
    }

    private final AppListRepository mRepository;
    private volatile boolean mGmsIsSystemApp;

    public AppListService(AppListRepository repository) {
        mRepository = repository;
        sInstance = this;
    }

    public void init() {
        // Sandbox starts before PackageManager. Resolve the system flag once at system
        // ready, before publishing rules, so visibility checks never re-enter PM.
        final PackageManagerInternal pm = LocalServices.getService(PackageManagerInternal.class);
        final PackageStateInternal gms = pm != null ? pm.getPackageStateInternal(GMS_PACKAGE) : null;
        mGmsIsSystemApp = gms != null && gms.isSystem();
        mRepository.init();
    }

    public boolean hasRules() {
        return mRepository.hasRules();
    }

    public boolean hasRule(String packageName, int userId) {
        return mRepository.getResolvedRule(packageName, userId) != null;
    }

    public boolean shouldHide(String callingPackage, int callingUserId, String targetPackage,
            boolean isTargetSystemApp) {
        if (callingPackage == null || targetPackage == null) {
            return false;
        }
        final AppListRepository.ResolvedRule rule =
                mRepository.getResolvedRule(callingPackage, callingUserId);
        if (rule == null
                || callingPackage.equals(targetPackage)
                || PROTECTED_PACKAGES.contains(targetPackage)
                || PROTECTED_PACKAGES.contains(callingPackage)) {
            return false;
        }
        if ((GMS_PACKAGE.equals(callingPackage) || GSF_PACKAGE.equals(callingPackage))
                && AxSandboxService.SANDBOX_PACKAGE.equals(targetPackage)) {
            return false;
        }
        // Dynamite and policy modules install under /data. Give them the same visibility
        // as Play services so clients such as Cast don't retry failed module loads.
        if (targetPackage.startsWith(GMS_MODULE_PREFIX)) {
            if (GMS_PACKAGE.equals(callingPackage) || GSF_PACKAGE.equals(callingPackage)) {
                return false;
            }
            targetPackage = GMS_PACKAGE;
            isTargetSystemApp = mGmsIsSystemApp;
        }
        final boolean listed = rule.packages.contains(targetPackage);
        if (!rule.whitelist) {
            return listed;
        }
        return !listed && !(rule.excludeSystemApps && isTargetSystemApp);
    }

    public AppListRule getRule(String packageName, int userId) {
        return mRepository.getRule(packageName, userId);
    }

    public List<AppListRule> getRules() {
        return mRepository.getRules();
    }

    public void setRule(AppListRule rule) {
        if (rule == null || TextUtils.isEmpty(rule.packageName) || rule.templates == null
                || rule.packages == null) {
            throw new IllegalArgumentException("Incomplete app list rule");
        }
        mRepository.setRule(rule);
        invalidatePackageCaches();
    }

    public void removeRule(String packageName, int userId) {
        if (mRepository.removeRule(packageName, userId)) {
            invalidatePackageCaches();
        }
    }

    public List<AppListTemplate> getTemplates() {
        return mRepository.getTemplates();
    }

    public void setTemplate(AppListTemplate template) {
        if (template == null || TextUtils.isEmpty(template.name) || template.packages == null) {
            throw new IllegalArgumentException("Incomplete app list template");
        }
        mRepository.setTemplate(template);
        invalidatePackageCaches();
    }

    public void removeTemplate(String name) {
        if (mRepository.removeTemplate(name)) {
            invalidatePackageCaches();
        }
    }

    public static void invalidatePackageCaches() {
        PackageManager.invalidatePackageInfoCache();
        ApplicationPackageManager.invalidateGetPackagesForUidCache();
        ApplicationPackageManager.invalidateQueryIntentActivitiesCache();
    }
}
