package com.example.loveyourself;

import android.Manifest;
import android.app.admin.DevicePolicyManager;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private DevicePolicyManager dpm;
    private ComponentName adminComponent;
    private TextView statusTextView;
    private TextView protectionStatusLabel;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                boolean allGranted = true;
                for (Boolean granted : result.values()) {
                    if (!granted) {
                        allGranted = false;
                        break;
                    }
                }
                if (allGranted) {
                    checkAllFilesAccessAndStart();
                } else {
                    Toast.makeText(this, "Standard permissions required for background protection.", Toast.LENGTH_SHORT).show();
                }
            });

    private static final String ADULT_BLOCKING_DNS = "family-filter-dns.cleanbrowsing.org";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusTextView = findViewById(R.id.statusTextView);
        protectionStatusLabel = findViewById(R.id.protectionStatusLabel);

        dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        adminComponent = new ComponentName(this, MyDeviceAdminReceiver.class);

        updateStatusUI();
        
        if (dpm.isDeviceOwnerApp(getPackageName())) {
            applyLockdownPolicies();
            checkUsageStatsPermission();
            checkPermissionsAndStartWatchdog();
        }
    }

    private void checkUsageStatsPermission() {
        UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        long time = System.currentTimeMillis();
        List<android.app.usage.UsageStats> stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, time - 1000 * 60, time);
        
        if (stats == null || stats.isEmpty()) {
            try {
                Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                Toast.makeText(this, "Please enable 'Usage Access' for active protection.", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
                startActivity(intent);
            }
        }
    }

    private void checkPermissionsAndStartWatchdog() {
        List<String> permissions = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.READ_MEDIA_IMAGES);
            permissions.add(Manifest.permission.READ_MEDIA_VIDEO);
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        } else {
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }

        List<String> toRequest = new ArrayList<>();
        for (String p : permissions) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                toRequest.add(p);
            }
        }

        if (toRequest.isEmpty()) {
            checkAllFilesAccessAndStart();
        } else {
            permissionLauncher.launch(toRequest.toArray(new String[0]));
        }
    }

    private void checkAllFilesAccessAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception e) {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    startActivity(intent);
                }
                return;
            }
        }
        
        // Schedule Background Jobs
        MyDeviceAdminReceiver.scheduleDnsJob(this);
        MyDeviceAdminReceiver.scheduleMediaWatchdogJob(this);
        
        protectionStatusLabel.setVisibility(View.VISIBLE);
    }

    private void updateStatusUI() {
        if (dpm.isDeviceOwnerApp(getPackageName())) {
            statusTextView.setText("STATUS: Device Admin Active ✓");
        } else {
            statusTextView.setText("STATUS: NOT Device Owner!\nRun ADB command to activate.");
        }
    }

    private void applyLockdownPolicies() {
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                // Restrictions
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_CONFIG_VPN);
                dpm.setUninstallBlocked(adminComponent, getPackageName(), true);
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_SAFE_BOOT);
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_FACTORY_RESET);
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_CONFIG_PRIVATE_DNS);
                dpm.addUserRestriction(adminComponent, UserManager.DISALLOW_APPS_CONTROL);

                // Lockdown permissions
                String[] perms = {
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.READ_MEDIA_IMAGES,
                        Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.POST_NOTIFICATIONS
                };
                for (String perm : perms) {
                    dpm.setPermissionGrantState(adminComponent, getPackageName(), perm, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
                }

                // DNS Enforcement
                dpm.setGlobalPrivateDnsModeSpecifiedHost(adminComponent, ADULT_BLOCKING_DNS);
            } catch (Exception e) {
                Log.e("MainActivity", "Policy enforcement failed", e);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (dpm.isDeviceOwnerApp(getPackageName())) {
            checkPermissionsAndStartWatchdog();
        }
    }
}
