package com.example.loveyourself;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.util.Log;

public class DnsJobService extends JobService {
    private static final String TAG = "MDM_DNS_Job";

    @Override
    public boolean onStartJob(JobParameters params) {
        Log.d(TAG, "DNS change detected or trigger fired.");

        // Execute enforcement logic (this internally uses a background thread)
        MyDeviceAdminReceiver.verifyAndEnforceDns(getApplicationContext());

        // Re-schedule the job for future changes
        MyDeviceAdminReceiver.scheduleDnsJob(getApplicationContext());

        // Work is either synchronous or handled by DPM's internal persistence.
        // Returning false tells the system the job is done.
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true; // Reschedule if it's interrupted
    }
}
