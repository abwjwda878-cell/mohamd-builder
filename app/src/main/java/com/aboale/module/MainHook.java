package com.aboale.module;

import android.util.Log;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {
    private static final String TAG = "ABOALE_MainHook";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam.packageName == null) return;

        boolean isTarget = false;
        for (String pkg : TargetConfig.SUPPORTED_PACKAGES) {
            if (lpparam.packageName.equals(pkg)) {
                isTarget = true;
                break;
            }
        }

        if (!isTarget) return;

        XposedBridge.log(TAG + " Loaded into target app: " + lpparam.packageName);
        setupHooks(lpparam);
    }

    private void setupHooks(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            // Hooking into target app class discovered via DEX analysis
            Class<?> probeClass = XposedHelpers.findClassIfExists(
                    "com.zhiliaoapp.musically.generated.featurecheck.DynamicFeatureLoadProbe_df_feed_biz",
                    lpparam.classLoader
            );

            if (probeClass != null) {
                XposedBridge.log(TAG + " Found DynamicFeatureLoadProbe class successfully!");
                XposedHelpers.findAndHookMethod(probeClass, "toString", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        super.afterHookedMethod(param);
                        String info = "DynamicFeatureLoadProbe invoked in TikTok!";
                        Log.d(TAG, info);
                        NetworkManager.sendData("feature_probe", info);
                    }
                });
            } else {
                XposedBridge.log(TAG + " DynamicFeatureLoadProbe class not found, running fallback hooks.");
            }

        } catch (Exception e) {
            XposedBridge.log(TAG + " Error in setupHooks: " + e.getMessage());
        }
    }
}
