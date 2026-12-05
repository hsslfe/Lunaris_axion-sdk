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

import android.os.Environment;
import android.os.Handler;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.AtomicFile;
import android.util.Slog;
import android.util.SparseArray;

import com.android.internal.annotations.GuardedBy;
import com.android.internal.app.AppListRule;
import com.android.internal.app.AppListTemplate;
import com.android.internal.os.BackgroundThread;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class AppListRepository {
    private static final String TAG = "AxSandbox.AppList";
    private static final String FILE_NAME = "sandbox_app_list.json";

    private static final String KEY_TEMPLATES = "templates";
    private static final String KEY_RULES = "rules";
    private static final String KEY_PACKAGE = "package";
    private static final String KEY_USER = "user";
    private static final String KEY_WHITELIST = "whitelist";
    private static final String KEY_EXCLUDE_SYSTEM = "exclude_system";
    private static final String KEY_PACKAGES = "packages";

    static final class ResolvedRule {
        final boolean whitelist;
        final boolean excludeSystemApps;
        final ArraySet<String> packages;

        ResolvedRule(boolean whitelist, boolean excludeSystemApps, ArraySet<String> packages) {
            this.whitelist = whitelist;
            this.excludeSystemApps = excludeSystemApps;
            this.packages = packages;
        }
    }

    private final AtomicFile mFile =
            new AtomicFile(new File(Environment.getDataSystemDirectory(), FILE_NAME));
    private final Handler mBgHandler = BackgroundThread.getHandler();
    private final Runnable mWriteRunnable = this::writeConfig;

    private final Object mLock = new Object();
    @GuardedBy("mLock")
    private final SparseArray<ArrayMap<String, AppListRule>> mRules = new SparseArray<>();
    @GuardedBy("mLock")
    private final ArrayMap<String, String[]> mTemplates = new ArrayMap<>();

    private volatile SparseArray<ArrayMap<String, ResolvedRule>> mResolvedRules;

    public void init() {
        synchronized (mLock) {
            readConfigLocked();
            resolveRulesLocked();
        }
    }

    boolean hasRules() {
        return mResolvedRules != null;
    }

    ResolvedRule getResolvedRule(String packageName, int userId) {
        final SparseArray<ArrayMap<String, ResolvedRule>> resolved = mResolvedRules;
        if (resolved == null) return null;
        final ArrayMap<String, ResolvedRule> userRules = resolved.get(userId);
        return userRules != null ? userRules.get(packageName) : null;
    }

    AppListRule getRule(String packageName, int userId) {
        synchronized (mLock) {
            final ArrayMap<String, AppListRule> userRules = mRules.get(userId);
            return userRules != null ? userRules.get(packageName) : null;
        }
    }

    List<AppListRule> getRules() {
        synchronized (mLock) {
            final List<AppListRule> result = new ArrayList<>();
            for (int i = 0; i < mRules.size(); i++) {
                result.addAll(mRules.valueAt(i).values());
            }
            return result;
        }
    }

    void setRule(AppListRule rule) {
        synchronized (mLock) {
            putRuleLocked(rule);
            onChangedLocked();
        }
    }

    boolean removeRule(String packageName, int userId) {
        synchronized (mLock) {
            final ArrayMap<String, AppListRule> userRules = mRules.get(userId);
            if (userRules == null || userRules.remove(packageName) == null) return false;
            onChangedLocked();
            return true;
        }
    }

    List<AppListTemplate> getTemplates() {
        synchronized (mLock) {
            final List<AppListTemplate> result = new ArrayList<>(mTemplates.size());
            for (int i = 0; i < mTemplates.size(); i++) {
                final AppListTemplate template = new AppListTemplate();
                template.name = mTemplates.keyAt(i);
                template.packages = mTemplates.valueAt(i);
                result.add(template);
            }
            return result;
        }
    }

    void setTemplate(AppListTemplate template) {
        synchronized (mLock) {
            mTemplates.put(template.name, template.packages);
            onChangedLocked();
        }
    }

    boolean removeTemplate(String name) {
        synchronized (mLock) {
            if (mTemplates.remove(name) == null) return false;
            for (int i = 0; i < mRules.size(); i++) {
                final ArrayMap<String, AppListRule> userRules = mRules.valueAt(i);
                for (int j = 0; j < userRules.size(); j++) {
                    final AppListRule rule = userRules.valueAt(j);
                    final ArrayList<String> templates = new ArrayList<>(List.of(rule.templates));
                    if (templates.remove(name)) {
                        rule.templates = templates.toArray(new String[0]);
                    }
                }
            }
            onChangedLocked();
            return true;
        }
    }

    @GuardedBy("mLock")
    private void putRuleLocked(AppListRule rule) {
        ArrayMap<String, AppListRule> userRules = mRules.get(rule.userId);
        if (userRules == null) {
            userRules = new ArrayMap<>();
            mRules.put(rule.userId, userRules);
        }
        userRules.put(rule.packageName, rule);
    }

    @GuardedBy("mLock")
    private void onChangedLocked() {
        resolveRulesLocked();
        mBgHandler.removeCallbacks(mWriteRunnable);
        mBgHandler.post(mWriteRunnable);
    }

    @GuardedBy("mLock")
    private void resolveRulesLocked() {
        final SparseArray<ArrayMap<String, ResolvedRule>> resolved = new SparseArray<>();
        for (int i = 0; i < mRules.size(); i++) {
            final ArrayMap<String, AppListRule> userRules = mRules.valueAt(i);
            if (userRules.isEmpty()) continue;
            final ArrayMap<String, ResolvedRule> resolvedUserRules =
                    new ArrayMap<>(userRules.size());
            for (int j = 0; j < userRules.size(); j++) {
                final AppListRule rule = userRules.valueAt(j);
                final ArraySet<String> packages = new ArraySet<>(rule.packages);
                for (String name : rule.templates) {
                    final String[] templatePackages = mTemplates.get(name);
                    if (templatePackages != null) {
                        Collections.addAll(packages, templatePackages);
                    }
                }
                resolvedUserRules.put(userRules.keyAt(j),
                        new ResolvedRule(rule.whitelist, rule.excludeSystemApps, packages));
            }
            resolved.put(mRules.keyAt(i), resolvedUserRules);
        }
        mResolvedRules = resolved.size() > 0 ? resolved : null;
    }

    @GuardedBy("mLock")
    private void readConfigLocked() {
        final JSONObject config;
        try {
            config = new JSONObject(new String(mFile.readFully(), StandardCharsets.UTF_8));
        } catch (FileNotFoundException e) {
            return;
        } catch (IOException | JSONException e) {
            Slog.e(TAG, "Failed to read app list rules", e);
            return;
        }

        final JSONObject templates = config.optJSONObject(KEY_TEMPLATES);
        if (templates != null) {
            for (String name : templates.keySet()) {
                mTemplates.put(name, toStringArray(templates.optJSONArray(name)));
            }
        }

        final JSONArray rules = config.optJSONArray(KEY_RULES);
        if (rules == null) return;
        for (int i = 0; i < rules.length(); i++) {
            final JSONObject entry = rules.optJSONObject(i);
            if (entry == null || entry.optString(KEY_PACKAGE).isEmpty()) continue;
            final AppListRule rule = new AppListRule();
            rule.packageName = entry.optString(KEY_PACKAGE);
            rule.userId = entry.optInt(KEY_USER);
            rule.whitelist = entry.optBoolean(KEY_WHITELIST);
            rule.excludeSystemApps = entry.optBoolean(KEY_EXCLUDE_SYSTEM, true);
            rule.templates = toStringArray(entry.optJSONArray(KEY_TEMPLATES));
            rule.packages = toStringArray(entry.optJSONArray(KEY_PACKAGES));
            putRuleLocked(rule);
        }
    }

    private void writeConfig() {
        final byte[] data;
        try {
            synchronized (mLock) {
                data = toJsonLocked().toString().getBytes(StandardCharsets.UTF_8);
            }
        } catch (JSONException e) {
            Slog.e(TAG, "Failed to serialize app list rules", e);
            return;
        }

        FileOutputStream out = null;
        try {
            out = mFile.startWrite();
            out.write(data);
            mFile.finishWrite(out);
        } catch (IOException e) {
            Slog.e(TAG, "Failed to write app list rules", e);
            mFile.failWrite(out);
        }
    }

    @GuardedBy("mLock")
    private JSONObject toJsonLocked() throws JSONException {
        final JSONObject templates = new JSONObject();
        for (int i = 0; i < mTemplates.size(); i++) {
            templates.put(mTemplates.keyAt(i), new JSONArray(mTemplates.valueAt(i)));
        }

        final JSONArray rules = new JSONArray();
        for (AppListRule rule : getRules()) {
            rules.put(new JSONObject()
                    .put(KEY_PACKAGE, rule.packageName)
                    .put(KEY_USER, rule.userId)
                    .put(KEY_WHITELIST, rule.whitelist)
                    .put(KEY_EXCLUDE_SYSTEM, rule.excludeSystemApps)
                    .put(KEY_TEMPLATES, new JSONArray(rule.templates))
                    .put(KEY_PACKAGES, new JSONArray(rule.packages)));
        }
        return new JSONObject().put(KEY_TEMPLATES, templates).put(KEY_RULES, rules);
    }

    private static String[] toStringArray(JSONArray array) {
        if (array == null) return new String[0];
        final String[] result = new String[array.length()];
        for (int i = 0; i < result.length; i++) {
            result[i] = array.optString(i);
        }
        return result;
    }
}
