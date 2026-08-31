package com.example.loveyourself;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import android.widget.Toast;

import android.app.admin.DevicePolicyManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.database.Cursor;
import android.provider.MediaStore;
import androidx.core.app.NotificationCompat;

public class MediaWatchdogJobService extends JobService {
    private static final String TAG = "MEDIA_WATCHDOG_JOB";
    private static final String CHANNEL_ID = "LoveYourselfAlerts";
    private NsfwVideoScanner scanner;

    @Override
    public boolean onStartJob(JobParameters params) {
        Log.d(TAG, "Media Watchdog Job started due to content change.");
        
        scanner = new NsfwVideoScanner(this);
        
        // The trigger URIs are available in params.getTriggeredContentUris()
        Uri[] uris = params.getTriggeredContentUris();
        if (uris != null) {
            new Thread(() -> {
                for (Uri uri : uris) {
                    processUri(uri);
                }
                // Reschedule for future changes AFTER processing current ones
                MyDeviceAdminReceiver.scheduleMediaWatchdogJob(this);
                jobFinished(params, false);
            }).start();
            return true; // Work is being done in background
        }
        
        // Even if no URIs, reschedule to be safe
        MyDeviceAdminReceiver.scheduleMediaWatchdogJob(this);
        return false;
    }

    private void processUri(Uri uri) {
        try {
            Log.i(TAG, "Watchdog analyzing URI: " + uri);

            // 1. Check if the file is still being written
            if (isPending(uri)) {
                Log.d(TAG, "File is still pending (downloading/transferring). Skipping scan for now.");
                return;
            }

            // 2. Small delay to ensure DB sync
            Thread.sleep(1000); 
            
            // 3. Check if it's a camera file
            if (scanner.isTakenByThisDevice(uri)) {
                Log.d(TAG, "Skipping scan: Internal camera content.");
                return;
            }

            String type = getContentResolver().getType(uri);
            Log.d(TAG, "MIME type: " + type);

            NsfwVideoScanner.Classification classification = null;
            if (type != null && type.startsWith("video")) {
                classification = scanner.isNsfwVideo(uri);
            } else if (type != null && type.startsWith("image")) {
                classification = scanner.isNsfwImage(uri);
            }

            if (classification != null) {
                Log.w(TAG, "MALICIOUS CONTENT: " + classification.label + " | Confidence: " + classification.confidence);
                
                String fileName = getDisplayName(uri);
                String downloader = getOwnerPackage(uri);
                String viewer = getForegroundPackage();

                strikeTargets(downloader, viewer);

                if (scanner.deleteFile(uri)) {
                    Log.i(TAG, "PURGE SUCCESSFUL.");
                    showPurgeNotification(fileName);
                } else {
                    Log.e(TAG, "PURGE FAILED: File might be locked.");
                }

                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> 
                    resumeTargets(downloader, viewer), 5000
                );
            } else {
                Log.i(TAG, "Scan complete: File is safe.");
            }
        } catch (Exception e) {
            Log.e(TAG, "Watchdog error: " + uri, e);
        }
    }

    private boolean isPending(Uri uri) {
        String[] projection = {MediaStore.MediaColumns.IS_PENDING};
        try (Cursor cursor = getContentResolver().query(uri, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING);
                if (index != -1) return cursor.getInt(index) == 1;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void strikeTargets(String downloader, String viewer) {
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        ComponentName admin = new ComponentName(this, MyDeviceAdminReceiver.class);
        
        try {
            if (downloader != null && !downloader.equals(getPackageName())) {
                Log.w(TAG, "Freezing downloader: " + downloader);
                dpm.setPackagesSuspended(admin, new String[]{downloader}, true);
            }
            if (viewer != null && !viewer.equals(getPackageName()) && !viewer.equals(downloader)) {
                Log.w(TAG, "Freezing viewer: " + viewer);
                dpm.setPackagesSuspended(admin, new String[]{viewer}, true);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to strike targets", e);
        }
    }

    private void resumeTargets(String downloader, String viewer) {
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(Context.DEVICE_POLICY_SERVICE);
        ComponentName admin = new ComponentName(this, MyDeviceAdminReceiver.class);
        
        try {
            if (downloader != null && !downloader.equals(getPackageName())) {
                dpm.setPackagesSuspended(admin, new String[]{downloader}, false);
            }
            if (viewer != null && !viewer.equals(getPackageName())) {
                dpm.setPackagesSuspended(admin, new String[]{viewer}, false);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to resume targets", e);
        }
    }

    private String getOwnerPackage(Uri uri) {
        String[] projection = {MediaStore.MediaColumns.OWNER_PACKAGE_NAME};
        try (Cursor cursor = getContentResolver().query(uri, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME);
                if (index != -1) return cursor.getString(index);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting owner package", e);
        }
        return null;
    }

    private String getForegroundPackage() {
        UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        long time = System.currentTimeMillis();
        UsageEvents events = usm.queryEvents(time - 1000 * 10, time);
        UsageEvents.Event event = new UsageEvents.Event();
        String lastPackage = null;
        while (events.hasNextEvent()) {
            events.getNextEvent(event);
            if (event.getEventType() == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                lastPackage = event.getPackageName();
            }
        }
        return lastPackage;
    }

    private String getDisplayName(Uri uri) {
        String name = "Unknown File";
        String[] projection = {MediaStore.MediaColumns.DISPLAY_NAME};
        try (Cursor cursor = getContentResolver().query(uri, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                if (index != -1) name = cursor.getString(index);
            }
        } catch (Exception e) {
            name = uri.getLastPathSegment();
        }
        return name;
    }

    private void showPurgeNotification(String fileName) {
        // Show a Toast (requires main thread)
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> 
            Toast.makeText(getApplicationContext(), "Blocked: " + fileName, Toast.LENGTH_LONG).show()
        );

        // Also post a notification
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Security Alerts", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(channel);
        }

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_report_image)
                .setContentTitle("Malicious Content Blocked")
                .setContentText(fileName + " was removed for your safety.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true);

        nm.notify((int) System.currentTimeMillis(), builder.build());
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true; // Reschedule if interrupted
    }
}
