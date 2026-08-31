package com.example.loveyourself;

import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;
import android.os.UserManager;
import android.Manifest;

import java.util.concurrent.Executors;

public class MyDeviceAdminReceiver extends DeviceAdminReceiver {
    private static final String TARGET_DNS = "family-filter-dns.cleanbrowsing.org";
    @Override
    public void onEnabled(Context context, Intent intent) {
        super.onEnabled(context, intent);
        Toast.makeText(context, "LoveYourself Protection Activated!", Toast.LENGTH_LONG).show();
        scheduleDnsJob(context);
        verifyAndEnforceDns(context);
        refreshPolicies(context);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        String action = intent.getAction();
        Log.d("MDM_DNS", "onReceive action: " + action);

        if (Intent.ACTION_BOOT_COMPLETED.equals(action) ||
                Intent.ACTION_USER_PRESENT.equals(action) ||
                "android.net.conn.CONNECTIVITY_CHANGE".equals(action)) {

            scheduleDnsJob(context);
            verifyAndEnforceDns(context);
            refreshPolicies(context);
        }
    }

    public static void refreshPolicies(Context context) {
        DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
        ComponentName adminComponent = new ComponentName(context, MyDeviceAdminReceiver.class);

        if (dpm.isDeviceOwnerApp(context.getPackageName())) {
            Executors.newSingleThreadExecutor().execute(() -> {
                try {
                    dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_CONFIG_VPN);
                    dpm.setUninstallBlocked(adminComponent, context.getPackageName(), true);
                    dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_SAFE_BOOT);
                    dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_FACTORY_RESET);
                    dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_CONFIG_PRIVATE_DNS);
                    dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_APPS_CONTROL);

                    String[] storagePerms = {
                            Manifest.permission.READ_EXTERNAL_STORAGE,
                            Manifest.permission.READ_MEDIA_IMAGES,
                            Manifest.permission.READ_MEDIA_VIDEO,
                            Manifest.permission.POST_NOTIFICATIONS
                    };
                    for (String perm : storagePerms) {
                        dpm.setPermissionGrantState(adminComponent, context.getPackageName(), perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
                    }
                    Log.i("MDM_DNS", "All device policies refreshed.");
                } catch (Exception e) {
                    Log.e("MDM_DNS", "Failed to refresh policies", e);
                }
            });
        }
    }

    public static void scheduleDnsJob(Context context) {
        try {
            JobScheduler jobScheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            ComponentName componentName = new ComponentName(context, DnsJobService.class);

            JobInfo.Builder builder = new JobInfo.Builder(5858, componentName);

            // Trigger when Private DNS settings change
            builder.addTriggerContentUri(new JobInfo.TriggerContentUri(
                    Settings.Global.getUriFor("private_dns_mode"),
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS));

            builder.addTriggerContentUri(new JobInfo.TriggerContentUri(
                    Settings.Global.getUriFor("private_dns_specifier"),
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS));

            // Small delays to batch multiple changes and avoid system thrashing
            builder.setTriggerContentUpdateDelay(500);
            builder.setTriggerContentMaxDelay(2000);

            jobScheduler.schedule(builder.build());
            Log.d("MDM_DNS", "DNS Watchdog Job scheduled.");
            
            scheduleMediaWatchdogJob(context);
        } catch (Exception e) {
            Log.e("MDM_DNS", "Failed to schedule DNS job", e);
        }
    }

    public static void scheduleMediaWatchdogJob(Context context) {
        try {
            JobScheduler jobScheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            ComponentName componentName = new ComponentName(context, MediaWatchdogJobService.class);

            JobInfo.Builder builder = new JobInfo.Builder(5860, componentName);

            // Trigger when new images or videos are added to MediaStore
            builder.addTriggerContentUri(new JobInfo.TriggerContentUri(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS));

            builder.addTriggerContentUri(new JobInfo.TriggerContentUri(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS));

            // Set a small delay to batch multiple additions
            builder.setTriggerContentUpdateDelay(2000);
            builder.setTriggerContentMaxDelay(5000);

            jobScheduler.schedule(builder.build());
            Log.d("MDM_MEDIA", "Media Watchdog Job scheduled.");
        } catch (Exception e) {
            Log.e("MDM_MEDIA", "Failed to schedule Media Watchdog job", e);
        }
    }

    public static void verifyAndEnforceDns(Context context) {
        try {
            // Read current global private DNS configuration directly from Settings
            String dnsMode = Settings.Global.getString(
                    context.getContentResolver(),
                    "private_dns_mode"
            );
            String dnsSpecifier = Settings.Global.getString(
                    context.getContentResolver(),
                    "private_dns_specifier"
            );

            Log.d("MDM_DNS", "Current Mode: " + dnsMode + " | Host: " + dnsSpecifier);

            // Check if DNS has been disabled ("off") or changed from target host
            boolean isTampered = !"hostname".equals(dnsMode) || !TARGET_DNS.equals(dnsSpecifier);

            if (isTampered) {
                Log.w("MDM_DNS", "Unauthorized DNS modification detected! Reverting via DevicePolicyManager...");

                DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
                ComponentName adminComponent = new ComponentName(context, MyDeviceAdminReceiver.class);

                if (dpm.isDeviceOwnerApp(context.getPackageName())) {
                    // MUST run on a background thread to prevent NetworkOnMainThreadException
                    Executors.newSingleThreadExecutor().execute(() -> {
                        try {
                            dpm.setGlobalPrivateDnsModeSpecifiedHost(adminComponent, TARGET_DNS);
                            Log.i("MDM_DNS", "Successfully restored Private DNS to: " + TARGET_DNS);
                        } catch (Exception e) {
                            Log.e("MDM_DNS", "Failed to restore Private DNS", e);
                        }
                    });
                }
            }
        } catch (Exception e) {
            Log.e("MDM_DNS", "Error evaluating DNS settings", e);
        }
    }
}