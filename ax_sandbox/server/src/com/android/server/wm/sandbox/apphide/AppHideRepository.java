package com.android.server.wm.sandbox.apphide;

import static android.app.AxSandboxManager.HIDE_ALL;
import static android.app.AxSandboxManager.HIDE_LAUNCHER;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;

import com.android.internal.os.BackgroundThread;
import com.android.server.wm.sandbox.SandboxConfigStorage;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.NumberFormatException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class AppHideRepository {
    private static final String KEY_HIDDEN_PKGS = "hidden_pkgs";
    private static final String KEY_LAUNCHER_HIDDEN_PKGS = "launcher_hidden_pkgs";

    private final Context mContext;
    private final ContentResolver mContentResolver;
    private final Handler mBgHandler;

    private static final String KEY_FLAGS = "app_hide_flags";
    // Published snapshots keep package-manager queries free of settings I/O and locks.
    private volatile Map<String, Integer> mFlags = Collections.emptyMap();
    private boolean mSavePending;

    public AppHideRepository(Context context) {
        mContext = context;
        mContentResolver = context.getContentResolver();
        mBgHandler = BackgroundThread.getHandler();
    }

    public void init() {
        ContentObserver observer = new ContentObserver(mBgHandler) {
            @Override
            public void onChange(boolean selfChange) {
                loadConfig();
            }
        };
        mContentResolver.registerContentObserver(
                Settings.Secure.getUriFor(SandboxConfigStorage.SETTING_SANDBOX_CONFIG),
                false, observer, UserHandle.USER_ALL);
        loadConfig();
    }

    public static String toKey(String packageName, int userId) {
        if (TextUtils.isEmpty(packageName)) return "";
        int colon = packageName.indexOf(':');
        if (colon >= 0) {
            return packageName;
        }
        return packageName + ":" + userId;
    }

    public static String getPackageName(String key) {
        if (key == null) return "";
        int colon = key.indexOf(':');
        return colon >= 0 ? key.substring(0, colon) : key;
    }

    public static int getUserId(String key) {
        if (key == null) return 0;
        int colon = key.indexOf(':');
        if (colon >= 0) {
            try {
                return Integer.parseInt(key.substring(colon + 1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    public int getFlags(String pkg, int userId) {
        return mFlags.getOrDefault(toKey(pkg, userId), 0);
    }

    public boolean isPackageHidden(String pkg, int userId) {
        return !mFlags.isEmpty() && !TextUtils.isEmpty(pkg) && getFlags(pkg, userId) == HIDE_ALL;
    }

    public boolean isPackageHiddenFromLauncher(String pkg, int userId) {
        return (getFlags(pkg, userId) & HIDE_LAUNCHER) != 0;
    }

    private List<String> packagesFor(int userId, int mask) {
        List<String> result = new ArrayList<>();
        mFlags.forEach((key, flags) -> {
            if (getUserId(key) == userId && (flags & mask) == mask) {
                result.add(getPackageName(key));
            }
        });
        return result;
    }

    public List<String> getHiddenPackages(int userId) {
        return packagesFor(userId, HIDE_ALL);
    }

    public List<String> getHiddenFromLauncherPackages(int userId) {
        return packagesFor(userId, HIDE_LAUNCHER);
    }

    public Set<String> getAllHiddenPackages(int userId) {
        Set<String> result = new HashSet<>(getHiddenPackages(userId));
        result.addAll(getHiddenFromLauncherPackages(userId));
        return result;
    }

    public boolean setPackageHidden(String pkg, boolean hidden, int userId) {
        return updateFlags(pkg, userId, HIDE_ALL, hidden ? HIDE_ALL : 0);
    }

    public boolean setPackageHiddenFromLauncher(String pkg, boolean hidden, int userId) {
        return updateFlags(pkg, userId, HIDE_LAUNCHER, hidden ? HIDE_LAUNCHER : 0);
    }

    public synchronized boolean updateFlags(String pkg, int userId, int mask, int values) {
        if (TextUtils.isEmpty(pkg) || pkg.indexOf(':') >= 0 || userId < 0
                || (mask & ~HIDE_ALL) != 0 || (values & ~mask) != 0) return false;
        String key = toKey(pkg, userId);
        int old = mFlags.getOrDefault(key, 0);
        int next = (old & ~mask) | values;
        if (old == next) return false;
        Map<String, Integer> copy = new HashMap<>(mFlags);
        if (next == 0) copy.remove(key);
        else copy.put(key, next);
        mFlags = copy;
        if (!mSavePending) {
            mSavePending = true;
            mBgHandler.post(this::saveConfig);
        }
        if (((old ^ next) & HIDE_LAUNCHER) != 0) broadcastPackageChange(pkg, userId);
        return true;
    }

    private synchronized void loadConfig() {
        if (mSavePending) return;
        JSONObject config = SandboxConfigStorage.readConfig(mContentResolver);
        Map<String, Integer> flags = new HashMap<>();
        JSONObject saved = config.optJSONObject(KEY_FLAGS);
        if (saved == null) {
            for (String k : loadSet(config, KEY_LAUNCHER_HIDDEN_PKGS)) flags.put(k, HIDE_LAUNCHER);
            for (String k : loadSet(config, KEY_HIDDEN_PKGS)) flags.put(k, HIDE_ALL);
        } else {
            java.util.Iterator<String> keys = saved.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                int value = saved.optInt(k, 0) & HIDE_ALL;
                if (value != 0) flags.put(k, value);
            }
        }
        mFlags = flags;
    }

    private Set<String> loadSet(JSONObject config, String key) {
        Set<String> result = new HashSet<>();
        JSONArray arr = config.optJSONArray(key);
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String entry = arr.optString(i);
                if (!TextUtils.isEmpty(entry)) {
                    result.add(entry.contains(":") ? entry : entry + ":0");
                }
            }
        }
        return result;
    }

    private void saveConfig() {
        // Both load and save run on the background handler after initialization.
        // Publish a snapshot before calling SettingsProvider, outside the writer lock.
        final Map<String, Integer> snapshot;
        synchronized (this) {
            snapshot = mFlags;
            mSavePending = false;
        }
        JSONObject flags = new JSONObject(snapshot);
        SandboxConfigStorage.updateConfig(mContentResolver, config -> {
            try {
                config.put(KEY_FLAGS, flags);
                config.remove(KEY_HIDDEN_PKGS);
                config.remove(KEY_LAUNCHER_HIDDEN_PKGS);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private void broadcastPackageChange(String packageName, int userId) {
        mBgHandler.post(() -> {
            try {
                int uid = mContext.getPackageManager().getApplicationInfoAsUser(packageName, 0, userId).uid;
                Intent intent = new Intent(Intent.ACTION_PACKAGE_CHANGED);
                intent.setData(Uri.fromParts("package", packageName, null));
                intent.putExtra(Intent.EXTRA_UID, uid);
                intent.putExtra(Intent.EXTRA_USER_HANDLE, userId);
                intent.putExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST, new String[]{packageName});
                intent.putExtra(Intent.EXTRA_DONT_KILL_APP, true);
                mContext.sendBroadcastAsUser(intent, UserHandle.of(userId));
            } catch (Exception ignored) {
            }
        });
    }
}
