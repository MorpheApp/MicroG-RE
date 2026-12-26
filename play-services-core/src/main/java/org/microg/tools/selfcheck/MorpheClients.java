// SPDX-License-Identifier: Apache-2.0
package org.microg.tools.selfcheck;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Detection for the self-check UI only. Never use these hints to authorize a caller. */
final class MorpheClients {
    private static final String SERVICE_ACTION = "app.morphe.extension.potokens.service.START";
    private static final String SERVICE_CLASS = "app.morphe.extension.shared.patches.PoTokenService";
    private static final String TARGET_PACKAGE = "app.revanced.MICROG_PACKAGE_NAME";

    private MorpheClients() {}

    static Set<String> find(Context context, List<PackageInfo> installed) {
        PackageManager pm = context.getPackageManager();
        Set<String> extensionPackages = new HashSet<>();
        for (ResolveInfo match : pm.queryIntentServices(new Intent(SERVICE_ACTION), 0)) {
            ServiceInfo service = match.serviceInfo;
            if (service != null && service.exported && SERVICE_CLASS.equals(service.name)) {
                extensionPackages.add(service.packageName);
            }
        }

        Set<String> clients = new HashSet<>();
        for (PackageInfo pkg : installed) {
            String name = pkg.packageName;
            if (name.endsWith(".android.gms") || name.equals(context.getPackageName())) continue;
            if (name.contains(".morphe.android")) {
                clients.add(name);
            } else if (extensionPackages.contains(name)) {
                // Custom branding can change the package name. Only count an extension
                // that explicitly targets this installation, not an older MicroG fork.
                try {
                    ApplicationInfo app = pm.getApplicationInfo(name, PackageManager.GET_META_DATA);
                    if (app.metaData != null && context.getPackageName().equals(app.metaData.getString(TARGET_PACKAGE))) {
                        clients.add(name);
                    }
                } catch (PackageManager.NameNotFoundException ignored) {
                    // The client was removed while the checks were running.
                }
            }
        }
        return clients;
    }
}
